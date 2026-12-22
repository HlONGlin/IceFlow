use std::{
    collections::HashMap,
    fmt::Write as _,
    io,
    net::{IpAddr, SocketAddr},
    panic::{catch_unwind, AssertUnwindSafe},
    path::PathBuf,
    ptr,
    sync::{Mutex, MutexGuard, OnceLock},
    time::{Duration, Instant},
};

use icecore::{
    probe_outbound_delay, AppLockConfig, ConnectionFilter, IceCoreEngine, Network,
    OutboundRegistry, OutboundResolver, TargetAddr, UidLookupResult,
};
use jni::{
    objects::{JObject, JString, JValue},
    sys::{jboolean, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE},
    JNIEnv,
};
use tokio::runtime::{Builder, Runtime};

mod config;
mod mieru;

type BridgeResult<T> = Result<T, Box<dyn std::error::Error + Send + Sync>>;

#[derive(Default)]
struct State {
    engine: Option<IceCoreEngine>,
    assets_dir: Option<PathBuf>,
}

fn state() -> MutexGuard<'static, State> {
    static STATE: Mutex<State> = Mutex::new(State {
        engine: None,
        assets_dir: None,
    });
    STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn runtime() -> io::Result<&'static Runtime> {
    static RUNTIME: OnceLock<io::Result<Runtime>> = OnceLock::new();
    RUNTIME
        .get_or_init(|| {
            Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
        })
        .as_ref()
        .map_err(|error| io::Error::new(error.kind(), error.to_string()))
}

fn guarded<T>(operation: impl FnOnce() -> BridgeResult<T>) -> BridgeResult<T> {
    catch_unwind(AssertUnwindSafe(operation)).unwrap_or_else(|_| {
        log::error!("panic in IceCore JNI");
        Err("IceCore native operation panicked".into())
    })
}

fn java_string(env: &mut JNIEnv, value: &JString) -> BridgeResult<String> {
    Ok(env.get_string(value)?.into())
}

fn return_string(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map_or(ptr::null_mut(), |value| value.into_raw())
}

fn status(env: &mut JNIEnv, action: impl FnOnce(&mut JNIEnv) -> BridgeResult<()>) -> jstring {
    match guarded(|| action(env)) {
        Ok(()) => ptr::null_mut(),
        Err(error) => return_string(env, &error.to_string()),
    }
}

fn response(env: &mut JNIEnv, action: impl FnOnce(&mut JNIEnv) -> BridgeResult<String>) -> jstring {
    let value = match guarded(|| action(env)) {
        Ok(value) => format!("OK:{value}"),
        Err(error) => format!("ERR:{error}"),
    };
    return_string(env, &value)
}

