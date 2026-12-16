//! Secrets out of anything that may be logged (port of `LinkHttp.redactUrl`).

use std::sync::LazyLock;

use regex_lite::Regex;

static TOKEN_PARAM: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)([?&](?:apikey|api_key|api-key|x-plex-token|x-emby-token|x-mediabrowser-token|token|access_token)=)[^&#]*")
        .expect("valid regex")
});

/// Token values in a URL replaced by `***`.
pub fn redact_url(url: &str) -> String {
    TOKEN_PARAM.replace_all(url, "${1}***").into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redacts_every_token_name() {
        assert_eq!(
            redact_url("https://h/x?a=1&X-Plex-Token=abc&api_key=k#f"),
            "https://h/x?a=1&X-Plex-Token=***&api_key=***#f"
        );
        assert_eq!(
            redact_url("https://h/x?ApiKey=1&token=2&access_token=3"),
            "https://h/x?ApiKey=***&token=***&access_token=***"
        );
        assert_eq!(redact_url("https://h/x?tokens=1"), "https://h/x?tokens=1");
    }
}
