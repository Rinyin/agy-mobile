use chrono::Utc;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use url::Url;
use uuid::Uuid;

use crate::security::app_data_dir;

const VAULT_ENTROPY: &[u8] = b"agy-desktop-dpapi-vault-v1";
const VAULT_FILE_NAME: &str = "vault.dpapi";
const PREFS_FILE_NAME: &str = "preferences.json";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct RemoteServerProfile {
    pub id: String,
    pub name: String,
    pub url: String,
    pub token: String,
    pub bypass_proxy: bool,
    pub added_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SaveRemoteServerInput {
    pub id: Option<String>,
    pub name: String,
    pub url: String,
    pub token: String,
    pub bypass_proxy: Option<bool>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct VaultData {
    #[serde(default)]
    pub local_bridge_token: Option<String>,
    #[serde(default)]
    pub remote_servers: Vec<RemoteServerProfile>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AppPreferences {
    pub close_to_tray: bool,
    pub launch_at_login: bool,
    pub theme: String,
}

impl Default for AppPreferences {
    fn default() -> Self {
        Self {
            close_to_tray: true,
            launch_at_login: false,
            theme: "system".to_string(),
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct UpdateAppPreferencesInput {
    pub close_to_tray: Option<bool>,
    pub launch_at_login: Option<bool>,
    pub theme: Option<String>,
}

/// Encrypts arbitrary bytes using Windows DPAPI (`CryptProtectData`) scoped to the current user.
#[cfg(windows)]
pub fn dpapi_encrypt(plaintext: &[u8]) -> Result<Vec<u8>, String> {
    use std::ptr;
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{
        CryptProtectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };

    let mut in_blob = CRYPT_INTEGER_BLOB {
        cbData: u32::try_from(plaintext.len()).map_err(|_| "DPAPI input too large".to_string())?,
        pbData: if plaintext.is_empty() {
            ptr::null_mut()
        } else {
            plaintext.as_ptr() as *mut u8
        },
    };
    let mut entropy_blob = CRYPT_INTEGER_BLOB {
        cbData: VAULT_ENTROPY.len() as u32,
        pbData: VAULT_ENTROPY.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: ptr::null_mut(),
    };

    let ok = unsafe {
        CryptProtectData(
            &mut in_blob,
            ptr::null(),
            &mut entropy_blob,
            ptr::null_mut(),
            ptr::null_mut(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
    };
    if ok == 0 {
        return Err(format!(
            "Windows DPAPI CryptProtectData failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    let result = if out_blob.pbData.is_null() || out_blob.cbData == 0 {
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize).to_vec() }
    };

    if !out_blob.pbData.is_null() {
        unsafe {
            LocalFree(out_blob.pbData as _);
        }
    }

    Ok(result)
}

/// Decrypts bytes previously encrypted with `dpapi_encrypt` using Windows DPAPI (`CryptUnprotectData`).
#[cfg(windows)]
pub fn dpapi_decrypt(ciphertext: &[u8]) -> Result<Vec<u8>, String> {
    use std::ptr;
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{
        CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };

    if ciphertext.is_empty() {
        return Err("Empty DPAPI ciphertext".to_string());
    }

    let mut in_blob = CRYPT_INTEGER_BLOB {
        cbData: u32::try_from(ciphertext.len()).map_err(|_| "DPAPI input too large".to_string())?,
        pbData: ciphertext.as_ptr() as *mut u8,
    };
    let mut entropy_blob = CRYPT_INTEGER_BLOB {
        cbData: VAULT_ENTROPY.len() as u32,
        pbData: VAULT_ENTROPY.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: ptr::null_mut(),
    };

    let ok = unsafe {
        CryptUnprotectData(
            &mut in_blob,
            ptr::null_mut(),
            &mut entropy_blob,
            ptr::null_mut(),
            ptr::null_mut(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
    };
    if ok == 0 {
        return Err(format!(
            "Windows DPAPI CryptUnprotectData failed: {}",
            std::io::Error::last_os_error()
        ));
    }

    let result = if out_blob.pbData.is_null() || out_blob.cbData == 0 {
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize).to_vec() }
    };

    if !out_blob.pbData.is_null() {
        unsafe {
            LocalFree(out_blob.pbData as _);
        }
    }

    Ok(result)
}

#[cfg(not(windows))]
pub fn dpapi_encrypt(plaintext: &[u8]) -> Result<Vec<u8>, String> {
    use base64::Engine;
    Ok(base64::engine::general_purpose::STANDARD
        .encode(plaintext)
        .into_bytes())
}

#[cfg(not(windows))]
pub fn dpapi_decrypt(ciphertext: &[u8]) -> Result<Vec<u8>, String> {
    use base64::Engine;
    base64::engine::general_purpose::STANDARD
        .decode(ciphertext)
        .map_err(|e| format!("Decode vault failed: {e}"))
}

pub fn default_vault_path() -> Result<PathBuf, String> {
    Ok(app_data_dir()?.join(VAULT_FILE_NAME))
}

pub fn default_prefs_path() -> Result<PathBuf, String> {
    Ok(app_data_dir()?.join(PREFS_FILE_NAME))
}

pub fn load_vault_at(path: &Path) -> Result<VaultData, String> {
    if !path.exists() {
        return Ok(VaultData::default());
    }
    let encrypted = fs::read(path).map_err(|e| format!("Failed to read vault file: {e}"))?;
    if encrypted.is_empty() {
        return Ok(VaultData::default());
    }
    let plaintext = dpapi_decrypt(&encrypted)?;
    serde_json::from_slice(&plaintext).map_err(|e| format!("Failed to parse vault data: {e}"))
}

pub fn save_vault_at(path: &Path, data: &VaultData) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("Failed to create vault dir: {e}"))?;
    }
    let plaintext =
        serde_json::to_vec(data).map_err(|e| format!("Failed to serialize vault data: {e}"))?;
    let encrypted = dpapi_encrypt(&plaintext)?;
    atomic_write(path, &encrypted)
}

pub fn load_vault() -> Result<VaultData, String> {
    load_vault_at(&default_vault_path()?)
}

pub fn save_vault(data: &VaultData) -> Result<(), String> {
    save_vault_at(&default_vault_path()?, data)
}

pub fn upsert_remote_server(
    vault: &mut VaultData,
    input: SaveRemoteServerInput,
) -> Result<RemoteServerProfile, String> {
    let name = input.name.trim().to_string();
    if name.is_empty() {
        return Err("Server name must not be empty.".to_string());
    }

    let raw_url = input.url.trim().trim_end_matches('/').to_string();
    let parsed = Url::parse(&raw_url).map_err(|e| format!("Invalid server URL {raw_url:?}: {e}"))?;
    match parsed.scheme() {
        "http" | "https" => {}
        other => {
            return Err(format!(
                "Server URL must use http or https (got {other:?})."
            ));
        }
    }
    if parsed.host_str().unwrap_or_default().is_empty() {
        return Err("Server URL is missing host.".to_string());
    }

    let token = input.token.trim().to_string();
    if token.is_empty() {
        return Err("Bearer token must not be empty.".to_string());
    }

    // Remote control always uses direct connect (no Windows system proxy interception).
    let _ = input.bypass_proxy;
    let bypass_proxy = true;
    let requested_id = input
        .id
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    if let Some(id) = requested_id {
        if let Some(existing) = vault.remote_servers.iter_mut().find(|s| s.id == id) {
            existing.name = name;
            existing.url = raw_url;
            existing.token = token;
            existing.bypass_proxy = bypass_proxy;
            return Ok(existing.clone());
        }
        let profile = RemoteServerProfile {
            id,
            name,
            url: raw_url,
            token,
            bypass_proxy,
            added_at: Utc::now().to_rfc3339(),
        };
        vault.remote_servers.push(profile.clone());
        return Ok(profile);
    }

    let profile = RemoteServerProfile {
        id: format!("srv_{}", Uuid::new_v4().simple()),
        name,
        url: raw_url,
        token,
        bypass_proxy,
        added_at: Utc::now().to_rfc3339(),
    };
    vault.remote_servers.push(profile.clone());
    Ok(profile)
}

pub fn remove_remote_server(vault: &mut VaultData, id: &str) {
    vault.remote_servers.retain(|s| s.id != id);
}

pub fn load_preferences_at(path: &Path) -> AppPreferences {
    match fs::read_to_string(path) {
        Ok(raw) => serde_json::from_str(&raw).unwrap_or_default(),
        Err(_) => AppPreferences::default(),
    }
}

pub fn save_preferences_at(path: &Path, prefs: &AppPreferences) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("Failed to create prefs dir: {e}"))?;
    }
    let bytes = serde_json::to_vec_pretty(prefs)
        .map_err(|e| format!("Failed to serialize preferences: {e}"))?;
    atomic_write(path, &bytes)
}

pub fn load_preferences() -> AppPreferences {
    default_prefs_path()
        .map(|p| load_preferences_at(&p))
        .unwrap_or_default()
}

pub fn save_preferences(prefs: &AppPreferences) -> Result<(), String> {
    let path = default_prefs_path()?;
    save_preferences_at(&path, prefs)
}

pub fn apply_preferences_patch(
    current: &AppPreferences,
    patch: UpdateAppPreferencesInput,
) -> Result<AppPreferences, String> {
    let mut next = current.clone();
    if let Some(v) = patch.close_to_tray {
        next.close_to_tray = v;
    }
    if let Some(v) = patch.launch_at_login {
        next.launch_at_login = v;
    }
    if let Some(theme) = patch.theme {
        let normalized = theme.trim().to_ascii_lowercase();
        match normalized.as_str() {
            "system" | "light" | "dark" => next.theme = normalized,
            _ => {
                return Err(format!(
                    "Invalid theme {theme:?}: expected 'system', 'light', or 'dark'."
                ));
            }
        }
    }
    Ok(next)
}

pub fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let parent = path
        .parent()
        .ok_or_else(|| "Target path has no parent directory".to_string())?;
    fs::create_dir_all(parent).map_err(|e| format!("Failed to create parent dir: {e}"))?;

    let tmp_name = format!(
        ".{}.{}.tmp",
        path.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("file"),
        Uuid::new_v4().simple()
    );
    let tmp_path = parent.join(tmp_name);
    fs::write(&tmp_path, bytes).map_err(|e| format!("Failed to write temp file: {e}"))?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600));
    }

    // On Windows, fs::rename replaces existing file on NTFS (MoveFileExW MOVEFILE_REPLACE_EXISTING).
    if let Err(err) = fs::rename(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(format!("Failed to replace {}: {err}", path.display()));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dpapi_roundtrip_and_vault_persistence() {
        let secret = b"agyb_super_secret_token_1234567890_abcdef";
        let encrypted = dpapi_encrypt(secret).expect("dpapi_encrypt must succeed");
        assert_ne!(encrypted.as_slice(), secret);
        let decrypted = dpapi_decrypt(&encrypted).expect("dpapi_decrypt must succeed");
        assert_eq!(decrypted.as_slice(), secret);

        let dir = tempfile::tempdir().expect("tempdir");
        let vault_path = dir.path().join("vault.dpapi");

        let mut vault = VaultData {
            local_bridge_token: Some("agyb_local_tok".to_string()),
            remote_servers: vec![],
        };
        let saved = upsert_remote_server(
            &mut vault,
            SaveRemoteServerInput {
                id: None,
                name: "Ubuntu Dev".to_string(),
                url: "http://100.64.0.10:8787/".to_string(),
                token: "agyb_remote_tok".to_string(),
                bypass_proxy: Some(true),
            },
        )
        .expect("upsert remote server");
        assert_eq!(saved.url, "http://100.64.0.10:8787");
        assert!(saved.bypass_proxy);

        save_vault_at(&vault_path, &vault).expect("save vault");
        let raw_on_disk = fs::read(&vault_path).expect("read raw file");
        // Verify raw token does NOT appear in plaintext on disk
        assert!(
            !String::from_utf8_lossy(&raw_on_disk).contains("agyb_remote_tok"),
            "Vault file must not contain plaintext token!"
        );

        let loaded = load_vault_at(&vault_path).expect("load vault");
        assert_eq!(loaded.local_bridge_token.as_deref(), Some("agyb_local_tok"));
        assert_eq!(loaded.remote_servers.len(), 1);
        assert_eq!(loaded.remote_servers[0].token, "agyb_remote_tok");
    }

    #[test]
    fn preferences_validation_and_persistence() {
        let dir = tempfile::tempdir().expect("tempdir");
        let prefs_path = dir.path().join("preferences.json");
        let base = AppPreferences::default();
        assert!(base.close_to_tray);
        assert!(!base.launch_at_login);
        assert_eq!(base.theme, "system");

        let updated = apply_preferences_patch(
            &base,
            UpdateAppPreferencesInput {
                close_to_tray: Some(false),
                launch_at_login: Some(true),
                theme: Some("dark".to_string()),
            },
        )
        .expect("valid patch");
        save_preferences_at(&prefs_path, &updated).expect("save prefs");
        assert_eq!(load_preferences_at(&prefs_path), updated);

        assert!(apply_preferences_patch(
            &base,
            UpdateAppPreferencesInput {
                theme: Some("neon".to_string()),
                ..Default::default()
            }
        )
        .is_err());
    }
}
