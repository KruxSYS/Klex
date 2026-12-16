//! Plex sign-in with a PIN (port of AuthActivity's flow): a strong PIN for the
//! `app.plex.tv/auth` link the browser opens, and a short one whose 4-character code works on
//! `plex.tv/link`. Both are polled; either signs in.

use serde::Deserialize;

use crate::error::{KlexError, Result};
use crate::http::{Http, platform_name};

pub const PRODUCT: &str = "Klex";
const PLEX_TV: &str = "https://plex.tv";

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct Pin {
    pub id: i64,
    pub code: String,
}

/// What plex.tv said about a saved token.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TokenCheck {
    Valid,
    /// Only an explicit 401/403: the token is bad and may be dropped.
    Rejected,
    /// Couldn't ask (offline, 5xx): keep the token.
    Unknown,
}

#[derive(Debug, Clone)]
pub struct PlexAuth {
    http: Http,
    client_id: String,
    base: String,
    device_name: String,
}

impl PlexAuth {
    pub fn new(http: Http, client_id: &str, device_name: &str) -> PlexAuth {
        PlexAuth {
            http,
            client_id: client_id.into(),
            base: PLEX_TV.into(),
            device_name: device_name.into(),
        }
    }

    /// Points at another plex.tv (tests, the mock rig).
    pub fn with_base(mut self, base: &str) -> PlexAuth {
        self.base = base.trim_end_matches('/').into();
        self
    }

    fn headers(&self, r: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        r.header("Accept", "application/json")
            .header("X-Plex-Product", PRODUCT)
            .header("X-Plex-Client-Identifier", &self.client_id)
            .header("X-Plex-Platform", platform_name())
            .header("X-Plex-Device", platform_name())
            .header("X-Plex-Device-Name", &self.device_name)
            .header("X-Plex-Version", env!("CARGO_PKG_VERSION"))
    }

    pub async fn create_pin(&self, strong: bool) -> Result<Pin> {
        let url = format!("{}/api/v2/pins?strong={strong}", self.base);
        let resp = self.headers(self.http.client.post(&url)).send().await?;
        if !resp.status().is_success() {
            return Err(KlexError::status(resp.status().as_u16(), &url));
        }
        resp.json::<Pin>()
            .await
            .map_err(|e| KlexError::Parse(format!("Plex PIN reply: {e}")))
    }

    /// The PIN's token once it is authorised. Any failure (network blip, 429, 5xx) is `None`, so
    /// the poll simply tries again.
    pub async fn check_pin(&self, pin: &Pin) -> Option<String> {
        let url = format!(
            "{}/api/v2/pins/{}?code={}",
            self.base,
            pin.id,
            enc(&pin.code)
        );
        let resp = self.headers(self.http.client.get(&url)).send().await.ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let v: serde_json::Value = resp.json().await.ok()?;
        v.get("authToken")
            .and_then(|t| t.as_str())
            .filter(|t| !t.is_empty() && *t != "null")
            .map(str::to_string)
    }

    /// The page the browser opens: app.plex.tv takes the strong PIN's code.
    pub fn auth_url(&self, strong_code: &str) -> String {
        auth_url(&self.client_id, strong_code)
    }

    /// Only an explicit 401/403 means the token is bad: a PC often starts before its network is up.
    pub async fn validate_token(&self, token: &str) -> TokenCheck {
        let url = format!("{}/api/v2/user", self.base);
        let r = self
            .headers(self.http.client.get(&url))
            .header("X-Plex-Token", token)
            .send()
            .await;
        match r {
            Ok(resp) if resp.status().is_success() => TokenCheck::Valid,
            Ok(resp) if matches!(resp.status().as_u16(), 401 | 403) => TokenCheck::Rejected,
            _ => TokenCheck::Unknown,
        }
    }
}

/// `https://app.plex.tv/auth#?clientID=…&code=…&context[device][product]=Klex`
pub fn auth_url(client_id: &str, code: &str) -> String {
    format!(
        "https://app.plex.tv/auth#?clientID={}&code={}&context%5Bdevice%5D%5Bproduct%5D={}",
        enc(client_id),
        enc(code),
        enc(PRODUCT)
    )
}

pub(crate) fn enc(s: &str) -> String {
    url::form_urlencoded::byte_serialize(s.as_bytes()).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auth_url_encodes() {
        assert_eq!(
            auth_url("id 1", "AB/CD"),
            "https://app.plex.tv/auth#?clientID=id+1&code=AB%2FCD&context%5Bdevice%5D%5Bproduct%5D=Klex"
        );
    }
}
