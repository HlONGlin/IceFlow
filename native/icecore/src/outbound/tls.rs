use std::{
    io,
    pin::Pin,
    sync::{Arc, OnceLock},
    task::{Context, Poll},
};

use rustls::{
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto::{
        verify_tls12_signature, verify_tls13_signature, CryptoProvider, WebPkiSupportedAlgorithms,
    },
    pki_types::{
        pem::PemObject, CertificateDer, EchConfigListBytes, PrivateKeyDer, ServerName, UnixTime,
    },
    CipherSuite, ClientConfig, DigitallySignedStruct, RootCertStore, SignatureScheme,
};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio_rustls::{client::TlsStream, TlsConnector};

use crate::{
    config::TlsConfig,
    error::{CoreError, Result},
    traits::BoxedStream,
};

#[cfg(any(
    feature = "proto-vless",
    feature = "proto-vmess",
    feature = "proto-trojan",
    feature = "proto-shadowsocks"
))]
use super::Endpoint;
use super::{reality::Reality, unbracket};
mod fragment;

pub(super) type ClientStream = TlsStream<TlsIo>;

pub(super) struct TlsClient {
    server_name: ServerName<'static>,
    mode: TlsMode,
    fragment: Option<fragment::Config>,
}

enum TlsMode {
    Standard(TlsConnector),
    Reality(Reality),
}

impl TlsClient {
    pub(super) fn new(server: &str, config: &TlsConfig) -> Result<Self> {
        let (server_name, alpn) = tls_identity(server, config)?;
        let fragment = fragment::Config::new(config.fragment.as_ref())?;
        if config.ech_config.is_some() && !matches!(server_name, ServerName::DnsName(_)) {
            return Err(CoreError::InvalidConfig(
                "ECH requires a DNS server name".into(),
            ));
        }
        let mode = if let Some(reality) = &config.reality {
            if config.ca_pem.is_some()
                || config.client_cert_pem.is_some()
                || config.client_key_pem.is_some()
                || config.ech_config.is_some()
            {
                return Err(CoreError::Unsupported(
                    "custom CA, mTLS and ECH cannot be combined with REALITY".into(),
                ));
            }

            if !matches!(server_name, ServerName::DnsName(_)) {
                return Err(CoreError::InvalidConfig(
                    "REALITY requires a DNS name for SNI".into(),
                ));
            }
            let alpn = if alpn.is_empty() {
                vec![b"h2".to_vec(), b"http/1.1".to_vec()]
            } else {
                alpn
            };
            TlsMode::Reality(Reality::new(
                reality,
                alpn,
                Fingerprint::parse(config.fingerprint.as_deref()),
            )?)
        } else {
            TlsMode::Standard(TlsConnector::from(Arc::new(standard_config(
                config, alpn, None,
            )?)))
        };
        Ok(Self {
            server_name,
            mode,
            fragment,
        })
    }

    pub(super) async fn connect(&self, stream: BoxedStream) -> Result<ClientStream> {
        self.connect_io(TlsIo::new(fragment::wrap(stream, self.fragment), false))
            .await
    }

    #[cfg(any(
        feature = "proto-vless",
        feature = "proto-vmess",
        feature = "proto-trojan",
        feature = "proto-shadowsocks"
    ))]
    pub(super) async fn dial(&self, endpoint: &Endpoint, vision: bool) -> Result<ClientStream> {
        let handshake =
            |stream| self.connect_io(TlsIo::new(fragment::wrap(stream, self.fragment), vision));
        let first = handshake(endpoint.connect().await?).await;
        let stream = match first {
            Err(CoreError::Io(error))
                if endpoint.dialer.is_none()
                    && matches!(self.mode, TlsMode::Reality(_))
                    && matches!(
                        error.kind(),
                        io::ErrorKind::UnexpectedEof | io::ErrorKind::ConnectionReset
                    ) =>
            {
                match endpoint.connect().await {
                    Ok(stream) => handshake(stream).await?,
                    Err(_) => return Err(CoreError::Io(error)),
                }
            }
            result => result?,
        };
        if vision && stream.get_ref().1.protocol_version() != Some(rustls::ProtocolVersion::TLSv1_3)
        {
            return Err(CoreError::Unsupported(
                "VLESS Vision requires outer TLS 1.3".into(),
            ));
        }
        Ok(stream)
    }

    async fn connect_io(&self, stream: TlsIo) -> Result<ClientStream> {
        match &self.mode {
            TlsMode::Standard(connector) => connector
                .connect(self.server_name.clone(), stream)
                .await
                .map_err(|err| CoreError::Tls(err.to_string())),
            TlsMode::Reality(reality) => reality.connect(self.server_name.clone(), stream).await,
        }
    }
}

