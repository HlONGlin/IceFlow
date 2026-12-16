use std::{
    collections::{HashMap, VecDeque},
    io::{self, IoSlice},
    sync::{
        atomic::{AtomicU32, Ordering},
        Arc, Mutex, Weak,
    },
};

use bytes::{Buf, Bytes, BytesMut};
use chacha20poly1305::XChaCha20Poly1305;
use rand::Rng;
use tokio::{
    io::{self as tokio_io, AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader},
    sync::{mpsc, oneshot, watch, Notify},
    time::{self, Duration, Instant},
};
use tokio_util::sync::CancellationToken;

use crate::traits::BoxedStream;

use super::{
    invalid, Metadata, WireCodec, ACK, ACK_REPLY, CHUNK, CLOSE, CLOSE_REPLY, HEADER, NONCE, OPEN,
    OPEN_REPLY, RECEIVE, SEND, TAG, TUNNEL_IDLE_TTL,
};

const ACK_BATCH: u32 = 4;
const ACK_DELAY: Duration = Duration::from_millis(5);
pub(super) const RECEIVE_QUEUE: usize = 1024;
pub(super) const MAX_RECEIVE_WINDOW: u16 = 512;
const LOW_RECEIVE_WINDOW: u16 = 64;
const REOPEN_RECEIVE_WINDOW: u16 = 256;
pub(super) const STREAM_BUFFER: usize = 512 * 1024;
const INITIAL_PEER_WINDOW: u16 = 1024;
const READ_BUFFER: usize = 128 * 1024;
const WRITE_BATCH: usize = 512 * 1024;
const DOWNLOAD_BATCH: usize = 16;
const PEER_WINDOW_TIMEOUT: Duration = Duration::from_secs(30);

pub(super) struct Tunnel {
    state: Mutex<State>,
    output: mpsc::Sender<Command>,
    closed: CancellationToken,
    capacity: usize,
    max_payload: usize,
}

struct State {
    next_id: u32,
    accepting: bool,
    sessions: HashMap<u32, Route>,
    idle_since: Instant,
}

struct Route {
    input: mpsc::Sender<Event>,
    receive: Arc<ReceiveCredit>,
    failed: CancellationToken,
    credit: watch::Sender<PeerCredit>,
    next_send: Arc<AtomicU32>,
}

#[derive(Default)]
struct ReceiveCredit {
    // Includes frames dequeued for a pending write until the whole frame is delivered.
    queued: AtomicU32,
    sequence: AtomicU32,
    changed: Notify,
}

impl ReceiveCredit {
    fn window(&self) -> u16 {
        let queued = self.queued.load(Ordering::Acquire) as usize;
        (RECEIVE_QUEUE.saturating_sub(queued) as u16).min(MAX_RECEIVE_WINDOW)
    }
}

impl State {
    fn remove(&mut self, id: u32) {
        if self.sessions.remove(&id).is_some() && self.sessions.is_empty() {
            self.idle_since = Instant::now();
        }
    }
}

#[derive(Clone, Copy)]
struct PeerCredit {
    ack: u32,
    window: u16,
}

impl PeerCredit {
    fn allows(self, sequence: u32) -> bool {
        sequence.saturating_sub(self.ack) < u32::from(self.window)
    }
}

impl Route {
    fn push(&self, sequence: u32, data: Bytes) -> bool {
        if self.receive.queued.load(Ordering::Acquire) >= RECEIVE_QUEUE as u32 {
            return false;
        }
        let Ok(permit) = self.input.try_reserve() else {
            return false;
        };
        self.receive.queued.fetch_add(1, Ordering::AcqRel);
        self.receive
            .sequence
            .store(sequence.wrapping_add(1), Ordering::Release);
        permit.send(Event::Data(data));
        self.receive.changed.notify_one();
        true
    }

