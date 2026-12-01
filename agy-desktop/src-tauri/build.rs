use std::env;
use std::fs;
use std::path::PathBuf;

fn main() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap_or_else(|_| ".".into()));
    let target = env::var("TARGET").unwrap_or_else(|_| "x86_64-pc-windows-msvc".into());
    let profile = env::var("PROFILE").unwrap_or_else(|_| "debug".into());

    let ext = if target.contains("windows") { ".exe" } else { "" };
    let binaries_dir = manifest_dir.join("binaries");
    let sidecar_path = binaries_dir.join(format!("agy-bridge-{target}{ext}"));

    println!("cargo:rerun-if-changed=tauri.conf.json");
    println!("cargo:rerun-if-changed=capabilities/default.json");
    println!("cargo:rerun-if-changed=icons/icon.ico");
    println!("cargo:rerun-if-changed=icons/tray-icon.png");

    if profile == "release" {
        match fs::metadata(&sidecar_path) {
            Ok(meta) if meta.len() >= 1024 => {}
            _ => {
                panic!(
                    "Release build requires real agy-bridge sidecar at {}. Run scripts/build-desktop.ps1 or build agy-bridge first.",
                    sidecar_path.display()
                );
            }
        }
    } else {
        // In debug/test builds, ensure externalBin validation passes even on a fresh checkout:
        // copy ../../dist/agy-bridge-windows-amd64.exe if available, else create a 0-byte dev stub
        // (sidecar.rs explicitly ignores files < 1024 bytes so it will never attempt to exec a stub).
        let needs_stub = match fs::metadata(&sidecar_path) {
            Ok(meta) => meta.len() == 0,
            Err(_) => true,
        };
        if needs_stub {
            let _ = fs::create_dir_all(&binaries_dir);
            let dist_candidate = manifest_dir
                .join("..")
                .join("..")
                .join("dist")
                .join(if target.contains("windows") {
                    "agy-bridge-windows-amd64.exe"
                } else {
                    "agy-bridge-linux-amd64"
                });
            if dist_candidate
                .metadata()
                .map(|m| m.is_file() && m.len() >= 1024)
                .unwrap_or(false)
            {
                let _ = fs::copy(&dist_candidate, &sidecar_path);
            } else if !sidecar_path.exists() {
                let _ = fs::write(&sidecar_path, b"");
            }
        }
    }

    tauri_build::build()
}