#[cfg(all(test, feature = "full"))]
fn client_config(server: &str, config: &TlsConfig) -> Result<(ServerName<'static>, ClientConfig)> {
    client_config_pinned(server, config, None)
}

#[cfg(any(
    feature = "proto-hysteria",
    feature = "proto-hysteria2",
    feature = "proto-tuic",
    feature = "proto-masque"
))]
pub(super) fn client_config_pinned(
    server: &str,
    config: &TlsConfig,
    pin: Option<[u8; 32]>,
) -> Result<(ServerName<'static>, ClientConfig)> {
    if config.reality.is_some() {
        return Err(CoreError::Unsupported(
            "REALITY requires a TLS byte stream".into(),
        ));
    }
    if config
        .fragment
        .as_ref()
        .is_some_and(|fragment| fragment.enabled)
        || config.ech_config.is_some()
    {
        return Err(CoreError::Unsupported(
            "TLS fragmentation and ECH are unavailable in this QUIC transport".into(),
        ));
    }
    let (name, alpn) = tls_identity(server, config)?;
    Ok((name, standard_config(config, alpn, pin)?))
}

#[cfg(any(
    feature = "proto-hysteria",
    feature = "proto-hysteria2",
    feature = "proto-tuic",
    feature = "proto-masque"
))]
#[cfg(feature = "proto-hysteria2")]
pub(super) fn parse_pin(value: &str) -> Result<[u8; 32]> {
    use base64::{
        engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
        Engine as _,
    };
    let value = value.trim();
    let hex = value.replace(':', "");
    let mut digest = [0; 32];
    if hex.len() == 64 && hex.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        for (i, byte) in digest.iter_mut().enumerate() {
            *byte = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).expect("validated hexadecimal");
        }
        return Ok(digest);
    }
    STANDARD
        .decode(value)
        .or_else(|_| STANDARD_NO_PAD.decode(value))
        .ok()
        .and_then(|bytes| bytes.try_into().ok())
        .ok_or_else(|| {
            CoreError::InvalidConfig("pin-sha256 must contain a 32-byte SHA-256 digest".into())
        })
}

pub(super) fn tls_identity(
    server: &str,
    config: &TlsConfig,
) -> Result<(ServerName<'static>, Vec<Vec<u8>>)> {
    let name = config.server_name.as_deref().unwrap_or(server);
    let server_name = ServerName::try_from(unbracket(name).to_owned())
        .map_err(|_| CoreError::InvalidConfig(format!("invalid TLS server name {name:?}")))?;
    if config.alpn.iter().any(|id| !(1..=255).contains(&id.len())) {
        return Err(CoreError::InvalidConfig(
            "TLS ALPN identifiers must be 1 to 255 bytes long".into(),
        ));
    }
    Ok((
        server_name,
        config
            .alpn
            .iter()
            .map(|id| id.as_bytes().to_vec())
            .collect(),
    ))
}

fn standard_config(
    config: &TlsConfig,
    alpn: Vec<Vec<u8>>,
    pin: Option<[u8; 32]>,
) -> Result<ClientConfig> {
    let provider = Fingerprint::parse(config.fingerprint.as_deref()).provider();
    standard_config_with_provider(config, alpn, pin, provider, rustls::DEFAULT_VERSIONS)
}

