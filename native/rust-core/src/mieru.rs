use base64::{
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD},
    Engine,
};
use prost::Message;
use url::Url;

use crate::BridgeResult;

// ClientConfig wire fields shared by the official Mieru codec and IceDesk.
#[derive(Message)]
struct Config {
    #[prost(message, repeated, tag = "1")]
    profiles: Vec<Profile>,
}

#[derive(Message)]
struct Profile {
    #[prost(string, tag = "1")]
    name: String,
    #[prost(message, optional, tag = "2")]
    user: Option<User>,
    #[prost(message, repeated, tag = "3")]
    endpoints: Vec<Endpoint>,
    #[prost(int32, optional, tag = "4")]
    mtu: Option<i32>,
    #[prost(message, optional, tag = "5")]
    multiplexing: Option<Multiplexing>,
    #[prost(int32, optional, tag = "6")]
    handshake: Option<i32>,
    #[prost(bytes, optional, tag = "7")]
    traffic_pattern: Option<Vec<u8>>,
    #[prost(bytes, optional, tag = "8")]
    dialer: Option<Vec<u8>>,
}

#[derive(Message)]
struct User {
    #[prost(string, tag = "1")]
    name: String,
    #[prost(string, tag = "2")]
    password: String,
}

#[derive(Message)]
struct Endpoint {
    #[prost(string, tag = "1")]
    ip: String,
    #[prost(string, tag = "2")]
    domain: String,
    #[prost(message, repeated, tag = "3")]
    bindings: Vec<Binding>,
}

#[derive(Message)]
struct Binding {
    #[prost(int32, tag = "1")]
    port: i32,
    #[prost(int32, tag = "2")]
    transport: i32,
    #[prost(string, tag = "3")]
    range: String,
}

#[derive(Message)]
struct Multiplexing {
    #[prost(int32, optional, tag = "1")]
    level: Option<i32>,
}

pub(crate) fn normalize(link: &str) -> BridgeResult<String> {
    let invalid = || "invalid Mieru share link";
    if link.len() > 4 * 1024 * 1024 {
        return Err("Mieru share link exceeds 4 MiB".into());
    }
    let (scheme, data) = link.split_once("://").ok_or_else(invalid)?;
    if !scheme.eq_ignore_ascii_case("mieru") {
        return Err(invalid().into());
    }
    let bytes = [STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD]
        .into_iter()
        .find_map(|encoding| encoding.decode(data).ok())
        .ok_or_else(invalid)?;
    let config = Config::decode(bytes.as_slice()).map_err(|_| invalid())?;
    if !(1..=1024).contains(&config.profiles.len()) {
        return Err("Mieru configuration must contain 1-1024 profiles".into());
    }
    let mut lines = Vec::new();
    for profile in config.profiles {
        let user = profile.user.ok_or_else(invalid)?;
        if user.name.is_empty()
            || user.password.is_empty()
            || profile.name.trim().is_empty()
            || profile.endpoints.is_empty()
        {
            return Err(invalid().into());
        }
        if profile.dialer.is_some_and(|dialer| !dialer.is_empty()) {
            return Err("embedded Mieru dialer configuration is unsupported".into());
        }
        let mux = option_name(
            profile.multiplexing.and_then(|mux| mux.level),
            &[
                "MULTIPLEXING_DEFAULT",
                "MULTIPLEXING_OFF",
                "MULTIPLEXING_LOW",
                "MULTIPLEXING_MIDDLE",
                "MULTIPLEXING_HIGH",
            ],
        )?;
        let handshake = option_name(
            profile.handshake,
            &[
                "HANDSHAKE_DEFAULT",
                "HANDSHAKE_STANDARD",
                "HANDSHAKE_NO_WAIT",
            ],
        )?;
        for endpoint in profile.endpoints {
            if lines.len() >= 4096 || !(1..=1024).contains(&endpoint.bindings.len()) {
                return Err("invalid Mieru endpoint or binding count".into());
            }
            let address = if endpoint.domain.is_empty() {
                &endpoint.ip
            } else {
                &endpoint.domain
            };
            let host = url::Host::parse(address)
                .or_else(|_| {
                    address
                        .parse::<std::net::Ipv6Addr>()
                        .map(url::Host::Ipv6)
                        .map_err(|_| url::ParseError::InvalidIpv6Address)
                })
                .map_err(|_| invalid())?;
            let mut uri = Url::parse(&format!("mierus://{host}")).map_err(|_| invalid())?;
            uri.set_username(&user.name).map_err(|_| invalid())?;
            uri.set_password(Some(&user.password))
                .map_err(|_| invalid())?;
            {
                let mut query = uri.query_pairs_mut();
                query.append_pair("profile", &profile.name);
                if let Some(mtu) = profile.mtu {
                    query.append_pair("mtu", &mtu.to_string());
                }
                if let Some(mux) = mux {
                    query.append_pair("multiplexing", mux);
                }
                if let Some(handshake) = handshake {
                    query.append_pair("handshake-mode", handshake);
                }
                if let Some(pattern) = &profile.traffic_pattern {
                    query.append_pair("traffic-pattern", &STANDARD.encode(pattern));
                }
                for binding in endpoint.bindings {
                    let range = if binding.range.is_empty() {
                        binding.port.to_string()
                    } else {
                        binding.range
                    };
                    let (first, last) = range.split_once('-').unwrap_or((&range, &range));
                    let first = first.parse::<u16>().map_err(|_| invalid())?;
                    let last = last.parse::<u16>().map_err(|_| invalid())?;
                    if first == 0 || last < first {
                        return Err(invalid().into());
                    }
                    let transport = match binding.transport {
                        1 => "UDP",
                        2 => "TCP",
                        _ => return Err(invalid().into()),
                    };
                    query
                        .append_pair("port", &range)
                        .append_pair("protocol", transport);
                }
            }
            lines.push(uri.to_string());
        }
    }
    Ok(lines.join("\n"))
}

