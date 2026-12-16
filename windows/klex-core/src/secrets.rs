//! Tokens and API keys (port of `SecretStore`): Windows Credential Manager on Windows (target
//! `Klex:<key>`), the kernel keyring (keyutils) on Linux. Nothing secret is ever written to
//! `settings.json` or logged.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

/// Plex account token (the owner's) and the active Plex Home user's token.
pub const PLEX_ACCOUNT_TOKEN: &str = "token.plex";
pub const PLEX_ACTIVE_TOKEN: &str = "token.plex.active";

/// The token key for a Jellyfin/Emby source (`token.jf:<id>`).
pub fn source_token_key(source_id: &str) -> String {
    format!("token.{source_id}")
}

pub trait SecretStore: Send + Sync {
    fn get(&self, key: &str) -> Option<String>;
    fn set(&self, key: &str, value: &str) -> Result<(), String>;
    fn delete(&self, key: &str);
}

/// In memory only (tests, or when no OS store is available).
#[derive(Default, Clone)]
pub struct MemoryStore(Arc<Mutex<HashMap<String, String>>>);

impl SecretStore for MemoryStore {
    fn get(&self, key: &str) -> Option<String> {
        self.0.lock().ok()?.get(key).cloned()
    }
    fn set(&self, key: &str, value: &str) -> Result<(), String> {
        self.0
            .lock()
            .map_err(|e| e.to_string())?
            .insert(key.into(), value.into());
        Ok(())
    }
    fn delete(&self, key: &str) {
        if let Ok(mut m) = self.0.lock() {
            m.remove(key);
        }
    }
}

const SERVICE: &str = "Klex";

/// The operating system's credential store.
pub struct OsStore;

impl OsStore {
    /// Sets the platform store as keyring-core's default. Err when the OS has none.
    pub fn open() -> Result<OsStore, String> {
        #[cfg(windows)]
        {
            let store = windows_native_keyring_store::Store::new().map_err(|e| e.to_string())?;
            keyring_core::set_default_store(store);
        }
        #[cfg(target_os = "linux")]
        {
            let store = linux_keyutils_keyring_store::Store::new().map_err(|e| e.to_string())?;
            keyring_core::set_default_store(store);
        }
        Ok(OsStore)
    }

    fn entry(key: &str) -> Option<keyring_core::Entry> {
        keyring_core::Entry::new(SERVICE, key).ok()
    }
}

impl SecretStore for OsStore {
    fn get(&self, key: &str) -> Option<String> {
        Self::entry(key)?
            .get_password()
            .ok()
            .filter(|v| !v.is_empty())
    }
    fn set(&self, key: &str, value: &str) -> Result<(), String> {
        Self::entry(key)
            .ok_or("no credential store")?
            .set_password(value)
            .map_err(|e| e.to_string())
    }
    fn delete(&self, key: &str) {
        if let Some(e) = Self::entry(key) {
            let _ = e.delete_credential();
        }
    }
}

/// The OS store, or memory (with the reason) when the OS has none.
/// The store is probed with a write + read: a kernel keyring that refuses writes (some
/// containers) counts as none.
pub fn open_default() -> (Arc<dyn SecretStore>, Option<String>) {
    match OsStore::open() {
        Ok(s) => {
            const PROBE: &str = "probe";
            match s.set(PROBE, "1") {
                Ok(()) if s.get(PROBE).as_deref() == Some("1") => {
                    s.delete(PROBE);
                    (Arc::new(s), None)
                }
                Ok(()) => (
                    Arc::new(MemoryStore::default()),
                    Some("the credential store doesn't keep entries".into()),
                ),
                Err(e) => (Arc::new(MemoryStore::default()), Some(e)),
            }
        }
        Err(e) => (Arc::new(MemoryStore::default()), Some(e)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn memory_store() {
        let s = MemoryStore::default();
        assert_eq!(s.get("a"), None);
        s.set("a", "1").unwrap();
        assert_eq!(s.get("a").as_deref(), Some("1"));
        s.delete("a");
        assert_eq!(s.get("a"), None);
        assert_eq!(source_token_key("jf:abc"), "token.jf:abc");
    }
}