    fn update_credit(&self, meta: Metadata) {
        if meta.ack > self.next_send.load(Ordering::Acquire) {
            return;
        }
        self.credit.send_if_modified(|credit| {
            if meta.ack < credit.ack || (meta.ack == credit.ack && meta.window == credit.window) {
                return false;
            }
            *credit = PeerCredit {
                ack: meta.ack,
                window: meta.window,
            };
            true
        });
    }
}

struct Command {
    meta: Metadata,
    data: Bytes,
    completion: Option<oneshot::Sender<()>>,
}

enum Event {
    Data(Bytes),
    Close(u8),
}

impl Tunnel {
    pub(super) fn new(
        socket: BoxedStream,
        cipher: XChaCha20Poly1305,
        username: String,
        capacity: usize,
        pattern: Arc<super::pattern::Pattern>,
    ) -> Arc<Self> {
        let (output, mut commands) = mpsc::channel::<Command>(256);
        let tunnel = Arc::new(Self {
            state: Mutex::new(State {
                next_id: rand::rng().random_range(1..=u32::MAX / 2),
                accepting: true,
                sessions: HashMap::new(),
                idle_since: Instant::now(),
            }),
            output,
            capacity,
            max_payload: pattern.low_entropy.map_or(CHUNK, |config| {
                CHUNK.min(config.payload_budget(usize::from(u16::MAX)))
            }),
            closed: CancellationToken::new(),
        });
        let (reader, mut writer) = tokio_io::split(socket);
        let closed = tunnel.closed.clone();
        let read_key = cipher.clone();
        let weak = Arc::downgrade(&tunnel);
        tokio::spawn(async move {
            tokio::select! {
                _ = closed.cancelled() => {}
                _ = read_frames(BufReader::with_capacity(READ_BUFFER, reader), WireCodec::new(read_key, String::new()), weak.clone()) => {
                    if let Some(tunnel) = weak.upgrade() {
                        let mut state = tunnel.state.lock().unwrap();
                        state.accepting = false;
                        // Dropping senders lets sessions drain their queued reply before EOF.
                        state.sessions.clear();
                    }
                }
            }
        });
        let closed = tunnel.closed.clone();
        tokio::spawn(async move {
            let mut codec = WireCodec::new(cipher, username);
            codec.pattern = pattern.clone();
            let mut frame = Vec::new();
            let mut completed = Vec::new();
            tokio::select! {
                _ = closed.cancelled() => {}
                _ = async {
                    while let Some(command) = commands.recv().await {
                        frame.clear();
                        codec.write(command.meta, &command.data, &mut frame)?;
                        completed.extend(command.completion);
                        if let Some(delay) = pattern.fragment_delay {
                            let split = rand::random_range(1..frame.len());
                            let (first, second) = frame.split_at(split);
                            writer.write_all(first).await?;
                            writer.flush().await?;
                            let delay = rand::random_range(0..=delay);
                            tokio::time::sleep(std::time::Duration::from_millis(delay.into())).await;
                            writer.write_all(second).await?;
                        } else {
                            // Write only what is already queued, with a bounded batch size.
                            while frame.len() < WRITE_BATCH {
                                let Ok(command) = commands.try_recv() else { break; };
                                codec.write(command.meta, &command.data, &mut frame)?;
                                completed.extend(command.completion);
                            }
                            writer.write_all(&frame).await?;
                        }
                        writer.flush().await?;
                        for done in completed.drain(..) { let _ = done.send(()); }
                    }
                    Ok::<_, io::Error>(())
                } => {
                    closed.cancel();
                }
            }
        });
        tunnel
    }

    pub(super) fn retire(&self) {
        self.state.lock().unwrap().accepting = false;
    }

    pub(super) fn reusable_load(&self, now: Instant) -> Option<usize> {
        let state = self.state.lock().unwrap();
        let load = state.sessions.len();
        (state.accepting
            && !self.closed.is_cancelled()
            && state.next_id != u32::MAX
            && (load != 0 || now.saturating_duration_since(state.idle_since) < TUNNEL_IDLE_TTL))
            .then_some(load)
    }