fn option_name(value: Option<i32>, names: &[&'static str]) -> BridgeResult<Option<&'static str>> {
    value
        .map(|value| {
            names
                .get(value as usize)
                .copied()
                .ok_or_else(|| "invalid Mieru profile option".into())
        })
        .transpose()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_protobuf_to_one_uri_per_endpoint_with_paired_bindings() {
        let config = Config {
            profiles: vec![Profile {
                name: "test + profile".into(),
                user: Some(User {
                    name: "user+name".into(),
                    password: "p@ss:word".into(),
                }),
                endpoints: vec![
                    Endpoint {
                        ip: "2001:db8::1".into(),
                        bindings: vec![
                            Binding {
                                port: 443,
                                transport: 2,
                                ..Default::default()
                            },
                            Binding {
                                range: "1234-1237".into(),
                                transport: 1,
                                ..Default::default()
                            },
                        ],
                        ..Default::default()
                    },
                    Endpoint {
                        domain: "example.test".into(),
                        bindings: vec![Binding {
                            port: 8443,
                            transport: 2,
                            ..Default::default()
                        }],
                        ..Default::default()
                    },
                ],
                mtu: Some(1400),
                handshake: Some(2),
                traffic_pattern: Some(vec![8, 42]),
                ..Default::default()
            }],
        };
        let result = normalize(&format!(
            "mieru://{}",
            STANDARD.encode(config.encode_to_vec())
        ))
        .unwrap();
        let links: Vec<_> = result
            .lines()
            .map(|line| Url::parse(line).unwrap())
            .collect();
        assert_eq!(links.len(), 2);
        assert_eq!(links[0].host_str(), Some("[2001:db8::1]"));
        assert_eq!(links[1].host_str(), Some("example.test"));
        let options: Vec<_> = links[0].query_pairs().collect();
        assert_eq!(
            options
                .iter()
                .map(|(key, value)| (key.as_ref(), value.as_ref()))
                .collect::<Vec<_>>(),
            [
                ("profile", "test + profile"),
                ("mtu", "1400"),
                ("handshake-mode", "HANDSHAKE_NO_WAIT"),
                ("traffic-pattern", "CCo="),
                ("port", "443"),
                ("protocol", "TCP"),
                ("port", "1234-1237"),
                ("protocol", "UDP"),
            ]
        );
        assert!(normalize("mieru://%%%").is_err());
    }
}
