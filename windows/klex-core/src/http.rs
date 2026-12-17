//! Shared HTTP clients (port of `PlexHttp`): one client for API calls and one with short
//! timeouts for connection probes, sharing nothing else. TLS is rustls on ring with the platform
//! verifier (the Windows certificate store; on Linux the system bundle, or `SSL_CERT_FILE`).

use std::sync::Once;
use std::time::Duration;

use reqwest::Client;

use crate::error::{KlexError, Result};

static CRYPTO: Once = Once::new();

/// Installs rustls' ring provider as the process default (once).
pub fn install_crypto() {
    CRYPTO.call_once(|| {
        // ✅ ring, not aws-lc-rs: it cross-compiles with mingw-w64 without cmake/nasm. rustls
        // deprecates it only for lacking post-quantum key exchange; classic TLS 1.2/1.3 is unchanged.
        #[allow(deprecated)]
        let provider = rustls::crypto::ring::default_provider();
        let _ = provider.install_default();
    });
}

/// "Klex/1.0.0 (Windows)".
pub fn user_agent() -> String {
    format!("Klex/{} ({})", env!("CARGO_PKG_VERSION"), platform_name())
}

/// The platform name Klex reports to servers.
pub fn platform_name() -> &'static str {
    if cfg!(windows) { "Windows" } else { "Linux" }
}

#[derive(Clone, Debug)]
pub struct Http {
    /// API calls: 10 s to connect, 20 s per call.
    pub client: Client,
    /// `/identity` probes: 3 s to connect, 4 s per call.
    pub probe: Client,
}

impl Http {
    pub fn new() -> Result<Http> {
        install_crypto();
        let build = |connect: u64, total: u64| {
            Client::builder()
                .user_agent(user_agent())
                .connect_timeout(Duration::from_secs(connect))
                .timeout(Duration::from_secs(total))
                .build()
                .map_err(|e| KlexError::Other(format!("HTTP client: {e}")))
        };
        Ok(Http {
            client: build(10, 20)?,
            probe: build(3, 4)?,
        })
    }
}

impl Http {
    /// GET returning the body bytes (artwork), with extra headers. Non-2xx is an error.
    pub async fn get_bytes(&self, url: &str, headers: &[(&str, &str)]) -> Result<Vec<u8>> {
        // Artwork: a short limit, so one slow host can't hold the image queue for 20 s.
        let mut r = self.client.get(url).timeout(Duration::from_secs(8));
        for (k, v) in headers {
            r = r.header(*k, *v);
        }
        let resp = r.send().await?;
        if !resp.status().is_success() {
            return Err(KlexError::status(resp.status().as_u16(), url));
        }
        Ok(resp.bytes().await?.to_vec())
    }
}

/// Downloads: 15 s to connect and no total timeout (a large file takes as long as it takes).
pub fn download_client() -> Client {
    install_crypto();
    Client::builder()
        .user_agent(user_agent())
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(60))
        .build()
        .unwrap_or_default()
}