    pub(super) fn open(self: &Arc<Self>, request: Vec<u8>) -> Option<BoxedStream> {
        let mut state = self.state.lock().unwrap();
        if self.closed.is_cancelled() || !state.accepting || state.sessions.len() >= self.capacity {
            return None;
        }
        let id = state.next_id;
        state.next_id = id.checked_add(1)?;
        // Reserve one extra channel slot for CLOSE, even with a full data queue.
        let (input, events) = mpsc::channel(RECEIVE_QUEUE + 1);
        let receive = Arc::new(ReceiveCredit::default());
        let failed = CancellationToken::new();
        let next_send = Arc::new(AtomicU32::new(0));
        let (credit, peer) = watch::channel(PeerCredit {
            ack: 0,
            window: INITIAL_PEER_WINDOW,
        });
        state.sessions.insert(
            id,
            Route {
                input,
                receive: receive.clone(),
                failed: failed.clone(),
                credit,
                next_send: next_send.clone(),
            },
        );
        let (stream, worker) = tokio_io::duplex(STREAM_BUFFER);
        let tunnel = self.clone();
        tokio::spawn(async move {
            let session = Session {
                tunnel,
                id,
                sequence: 0,
                next_send,
                receive,
                acked_seq: 0,
                sent_window: MAX_RECEIVE_WINDOW,
            };
            let _ = session
                .run(worker, events, peer, failed, Bytes::from(request))
                .await;
        });
        Some(Box::new(stream))
    }

    fn route(&self, meta: Metadata, data: Bytes) {
        let mut state = self.state.lock().unwrap();
        let Some(route) = state.sessions.get_mut(&meta.session) else {
            return;
        };
        let sequence = route.receive.sequence.load(Ordering::Relaxed);
        let accepted = match meta.kind {
            ACK_REPLY => {
                route.update_credit(meta);
                return;
            }
            CLOSE | CLOSE_REPLY => route.input.try_send(Event::Close(meta.kind)).is_ok(),
            OPEN_REPLY if meta.seq == 0 && sequence == 0 => route.push(sequence, data),
            RECEIVE if meta.seq != 0 && meta.seq == sequence => {
                route.update_credit(meta);
                route.push(sequence, data)
            }
            _ => false,
        };
        if !accepted {
            // A peer that overruns its credit must only affect this session.
            route.failed.cancel();
            state.remove(meta.session);
        }
    }
}

impl Drop for Tunnel {
    fn drop(&mut self) {
        self.closed.cancel();
    }
}

struct Session {
    tunnel: Arc<Tunnel>,
    id: u32,
    sequence: u32,
    next_send: Arc<AtomicU32>,
    receive: Arc<ReceiveCredit>,
    acked_seq: u32,
    sent_window: u16,
}