pub(super) fn standard_config_with_provider(
    config: &TlsConfig,
    alpn: Vec<Vec<u8>>,
    pin: Option<[u8; 32]>,
    provider: Arc<CryptoProvider>,
    versions: &[&'static rustls::SupportedProtocolVersion],
) -> Result<ClientConfig> {
    let builder = ClientConfig::builder_with_provider(provider.clone());
    let builder = if let Some(encoded) = &config.ech_config {
        use base64::{
            engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
            Engine as _,
        };
        use rustls::{client::EchConfig, crypto::aws_lc_rs::hpke::ALL_SUPPORTED_SUITES};
        let bytes = STANDARD
            .decode(encoded.trim())
            .or_else(|_| STANDARD_NO_PAD.decode(encoded.trim()))
            .map_err(|_| {
                CoreError::InvalidConfig("ech_config must be a base64 ECHConfigList".into())
            })?;
        let ech = EchConfig::new(EchConfigListBytes::from(bytes), ALL_SUPPORTED_SUITES)
            .map_err(|err| CoreError::InvalidConfig(format!("invalid ECH configuration: {err}")))?;
        builder.with_ech(ech.into())
    } else {
        builder.with_protocol_versions(versions)
    }
    .map_err(|err| CoreError::Tls(err.to_string()))?;
    let builder = if config.skip_cert_verify || pin.is_some() {
        builder
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(SkipCertificateVerification(
                provider.signature_verification_algorithms,
                pin,
            )))
    } else {
        static ROOTS: OnceLock<Arc<RootCertStore>> = OnceLock::new();
        let roots = ROOTS
            .get_or_init(|| Arc::new(webpki_roots::TLS_SERVER_ROOTS.iter().cloned().collect()));
        let mut roots = roots.clone();
        if let Some(pem) = &config.ca_pem {
            for cert in certificates(pem)? {
                Arc::make_mut(&mut roots)
                    .add(cert)
                    .map_err(|err| CoreError::InvalidConfig(format!("invalid TLS CA: {err}")))?;
            }
        }
        builder.with_root_certificates(roots)
    };
    let mut client = match (&config.client_cert_pem, &config.client_key_pem) {
        (None, None) => builder.with_no_client_auth(),
        (Some(cert), Some(key)) => {
            let key = PrivateKeyDer::from_pem_slice(key.as_bytes()).map_err(|err| {
                CoreError::InvalidConfig(format!("invalid TLS client private key: {err}"))
            })?;
            builder
                .with_client_auth_cert(certificates(cert)?, key)
                .map_err(|err| {
                    CoreError::InvalidConfig(format!("invalid TLS client identity: {err}"))
                })?
        }
        _ => {
            return Err(CoreError::InvalidConfig(
                "mTLS requires both client_cert_pem and client_key_pem".into(),
            ))
        }
    };
    client.alpn_protocols = alpn;
    Ok(client)
}

fn certificates(pem: &str) -> Result<Vec<CertificateDer<'static>>> {
    let certs = CertificateDer::pem_slice_iter(pem.as_bytes())
        .collect::<std::result::Result<Vec<_>, _>>()
        .map_err(|err| CoreError::InvalidConfig(format!("invalid TLS certificate PEM: {err}")))?;
    if certs.is_empty() {
        return Err(CoreError::InvalidConfig(
            "TLS certificate PEM contains no certificates".into(),
        ));
    }
    Ok(certs)
}

#[derive(Clone, Copy)]
pub(super) enum Fingerprint {
    Default,
    Chrome,
    Firefox,
    Safari,
}

impl Fingerprint {
    pub(super) fn parse(value: Option<&str>) -> Self {
        match value
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase()
            .as_str()
        {
            "chrome" | "edge" => Self::Chrome,
            "firefox" => Self::Firefox,
            "safari" | "ios" => Self::Safari,
            "random" | "randomized" => {
                [Self::Chrome, Self::Firefox, Self::Safari][rand::random_range(0..3)]
            }
            _ => Self::Default,
        }
    }

    pub(super) fn provider(self) -> Arc<CryptoProvider> {
        let base = tls_provider();
        let order = match self {
            Self::Default => return base,
            Self::Chrome | Self::Safari => [
                CipherSuite::TLS13_AES_128_GCM_SHA256,
                CipherSuite::TLS13_AES_256_GCM_SHA384,
                CipherSuite::TLS13_CHACHA20_POLY1305_SHA256,
            ],
            Self::Firefox => [
                CipherSuite::TLS13_AES_128_GCM_SHA256,
                CipherSuite::TLS13_CHACHA20_POLY1305_SHA256,
                CipherSuite::TLS13_AES_256_GCM_SHA384,
            ],
        };
        let mut provider = (*base).clone();
        provider.cipher_suites.sort_by_key(|suite| {
            order
                .iter()
                .position(|&id| id == suite.suite())
                .unwrap_or(order.len())
        });
        Arc::new(provider)
    }
}

pub(super) struct TlsIo {
    pub(super) stream: BoxedStream,
    boundary: Option<RecordBoundary>,
}

#[derive(Default)]
struct RecordBoundary {
    header: [u8; 5],
    offset: usize,
    remaining: usize,
}

impl TlsIo {
    pub(super) fn new(stream: BoxedStream, record_boundaries: bool) -> Self {
        Self {
            stream,
            boundary: record_boundaries.then(RecordBoundary::default),
        }
    }

    #[cfg(feature = "proto-vless")]
    pub(super) fn disable_record_boundaries(&mut self) {
        self.boundary = None;
    }

