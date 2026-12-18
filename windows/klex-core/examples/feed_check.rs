//! TEST ONLY: the desktop updater's feed check as a console program (same HTTP client, parser
//! and availability rule), to diagnose the check on a machine without a GUI session.
//!
//!   feed_check [installed-version] [feed-url]
fn main() {
    let installed = std::env::args().nth(1).unwrap_or_else(|| "1.0.0".into());
    let (feed, cleartext) = match std::env::args().nth(2) {
        Some(u) => (u, false),
        None => klex_core::update::feed_url().expect("updater built in"),
    };
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(async {
        let http = klex_core::http::download_client();
        println!("GET {feed} (User-Agent {})", klex_core::http::user_agent());
        let resp = match http
            .get(&feed)
            .timeout(std::time::Duration::from_secs(20))
            .send()
            .await
        {
            Ok(r) => r,
            Err(e) => {
                println!("request failed: {e:?}");
                return;
            }
        };
        println!("HTTP {}", resp.status());
        let text = resp.text().await.unwrap_or_default();
        match klex_core::update::parse_feed(&text, &feed, cleartext) {
            Ok(info) => println!(
                "feed ok: version {} ({} bytes); availability vs {installed}: {:?}",
                info.version,
                info.size_bytes,
                klex_core::update::availability(&info, &installed, None)
            ),
            Err(e) => println!(
                "feed error: {e}; body starts: {}",
                text.chars().take(200).collect::<String>()
            ),
        }
    });
}