impl Session {
    async fn run(
        mut self,
        worker: tokio_io::DuplexStream,
        mut events: mpsc::Receiver<Event>,
        mut peer: watch::Receiver<PeerCredit>,
        failed: CancellationToken,
        request: Bytes,
    ) -> io::Result<()> {
        let (mut reader, mut writer) = tokio_io::split(worker);
        let mut data = vec![0; self.tunnel.max_payload];
        let closed = self.tunnel.closed.clone();
        let close = tokio::select! {
            biased;
            _ = closed.cancelled() => return Ok(()),
            _ = failed.cancelled() => CLOSE,
            result = async {
                self.send(OPEN, request, false).await?;
                let mut pending = VecDeque::<Bytes>::with_capacity(DOWNLOAD_BATCH);
                let mut pending_close = None;
                let mut upload = 0;
                let mut waiting_for_credit = false;
                let mut ack_pending = false;
                let receive = self.receive.clone();
                let ack_timer = time::sleep(ACK_DELAY);
                tokio::pin!(ack_timer);
                let credit_timer = time::sleep(PEER_WINDOW_TIMEOUT);
                tokio::pin!(credit_timer);
                let output = self.tunnel.output.clone();
                loop {
                    if pending.is_empty() {
                        if let Some(close) = pending_close {
                            return Ok(close);
                        }
                    }
                    let credit = *peer.borrow_and_update();
                    if upload != 0 && !waiting_for_credit {
                        credit_timer.as_mut().reset(Instant::now() + PEER_WINDOW_TIMEOUT);
                        waiting_for_credit = true;
                    }
                    let seq = receive.sequence.load(Ordering::Acquire);
                    let window = receive.window();
                    let unacked = seq.wrapping_sub(self.acked_seq);
                    if unacked >= ACK_BATCH
                        || (self.sent_window > LOW_RECEIVE_WINDOW && window <= LOW_RECEIVE_WINDOW)
                        || (self.sent_window <= LOW_RECEIVE_WINDOW && window >= REOPEN_RECEIVE_WINDOW)
                    {
                        self.send(ACK, Bytes::new(), false).await?;
                        ack_pending = false;
                    } else if unacked != 0 && !ack_pending {
                        ack_timer.as_mut().reset(Instant::now() + ACK_DELAY);
                        ack_pending = true;
                    }
                    tokio::select! {
                        _ = receive.changed.notified() => {}
                        next = events.recv(), if pending.is_empty() => match next {
                            Some(Event::Data(bytes)) => {
                                pending.push_back(bytes);
                                for _ in 1..DOWNLOAD_BATCH {
                                    match events.try_recv() {
                                        Ok(Event::Data(bytes)) => pending.push_back(bytes),
                                        Ok(Event::Close(kind)) => {
                                            pending_close = Some(if kind == CLOSE { CLOSE_REPLY } else { 0 });
                                            break;
                                        }
                                        Err(_) => break,
                                    }
                                }
                            }
                            Some(Event::Close(CLOSE)) => return Ok::<_, io::Error>(CLOSE_REPLY),
                            Some(Event::Close(_)) | None => return Ok(0),
                        },
                        written = async {
                            let mut slices = [IoSlice::new(&[]); DOWNLOAD_BATCH];
                            let mut count = 0;
                            for bytes in pending.iter().filter(|bytes| !bytes.is_empty()) {
                                slices[count] = IoSlice::new(bytes);
                                count += 1;
                            }
                            if count == 0 { return Ok::<_, io::Error>(0); }
                            let len = writer.write_vectored(&slices[..count]).await?;
                            if len == 0 { return Err(io::ErrorKind::WriteZero.into()); }
                            Ok(len)
                        }, if !pending.is_empty() => {
                            let mut len = written?;
                            let mut count = 0;
                            while let Some(bytes) = pending.front_mut() {
                                if bytes.len() > len {
                                    bytes.advance(len);
                                    break;
                                }
                                len -= bytes.len();
                                count += 1;
                                pending.pop_front();
                            }
                            receive.queued.fetch_sub(count, Ordering::AcqRel);
                        }
                        read = reader.read(&mut data), if upload == 0 => {
                            upload = read?;
                            if upload == 0 { return Ok(CLOSE); }
                        }
                        permit = output.reserve(), if upload != 0 && credit.allows(self.sequence) => {
                            let permit = permit.map_err(io::Error::other)?;
                            // A window update can arrive while we wait for the shared writer.
                            let latest = peer.borrow();
                            if latest.allows(self.sequence) {
                                let data = Bytes::copy_from_slice(&data[..upload]);
                                permit.send(self.command(SEND, data, None)?);
                                ack_pending = false;
                                upload = 0;
                                waiting_for_credit = false;
                            }
                        }
                        _ = peer.changed(), if upload != 0 && peer.has_changed().is_ok() => {}
                        _ = &mut credit_timer, if waiting_for_credit && !credit.allows(self.sequence) => {
                            if !peer.borrow().allows(self.sequence) {
                                return Ok(CLOSE);
                            }
                        }
                        _ = &mut ack_timer, if ack_pending => {
                            self.send(ACK, Bytes::new(), false).await?;
                            ack_pending = false;
                        }
                    }
                }
            } => result?,
        };
        drop((reader, writer));
        if close != 0 {
            tokio::select! {
                _ = closed.cancelled() => {}
                _ = time::timeout(PEER_WINDOW_TIMEOUT, self.send(close, Bytes::new(), true)) => {}
            }
        }
        Ok(())
    }

