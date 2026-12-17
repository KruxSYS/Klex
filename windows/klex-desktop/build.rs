//! Windows builds: the K icon (assets/klex.ico, made by assets/make-icon.sh) and version info in
//! klex.exe. Nothing on other targets.
fn main() {
    println!("cargo:rerun-if-changed=../assets/klex.ico");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }
    let mut res = winresource::WindowsResource::new();
    // mingw-w64's windres when cross-compiling from Linux.
    if std::env::var("HOST")
        .map(|h| !h.contains("windows"))
        .unwrap_or(false)
    {
        res.set_toolkit_path("/usr/bin");
        res.set_windres_path("x86_64-w64-mingw32-windres");
        res.set_ar_path("x86_64-w64-mingw32-ar");
    }
    res.set_icon("../assets/klex.ico")
        .set("ProductName", "Klex")
        .set("FileDescription", "Klex for Windows")
        .set("CompanyName", "KruxSYS")
        .set("LegalCopyright", "KruxSYS");
    if let Err(e) = res.compile() {
        println!("cargo:warning=no icon/version resource: {e}");
    }
}