    #[cfg(feature = "proto-vless")]
    pub(super) fn at_record_boundary(&self) -> bool {
        self.boundary
            .as_ref()
            .is_some_and(|boundary| boundary.remaining == 0 && boundary.offset == 0)
    }
}

impl AsyncRead for TlsIo {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        output: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        let Some(record) = &mut this.boundary else {
            return Pin::new(&mut this.stream).poll_read(cx, output);
        };
        // rustls stops reading when it has plaintext. Limit the lower stream to
        // one record at a time so that raw Vision bytes stay outside rustls.
        let limit = if record.remaining == 0 {
            5 - record.offset
        } else {
            record.remaining
        };
        let limit = limit.min(output.remaining());
        let mut part = ReadBuf::new(output.initialize_unfilled_to(limit));
        std::task::ready!(Pin::new(&mut this.stream).poll_read(cx, &mut part))?;
        let bytes = part.filled();
        let len = bytes.len();
        if record.remaining != 0 {
            record.remaining -= len;
        } else {
            record.header[record.offset..record.offset + len].copy_from_slice(bytes);
            record.offset += len;
            if record.offset == 5 {
                record.remaining =
                    usize::from(u16::from_be_bytes([record.header[3], record.header[4]]));
                record.offset = 0;
            }
        }
        output.advance(len);
        Poll::Ready(Ok(()))
    }
}

impl AsyncWrite for TlsIo {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        input: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.stream).poll_write(cx, input)
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

pub(super) fn tls_provider() -> Arc<CryptoProvider> {
    static PROVIDER: OnceLock<Arc<CryptoProvider>> = OnceLock::new();
    PROVIDER
        .get_or_init(|| {
            // Select AWS-LC explicitly when the host enables additional rustls providers.
            let provider = rustls::crypto::aws_lc_rs::default_provider();
            Arc::new(provider)
        })
        .clone()
}

#[derive(Debug)]
struct SkipCertificateVerification(WebPkiSupportedAlgorithms, Option<[u8; 32]>);

impl ServerCertVerifier for SkipCertificateVerification {
    fn verify_server_cert(
        &self,
        cert: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        if let Some(pin) = self.1 {
            let hash = ring::digest::digest(&ring::digest::SHA256, cert.as_ref());
            if hash.as_ref() != pin {
                return Err(rustls::Error::InvalidCertificate(
                    rustls::CertificateError::ApplicationVerificationFailure,
                ));
            }
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls12_signature(message, cert, signature, &self.0)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        verify_tls13_signature(message, cert, signature, &self.0)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.supported_schemes()
    }
}

#[cfg(all(test, feature = "full"))]
mod tests {
    use super::*;

    #[tokio::test]
    async fn disabling_record_boundaries_allows_reads_across_records() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};

        let (socket, mut peer) = tokio::io::duplex(128);
        let mut socket = TlsIo::new(Box::new(socket), true);
        let wire = b"\x17\x03\x03\x00\x01a\x17\x03\x03\x00\x01b";
        peer.write_all(wire).await.unwrap();
        let mut bytes = [0; 12];
        assert_eq!(socket.read(&mut bytes).await.unwrap(), 5);
        assert!(!socket.at_record_boundary());
        socket.disable_record_boundaries();
        assert_eq!(socket.read(&mut bytes).await.unwrap(), 7);
        assert_eq!(&bytes[..7], &wire[5..]);
    }

    #[test]
    fn fingerprint_preferences_keep_explicit_transport_alpn_and_cipher_coverage() {
        let mut config = crate::outbound::tests::test_tls(false, &["h2"]);
        for (name, second) in [
            ("chrome", CipherSuite::TLS13_AES_256_GCM_SHA384),
            ("edge", CipherSuite::TLS13_AES_256_GCM_SHA384),
            ("firefox", CipherSuite::TLS13_CHACHA20_POLY1305_SHA256),
            ("safari", CipherSuite::TLS13_AES_256_GCM_SHA384),
            ("ios", CipherSuite::TLS13_AES_256_GCM_SHA384),
        ] {
            config.fingerprint = Some(name.into());
            let (_, client) = client_config("proxy.test", &config).unwrap();
            assert_eq!(client.alpn_protocols, [b"h2".to_vec()]);
            let suites = &client.crypto_provider().cipher_suites;
            assert_eq!(suites[0].suite(), CipherSuite::TLS13_AES_128_GCM_SHA256);
            assert_eq!(suites[1].suite(), second);
            assert_eq!(suites.len(), tls_provider().cipher_suites.len());
        }
    }
}