fn boolean(operation: impl FnOnce() -> BridgeResult<bool>) -> jboolean {
    if guarded(operation).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

fn complete(operation: impl FnOnce() -> BridgeResult<()>) {
    if let Err(error) = guarded(operation) {
        log::error!("{error}");
    }
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeSetVpnService(
    env: JNIEnv,
    _receiver: JObject,
    service: JObject,
) -> jboolean {
    boolean(|| {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_tag("IceCore")
                    .with_max_level(log::LevelFilter::Info),
            );
            if service.is_null() {
                icecore::set_socket_protector(None);
            } else {
                let vm = env.get_java_vm()?;
                let service = env.new_global_ref(service)?;
                icecore::set_socket_protector(Some(std::sync::Arc::new(move |fd| {
                    let mut env = vm
                        .attach_current_thread_as_daemon()
                        .map_err(io::Error::other)?;
                    let result = env.call_method(
                        service.as_obj(),
                        "protect",
                        "(I)Z",
                        &[jni::objects::JValue::Int(fd)],
                    );
                    if env.exception_check().map_err(io::Error::other)? {
                        env.exception_clear().map_err(io::Error::other)?;
                        return Err(io::Error::other("VpnService.protect threw an exception"));
                    }
                    if result
                        .and_then(|value| value.z())
                        .map_err(io::Error::other)?
                    {
                        Ok(())
                    } else {
                        Err(io::Error::new(
                            io::ErrorKind::PermissionDenied,
                            "VpnService.protect refused the socket",
                        ))
                    }
                })));
            }
            Ok(true)
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = env;
            Ok(service.is_null())
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativePrepareAssets(
    mut env: JNIEnv,
    _receiver: JObject,
    dir: JString,
) {
    complete(|| {
        let dir = java_string(&mut env, &dir)?;
        state().assets_dir = (!dir.is_empty()).then(|| PathBuf::from(dir));
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeValidateAsset(
    mut env: JNIEnv,
    _receiver: JObject,
    path: JString,
    kind: JString,
) -> jstring {
    status(&mut env, |env| {
        config::validate_asset(&java_string(env, &path)?, &java_string(env, &kind)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeValidateConfig(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
) -> jstring {
    status(&mut env, |env| {
        config::validate(&java_string(env, &config_json)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeStart(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
) -> jstring {
    status(&mut env, |env| {
        let config = config::parse(&java_string(env, &config_json)?)?;
        let mut state = state();
        if state.engine.is_some() {
            return Err("IceCore is already running".into());
        }
        let geo = config::load_geo(&config, state.assets_dir.as_deref())?;
        state.engine = Some(runtime()?.block_on(IceCoreEngine::start_with_geo(config, geo))?);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeAttachTun(
    mut env: JNIEnv,
    _receiver: JObject,
    fd: jint,
    mtu: jint,
    ipv4: JString,
    ipv6: JString,
    dns_hijack: jboolean,
    override_destination: jboolean,
) -> jstring {
    status(&mut env, |env| {
        #[cfg(unix)]
        {
            let mtu = u16::try_from(mtu).map_err(|_| "invalid TUN MTU")?;
            if mtu < 1280 {
                return Err("invalid TUN MTU".into());
            }
            let ipv4 = java_string(env, &ipv4)?;
            let ipv6 = java_string(env, &ipv6)?;
            let config = icecore::TunConfig {
                enabled: true,
                mtu: Some(mtu),
                ipv4: (!ipv4.is_empty()).then_some(ipv4),
                ipv6_enabled: !ipv6.is_empty(),
                ipv6: (!ipv6.is_empty()).then_some(ipv6),
                dns_hijack: dns_hijack == JNI_TRUE,
                override_destination: override_destination == JNI_TRUE,
                tcp_buffer_size: Some(128 * 1024),
                ..Default::default()
            };
            let state = state();
            let engine = state.engine.as_ref().ok_or("IceCore is stopped")?;
            runtime()?.block_on(async {
                let device = icecore::tun::FdTunDevice::from_borrowed_fd(fd, usize::from(mtu))?;
                engine.attach_tun_device(config, Box::new(device)).await
            })?;
            Ok(())
        }
        #[cfg(not(unix))]
        {
            let _ = (env, fd, mtu, ipv4, ipv6, dns_hijack, override_destination);
            Err("TUN descriptor attachment requires Unix".into())
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeStopTun(
    _env: JNIEnv,
    _receiver: JObject,
) {
    complete(|| {
        if let Some(engine) = state().engine.as_ref() {
            runtime()?.block_on(engine.detach_tun());
        }
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeSetUidResolver(
    env: JNIEnv,
    _receiver: JObject,
    resolver: JObject,
) -> jboolean {
    boolean(|| {
        if resolver.is_null() {
            icecore::set_uid_resolver(None);
            return Ok(true);
        }
        let vm = env.get_java_vm()?;
        let resolver = env.new_global_ref(resolver)?;
        icecore::set_uid_resolver(Some(std::sync::Arc::new(
            move |network, source, remote| {
                let Ok(mut env) = vm.attach_current_thread_as_daemon() else {
                    return UidLookupResult::NotFound;
                };
                let is_udp = matches!(network, Network::Udp);
                let Ok(src_ip) = env.new_string(source.ip().to_string()) else {
                    return UidLookupResult::NotFound;
                };
                let dst_ip_str = remote.map(|r| r.ip().to_string()).unwrap_or_default();
                let Ok(dst_ip) = env.new_string(dst_ip_str) else {
                    return UidLookupResult::NotFound;
                };
                let dst_port = remote.map_or(0i32, |r| i32::from(r.port()));
                let result = env.call_method(
                    resolver.as_obj(),
                    "resolveOwner",
                    "(ZLjava/lang/String;ILjava/lang/String;I)Ljava/lang/String;",
                    &[
                        JValue::Bool(if is_udp { JNI_TRUE } else { JNI_FALSE }),
                        JValue::Object(&src_ip),
                        JValue::Int(i32::from(source.port())),
                        JValue::Object(&dst_ip),
                        JValue::Int(dst_port),
                    ],
                );
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                    return UidLookupResult::NotFound;
                }
                let Ok(obj) = result.and_then(|value| value.l()) else {
                    return UidLookupResult::NotFound;
                };
                if obj.is_null() {
                    return UidLookupResult::NotFound;
                }
                let jstr = JString::from(obj);
                let Ok(text) = env.get_string(&jstr) else {
                    return UidLookupResult::NotFound;
                };
                parse_uid_lookup(&String::from(text))
            },
        )));
        Ok(true)
    })
}

fn parse_uid_lookup(raw: &str) -> UidLookupResult {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return UidLookupResult::NotFound;
    }
    if trimmed == "DENIED" {
        return UidLookupResult::AccessDenied;
    }
    if trimmed == "AMBIGUOUS" {
        return UidLookupResult::Ambiguous;
    }
    if let Some(rest) = trimmed.strip_prefix("FOUND:") {
        if let Some((uid_str, pkg)) = rest.split_once('|') {
            if let Ok(uid) = uid_str.trim().parse::<u32>() {
                let pkg = pkg.trim();
                if !pkg.is_empty() {
                    return UidLookupResult::Found {
                        uid,
                        package_name: pkg.to_owned(),
                    };
                }
            }
        }
    }
    UidLookupResult::NotFound
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeReload(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
    close_existing: jboolean,
) -> jstring {
    status(&mut env, |env| {
        let config = config::parse(&java_string(env, &config_json)?)?;
        let state = state();
        let engine = state.engine.as_ref().ok_or("IceCore is stopped")?;
        let geo = config::load_geo(&config, state.assets_dir.as_deref())?;
        runtime()?.block_on(engine.reload(config))?;
        if let Some(geo) = geo {
            engine.set_geo(geo);
        }
        if close_existing == JNI_TRUE {
            engine.telemetry().close_all();
        }
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeUpdateAppLocks(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
) -> jstring {
    response(&mut env, |env| {
        let raw = java_string(env, &config_json)?;
        let cfg: Option<AppLockConfig> = if raw.trim().is_empty() || raw.trim() == "null" {
            None
        } else {
            Some(serde_json::from_str(&raw)?)
        };
        let state = state();
        let engine = state.engine.as_ref().ok_or("IceCore is stopped")?;
        let result = runtime()?.block_on(engine.update_app_locks(cfg))?;
        Ok(serde_json::to_string(&result)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeAppLockDiagnostics(
    env: JNIEnv,
    _receiver: JObject,
) -> jstring {
    guarded(|| {
        let diag = state()
            .engine
            .as_ref()
            .map(IceCoreEngine::app_lock_diagnostics)
            .unwrap_or_default();
        Ok(return_string(&env, &serde_json::to_string(&diag)?))
    })
    .unwrap_or_else(|_| return_string(&env, "{}"))
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeConnectionsSnapshot(
    env: JNIEnv,
    _receiver: JObject,
) -> jstring {
    guarded(|| {
        let list = state()
            .engine
            .as_ref()
            .map(|engine| engine.telemetry().connections_snapshot())
            .unwrap_or_default();
        Ok(return_string(&env, &serde_json::to_string(&list)?))
    })
    .unwrap_or_else(|_| return_string(&env, "[]"))
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeCloseConnection(
    mut env: JNIEnv,
    _receiver: JObject,
    id: JString,
) -> jboolean {
    boolean(|| {
        let id = java_string(&mut env, &id)?;
        let closed = state()
            .engine
            .as_ref()
            .is_some_and(|engine| engine.telemetry().close_connection(&id));
        Ok(closed)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeCloseConnections(
    mut env: JNIEnv,
    _receiver: JObject,
    filter_kind: JString,
    filter_value: JString,
) -> jstring {
    response(&mut env, |env| {
        let kind = java_string(env, &filter_kind)?;
        let value = java_string(env, &filter_value)?;
        let filter = match kind.trim().to_ascii_lowercase().as_str() {
            "" | "all" => ConnectionFilter::All,
            "process_id" | "uid" => ConnectionFilter::ProcessId(value.trim().parse::<u32>()?),
            "process_path" | "package" => ConnectionFilter::ProcessPath(value),
            "app_lock_id" => ConnectionFilter::AppLockId(value),
            "older_policy" => ConnectionFilter::OlderPolicy(value.trim().parse::<u64>()?),
            other => return Err(format!("unknown connection filter: {other}").into()),
        };
        let state = state();
        let engine = state.engine.as_ref().ok_or("IceCore is stopped")?;
        let result = runtime()?.block_on(engine.close_connections(filter));
        Ok(serde_json::to_string(&result)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeStop(
    _env: JNIEnv,
    _receiver: JObject,
) {
    complete(|| {
        let engine = state().engine.take();
        if let Some(engine) = engine {
            let rt = runtime()?;
            let _ = rt.block_on(async {
                let _ = tokio::time::timeout(Duration::from_millis(4000), engine.stop()).await;
            });
        }
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeProbeUdp(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
    target_tag: JString,
    dns_host: JString,
    dns_port: jint,
    timeout_ms: jlong,
) -> jstring {
    response(&mut env, |env| {
        let config = config::parse(&java_string(env, &config_json)?)?;
        let target = java_string(env, &target_tag)?;
        let dns_host = java_string(env, &dns_host)?;
        let port = u16::try_from(dns_port).map_err(|_| "invalid UDP probe port")?;
        let timeout = Duration::from_millis(timeout_ms.max(500) as u64);
        let delay_ms = runtime()?.block_on(probe_udp_dns(
            &config.outbounds,
            &target,
            &dns_host,
            port,
            timeout,
        ))?;
        Ok(delay_ms.to_string())
    })
}

async fn probe_udp_dns(
    outbounds: &[icecore::OutboundConfig],
    target_tag: &str,
    dns_host: &str,
    dns_port: u16,
    timeout: Duration,
) -> BridgeResult<u64> {
    let registry = OutboundRegistry::from_configs(outbounds)?;
    let outbound = registry
        .resolve(target_tag)
        .ok_or_else(|| format!("outbound {target_tag:?} not found"))?;
    let dest = match dns_host.trim().parse::<IpAddr>() {
        Ok(ip) => TargetAddr::Ip(SocketAddr::new(ip, dns_port)),
        Err(_) => TargetAddr::Domain(dns_host.trim().to_owned(), dns_port),
    };
    // Minimal DNS query for example.com (IN A, RD=1, txid=0x1C3F)
    let query: [u8; 29] = [
        0x1c, 0x3f, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07, b'e', b'x',
        b'a', b'm', b'p', b'l', b'e', 0x03, b'c', b'o', b'm', 0x00, 0x00, 0x01, 0x00, 0x01,
    ];
    let started = Instant::now();
    tokio::time::timeout(timeout, async {
        let sock = outbound.dial_udp().await?;
        sock.send_to(&query, &dest).await?;
        let mut buf = [0u8; 512];
        let (n, _) = sock.recv_from(&mut buf).await?;
        if n < 12 || buf[0] != 0x1c || buf[1] != 0x3f || (buf[2] & 0x80) == 0 {
            return Err::<(), Box<dyn std::error::Error + Send + Sync>>(
                "invalid UDP DNS probe response".into(),
            );
        }
        Ok(())
    })
    .await
    .map_err(|_| "UDP probe timed out")??;
    Ok(started.elapsed().as_millis().max(1) as u64)
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeOnNetworkChange(
    mut env: JNIEnv,
    _receiver: JObject,
) -> jstring {
    status(&mut env, |_| {
        if let Some(engine) = state().engine.as_ref() {
            engine.on_network_change(None)?;
        }
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeIsCoreRunning(
    _env: JNIEnv,
    _receiver: JObject,
) -> jboolean {
    boolean(|| Ok(state().engine.is_some()))
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeIsHealthy(
    _env: JNIEnv,
    _receiver: JObject,
) -> jboolean {
    boolean(|| {
        Ok(state()
            .engine
            .as_ref()
            .is_some_and(IceCoreEngine::is_tun_running))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeStats(
    env: JNIEnv,
    _receiver: JObject,
) -> jlongArray {
    guarded(|| {
        let stats = state()
            .engine
            .as_ref()
            .map(|engine| engine.telemetry().traffic_snapshot());
        let totals = stats.map_or([0, 0], |stats| [stats.upload_total, stats.download_total]);
        let array = env.new_long_array(2)?;
        env.set_long_array_region(
            &array,
            0,
            &totals.map(|value| value.min(jlong::MAX as u64) as jlong),
        )?;
        Ok(array.into_raw())
    })
    .unwrap_or(ptr::null_mut())
}

fn format_stats(stats: HashMap<String, (u64, u64)>) -> String {
    let mut stats: Vec<_> = stats.into_iter().collect();
    stats.sort_unstable_by(|(left, _), (right, _)| left.cmp(right));
    let mut output = String::new();
    for (tag, (upload, download)) in stats {
        writeln!(output, "outbound>>>{tag}>>>traffic>>>uplink,{upload}").unwrap();
        writeln!(output, "outbound>>>{tag}>>>traffic>>>downlink,{download}").unwrap();
    }
    output
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeQueryStats(
    env: JNIEnv,
    _receiver: JObject,
) -> jstring {
    guarded(|| {
        let stats = state().engine.as_ref().map_or_else(HashMap::new, |engine| {
            engine.telemetry().outbound_traffic_snapshot()
        });
        Ok(return_string(&env, &format_stats(stats)))
    })
    .unwrap_or_else(|_| return_string(&env, ""))
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeMeasureDelay(
    mut env: JNIEnv,
    _receiver: JObject,
    config_json: JString,
    target_tag: JString,
    url: JString,
    timeout_ms: jlong,
) -> jstring {
    response(&mut env, |env| {
        let config = config::parse(&java_string(env, &config_json)?)?;
        let target = java_string(env, &target_tag)?;
        let url = java_string(env, &url)?;
        let timeout = Duration::from_millis(timeout_ms.max(500) as u64);
        let delay = runtime()?.block_on(probe_outbound_delay(
            &config.outbounds,
            config.dns.as_ref(),
            &target,
            &url,
            timeout,
        ))?;
        Ok(delay.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeNormalizeMieruLink(
    mut env: JNIEnv,
    _receiver: JObject,
    link: JString,
) -> jstring {
    response(&mut env, |env| mieru::normalize(&java_string(env, &link)?))
}

#[no_mangle]
pub extern "system" fn Java_com_iceflow_core_IceCoreBridge_nativeVersion(
    env: JNIEnv,
    _receiver: JObject,
) -> jstring {
    guarded(|| {
        Ok(return_string(
            &env,
            &format!(
                "IceCore {} ({} protocols)",
                icecore::VERSION,
                icecore::compiled_protocols().len()
            ),
        ))
    })
    .unwrap_or(ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stats_are_ordered_and_xray_compatible() {
        assert_eq!(format_stats(HashMap::new()), "");
        let stats = HashMap::from([("z".into(), (2, 3)), ("a".into(), (5, 7))]);
        assert_eq!(
            format_stats(stats),
            concat!(
                "outbound>>>a>>>traffic>>>uplink,5\n",
                "outbound>>>a>>>traffic>>>downlink,7\n",
                "outbound>>>z>>>traffic>>>uplink,2\n",
                "outbound>>>z>>>traffic>>>downlink,3\n",
            )
        );
    }

    #[test]
    fn uid_lookup_parser_handles_all_variants() {
        assert_eq!(parse_uid_lookup(""), UidLookupResult::NotFound);
        assert_eq!(parse_uid_lookup("DENIED"), UidLookupResult::AccessDenied);
        assert_eq!(parse_uid_lookup("AMBIGUOUS"), UidLookupResult::Ambiguous);
        assert_eq!(
            parse_uid_lookup("FOUND:10234|com.example.app,com.example.shared"),
            UidLookupResult::Found {
                uid: 10234,
                package_name: "com.example.app,com.example.shared".into(),
            }
        );
        assert_eq!(parse_uid_lookup("FOUND:bad|pkg"), UidLookupResult::NotFound);
    }
}
