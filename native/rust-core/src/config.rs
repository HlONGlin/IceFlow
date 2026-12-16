use std::{collections::HashSet, io, path::Path, sync::Arc};

use icecore::{CoreConfig, GeoMatcher, IceCoreEngine, RuleKind};

use crate::BridgeResult;

pub(crate) fn parse(json: &str) -> BridgeResult<CoreConfig> {
    Ok(serde_json::from_str(json)?)
}

pub(crate) fn validate(json: &str) -> BridgeResult<()> {
    IceCoreEngine::validate_config(&parse(json)?)?;
    Ok(())
}

#[derive(Default)]
struct GeoTags {
    geosite: HashSet<String>,
    geoip: HashSet<String>,
}

impl GeoTags {
    fn read(config: &CoreConfig) -> Self {
        let mut tags = Self::default();
        for rule in config
            .rules
            .iter()
            .chain(config.rule_sets.values().flatten())
        {
            match rule.kind {
                RuleKind::GeoSite => Self::insert(&mut tags.geosite, &rule.value, "geosite:"),
                RuleKind::GeoIp => Self::insert(&mut tags.geoip, &rule.value, "geoip:"),
                RuleKind::And | RuleKind::Or | RuleKind::Not => {
                    for (kind, value) in rule.value.lines().filter_map(|line| line.split_once('='))
                    {
                        match kind.trim() {
                            "GEOSITE" | "GEO-SITE" => {
                                Self::insert(&mut tags.geosite, value, "geosite:")
                            }
                            "GEOIP" | "GEO-IP" => Self::insert(&mut tags.geoip, value, "geoip:"),
                            _ => {}
                        }
                    }
                }
                _ => {}
            }
        }
        if let Some(dns) = &config.dns {
            for pattern in dns
                .nameserver_policy
                .keys()
                .chain(&dns.fallback_filter_domains)
            {
                let pattern = pattern.trim().to_ascii_lowercase();
                if let Some(tag) = pattern.strip_prefix("geosite:") {
                    Self::insert(&mut tags.geosite, tag, "geosite:");
                }
            }
            if let Some(tag) = &dns.fallback_filter_geoip {
                Self::insert(&mut tags.geoip, tag, "geoip:");
            }
        }
        tags
    }

    fn insert(set: &mut HashSet<String>, value: &str, prefix: &str) {
        let value = value.trim().to_ascii_lowercase();
        let value = value.strip_prefix(prefix).unwrap_or(&value).trim();
        if !value.is_empty() {
            set.insert(value.to_owned());
        }
    }
}

pub(crate) fn load_geo(
    config: &CoreConfig,
    dir: Option<&Path>,
) -> BridgeResult<Option<Arc<GeoMatcher>>> {
    let Some(dir) = dir else {
        return Ok(None);
    };
    let tags = GeoTags::read(config);
    let mut matcher = GeoMatcher::new();
    let mut loaded = 0;
    type LoadTags = fn(&mut GeoMatcher, &[u8], &HashSet<String>) -> icecore::Result<usize>;
    let datasets: [(_, _, LoadTags); 2] = [
        ("geosite.dat", &tags.geosite, GeoMatcher::load_geosite_tags),
        ("geoip.dat", &tags.geoip, GeoMatcher::load_geoip_tags),
    ];
    for (file, tags, load) in datasets {
        if tags.is_empty() {
            continue;
        }
        let path = dir.join(file);
        match std::fs::read(&path) {
            Ok(bytes) => {
                loaded += load(&mut matcher, &bytes, tags)
                    .map_err(|error| format!("{}: {error}", path.display()))?
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(format!("{}: {error}", path.display()).into()),
        }
    }
    Ok((loaded != 0).then(|| Arc::new(matcher)))
}

pub(crate) fn validate_asset(path: &str, kind: &str) -> BridgeResult<()> {
    let bytes = std::fs::read(path)?;
    match kind {
        "geosite" | "geosite.dat" => GeoMatcher::validate_geosite_bytes(&bytes)?,
        "geoip" | "geoip.dat" => GeoMatcher::validate_geoip_bytes(&bytes)?,
        _ => return Err("unknown geo asset kind".into()),
    };
    Ok(())
}

#[cfg(test)]
pub(crate) const CONFIG: &str = r#"{
    "mode":"RULE", "inbound":{"listen":"127.0.0.1"},
    "default_proxy":"DIRECT", "outbounds":[], "rules":[]
}"#;

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn validation_checks_json_dns_outbounds_and_rules() {
        validate(CONFIG).unwrap();
        assert!(validate("{").is_err());
        let base: serde_json::Value = serde_json::from_str(CONFIG).unwrap();
        for (key, invalid) in [
            ("dns", json!({"nameservers":["tls://"]})),
            (
                "outbounds",
                json!([{"type":"direct","name":"duplicate"},{"type":"direct","name":"duplicate"}]),
            ),
            (
                "rules",
                json!([{"kind":"IP-CIDR","value":"broken","target":"DIRECT"}]),
            ),
        ] {
            let mut config = base.clone();
            config[key] = invalid;
            assert!(validate(&config.to_string()).is_err(), "{key}");
        }
    }

    #[test]
    fn extracts_rule_set_logical_and_dns_tags() {
        let mut config: serde_json::Value = serde_json::from_str(CONFIG).unwrap();
        config["rules"] = json!([
            {"kind":"GEOSITE","value":"Geosite:CN@!CN","target":"DIRECT"},
            {"kind":"AND","value":"GEOSITE=Video\nGEOIP=geoip:US","target":"DIRECT"}
        ]);
        config["rule_sets"] =
            json!({"local":[{"kind":"GEOIP","value":"Private","target":"DIRECT"}]});
        config["dns"] = json!({
            "nameserver_policy":{"Geosite:Microsoft":["1.1.1.1"],"+.example.test":["1.1.1.1"]},
            "fallback_filter_geoip":"geoip:CN",
            "fallback_filter_domains":["geosite:Video", "geosite:Game"]
        });
        let tags = GeoTags::read(&parse(&config.to_string()).unwrap());
        assert_eq!(
            tags.geosite,
            ["cn@!cn", "video", "microsoft", "game"]
                .map(str::to_owned)
                .into()
        );
        assert_eq!(
            tags.geoip,
            ["us", "private", "cn"].map(str::to_owned).into()
        );
    }
}