    async fn send(&mut self, kind: u8, data: Bytes, flush: bool) -> io::Result<()> {
        let (completion, wait) = if flush {
            let (completion, wait) = oneshot::channel();
            (Some(completion), Some(wait))
        } else {
            (None, None)
        };
        let command = self.command(kind, data, completion)?;
        self.tunnel
            .output
            .send(command)
            .await
            .map_err(io::Error::other)?;
        if let Some(wait) = wait {
            wait.await.map_err(io::Error::other)?;
        }
        Ok(())
    }

    fn command(
        &mut self,
        kind: u8,
        data: Bytes,
        completion: Option<oneshot::Sender<()>>,
    ) -> io::Result<Command> {
        let sequence = if kind == ACK {
            self.sequence.saturating_sub(1)
        } else {
            let next = self.sequence;
            self.sequence = self
                .sequence
                .checked_add(1)
                .ok_or_else(|| invalid("Mieru send sequence exhausted"))?;
            self.next_send.store(self.sequence, Ordering::Release);
            next
        };
        // Snapshot ACK before free slots so concurrently arriving frames can only
        // reduce the credit offered by this header.
        let ack = self.receive.sequence.load(Ordering::Acquire);
        let mut meta = Metadata::new(kind, self.id, sequence, ack, data.len());
        meta.window = self.receive.window();
        if matches!(kind, ACK | SEND) {
            self.acked_seq = meta.ack;
            self.sent_window = meta.window;
        }
        Ok(Command {
            meta,
            data,
            completion,
        })
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.tunnel.state.lock().unwrap().remove(self.id);
    }
}

async fn read_frames(
    mut reader: impl AsyncRead + Unpin,
    mut codec: WireCodec,
    tunnel: Weak<Tunnel>,
) -> io::Result<()> {
    let mut slab = BytesMut::with_capacity(READ_BUFFER);
    loop {
        let (meta, data) = read_frame_into(&mut reader, &mut codec, &mut slab).await?;
        let tunnel = tunnel
            .upgrade()
            .ok_or_else(|| invalid("Mieru tunnel closed"))?;
        tunnel.route(meta, data);
    }
}

#[cfg(all(test, feature = "full"))]
pub(super) async fn read_frame(
    reader: &mut (impl AsyncRead + Unpin),
    codec: &mut WireCodec,
) -> io::Result<(Metadata, Bytes)> {
    read_frame_into(reader, codec, &mut BytesMut::new()).await
}

async fn read_frame_into(
    reader: &mut (impl AsyncRead + Unpin),
    codec: &mut WireCodec,
    slab: &mut BytesMut,
) -> io::Result<(Metadata, Bytes)> {
    let mut header = [0; NONCE + HEADER + TAG];
    let header = &mut header[..codec.header_len()];
    reader.read_exact(header).await?;
    let meta = codec.read_metadata(header)?;
    let body_len = meta.body_len();
    if body_len == 0 {
        return Ok((meta, Bytes::new()));
    }
    if !slab.try_reclaim(body_len) {
        *slab = BytesMut::with_capacity(READ_BUFFER.max(body_len));
    }
    let mut body = reader.take(body_len as u64);
    while slab.len() < body_len {
        if body.read_buf(slab).await? == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
    }
    let len = codec.read_body(meta, slab)?;
    if len == 0 {
        slab.clear();
        return Ok((meta, Bytes::new()));
    }
    let mut data = slab.split_to(body_len);
    data.advance(meta.prefix);
    data.truncate(len);
    Ok((meta, data.freeze()))
}
