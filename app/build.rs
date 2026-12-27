fn main() {
    println!("cargo:rerun-if-changed=windows/app.rc");
    #[cfg(windows)]
    let _ = embed_resource::compile("windows/app.rc", embed_resource::NONE).manifest_optional();
}
