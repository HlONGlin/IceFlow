//! Android socket-owner UID/package resolver hook.
//!
//! Android's `VpnService` can identify the owning application UID of a TUN flow
//! on API 29+ via `ConnectivityManager.getConnectionOwnerUid(...)` and resolve
//! it to package name(s) via `PackageManager.getPackagesForUid(uid)`.
//!
//! Because `icecore` is platform-neutral, the host JNI layer registers a
//! [`UidResolver`] callback once when `VpnService` starts.

use std::{
    net::SocketAddr,
    sync::{Arc, RwLock},
};

use crate::{
    process::{Identity, Lookup},
    types::Network,
};

/// Result of resolving an Android socket owner.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum UidLookupResult {
    /// Resolved owning UID and package name (comma-separated when UID is shared).
    Found { uid: u32, package_name: String },
    /// Owner could not be determined (e.g. API < 29 or transient socket).
    NotFound,
    /// Calling process lacks permission to query connection owner.
    AccessDenied,
    /// Multiple owners matched ambiguously.
    Ambiguous,
}

/// Callback invoked by `icecore` on Android to attribute a local flow to a UID/package.
pub type UidResolver =
    Arc<dyn Fn(Network, SocketAddr, Option<SocketAddr>) -> UidLookupResult + Send + Sync>;

static UID_RESOLVER: RwLock<Option<UidResolver>> = RwLock::new(None);

/// Installs or clears the callback used to resolve Android socket owners.
pub fn set_uid_resolver(resolver: Option<UidResolver>) {
    *UID_RESOLVER.write().unwrap_or_else(|e| e.into_inner()) = resolver;
}

#[cfg_attr(windows, allow(dead_code))]
pub(crate) fn lookup(network: Network, source: SocketAddr, remote: Option<SocketAddr>) -> Lookup {
    let resolver = UID_RESOLVER
        .read()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let Some(resolver) = resolver else {
        return Lookup::NotFound;
    };
    match resolver(network, source, remote) {
        UidLookupResult::Found { uid, package_name } if !package_name.trim().is_empty() => {
            Lookup::Found(Identity {
                pid: uid,
                #[cfg(windows)]
                created: 0,
                path: package_name.trim().to_ascii_lowercase(),
                ancestors: Vec::new(),
            })
        }
        UidLookupResult::Found { .. } | UidLookupResult::NotFound => Lookup::NotFound,
        UidLookupResult::AccessDenied => Lookup::AccessDenied,
        UidLookupResult::Ambiguous => Lookup::Ambiguous,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        app_lock::AppLockPolicy, AppLockAction, AppLockConfig, AppLockRule, AppMatcher,
    };

    #[test]
    fn android_package_matcher_handles_single_and_shared_uids() {
        let policy = AppLockPolicy::compile(Some(AppLockConfig {
            enabled: true,
            close_connections: true,
            strict_unknown_process: false,
            rules: vec![AppLockRule {
                id: "lock-telegram".into(),
                enabled: true,
                matcher: AppMatcher::AndroidPackage("org.telegram.messenger".into()),
                action: AppLockAction::ProxyOnly {
                    outbound: "proxy".into(),
                },
                include_children: false,
            }],
        }))
        .unwrap();

        let shared = Identity {
            pid: 10312,
            #[cfg(windows)]
            created: 0,
            path: "com.other.helper,org.telegram.messenger".into(),
            ancestors: Vec::new(),
        };
        let matched = policy.select(Some(&shared)).expect("must match shared uid");
        assert_eq!(matched.id, "lock-telegram");

        let unrelated = Identity {
            pid: 10313,
            #[cfg(windows)]
            created: 0,
            path: "com.unrelated.app".into(),
            ancestors: Vec::new(),
        };
        assert!(policy.select(Some(&unrelated)).is_none());
    }
}
