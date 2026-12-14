// FFmpeg's VideoToolbox code asks which macOS it runs on (@available), which needs clang's own runtime
// library; Rust links without it, so it is named here.
fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    // the app loads the library by its path; its own name inside stays relative, not this build's folder
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-cdylib-link-arg=-Wl,-install_name,@rpath/libthplay.dylib");
    }
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("macos") || std::env::var_os("CARGO_FEATURE_FFMPEG").is_none() {
        return;
    }
    let out = std::process::Command::new("clang").arg("--print-resource-dir").output().expect("clang");
    let dir = String::from_utf8_lossy(&out.stdout).trim().to_string();
    println!("cargo:rustc-link-search=native={dir}/lib/darwin");
    println!("cargo:rustc-link-lib=static=clang_rt.osx");
}
