use std::env;
use std::fs::{self, File};
use std::io::Write;
use std::path::PathBuf;

use flate2::write::ZlibEncoder;
use flate2::Compression;

fn main() {
    println!("cargo:rerun-if-env-changed=OPENSTREAM_PLUGIN_DLL");
    println!("cargo:rerun-if-env-changed=OPENSTREAM_VERSION");
    println!("cargo:rerun-if-changed=assets/openstream.ico");
    println!("cargo:rerun-if-changed=assets/fonts/geist-pixel.woff2");
    println!("cargo:rerun-if-changed=assets/fonts/geist-latin-wght-normal.woff2");
    println!("cargo:rerun-if-changed=assets/fonts/geist-mono-latin-wght-normal.woff2");
    println!("cargo:rerun-if-changed=ui/index.html");

    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());

    // Resolve plugin DLL path
    let dll_path = env::var("OPENSTREAM_PLUGIN_DLL")
        .map(PathBuf::from)
        .unwrap_or_else(|_| manifest_dir.join("../../../obs-plugin/build/openstream-obs.dll"));

    let dll_path = fs::canonicalize(&dll_path).unwrap_or_else(|e| {
        panic!(
            "Failed to locate openstream-obs.dll at {} (set OPENSTREAM_PLUGIN_DLL): {}",
            dll_path.display(),
            e
        )
    });
    println!("cargo:rerun-if-changed={}", dll_path.display());

    let raw_dll = fs::read(&dll_path)
        .unwrap_or_else(|e| panic!("Failed to read {}: {}", dll_path.display(), e));
    assert!(!raw_dll.is_empty(), "openstream-obs.dll must not be empty");

    let compressed_path = out_dir.join("openstream-obs.dll.zlib");
    let mut encoder = ZlibEncoder::new(
        File::create(&compressed_path).expect("create compressed plugin file"),
        Compression::best(),
    );
    encoder.write_all(&raw_dll).expect("compress plugin DLL");
    encoder.finish().expect("finish zlib stream");

    let version = env::var("OPENSTREAM_VERSION")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| env::var("CARGO_PKG_VERSION").unwrap_or_else(|_| "1.0.2".into()));
    let clean_version = version.trim().trim_start_matches('v').to_string();
    println!("cargo:rustc-env=OPENSTREAM_INSTALLER_VERSION={}", clean_version);
    println!("cargo:rustc-env=OPENSTREAM_DLL_BYTES={}", raw_dll.len());

    // Embed Windows icon, version metadata, and DPI-aware asInvoker manifest
    if env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        let mut res = winresource::WindowsResource::new();
        res.set_icon("assets/openstream.ico");
        res.set("ProductName", "OpenStream OBS Plugin");
        res.set("FileDescription", "OpenStream OBS Plugin Installer");
        res.set("CompanyName", "OpenStream");
        res.set("LegalCopyright", "MIT License - OpenStream");
        res.set("ProductVersion", &clean_version);
        res.set("FileVersion", &clean_version);
        res.set_manifest(
            r#"<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" manifestVersion="1.0">
  <assemblyIdentity version="1.0.0.0" processorArchitecture="amd64" name="OpenStream.OBSPlugin.Installer" type="win32"/>
  <description>OpenStream OBS Plugin Installer</description>
  <trustInfo xmlns="urn:schemas-microsoft-com:asm.v3">
    <security>
      <requestedPrivileges>
        <requestedExecutionLevel level="asInvoker" uiAccess="false"/>
      </requestedPrivileges>
    </security>
  </trustInfo>
  <application xmlns="urn:schemas-microsoft-com:asm.v3">
    <windowsSettings>
      <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2</dpiAwareness>
      <dpiAware xmlns="http://schemas.microsoft.com/SMI/2005/WindowsSettings">true/pm</dpiAware>
    </windowsSettings>
  </application>
  <compatibility xmlns="urn:schemas-microsoft-com:compatibility.v1">
    <application>
      <supportedOS Id="{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}"/>
    </application>
  </compatibility>
</assembly>"#,
        );
        if let Err(e) = res.compile() {
            panic!("winresource failed: {}", e);
        }
    }
}
