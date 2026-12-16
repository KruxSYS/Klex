//! Dialect, auth headers, address/version checks, ticks and image paths.

use crate::plex::pin::enc as form_enc;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MbDialect {
    Jellyfin,
    Emby,
}

pub const CLIENT: &str = "Klex";

/// `%20`-style encoding (Kotlin `URLEncoder` + `+` → `%20`).
pub fn enc(v: &str) -> String {
    form_enc(v).replace('+', "%20")
}

impl MbDialect {
    pub fn product(self) -> &'static str {
        match self {
            MbDialect::Jellyfin => "Jellyfin",
            MbDialect::Emby => "Emby",
        }
    }
    pub fn id_prefix(self) -> &'static str {
        match self {
            MbDialect::Jellyfin => "jf:",
            MbDialect::Emby => "emby:",
        }
    }
    pub fn base_path(self) -> &'static str {
        match self {
            MbDialect::Jellyfin => "",
            MbDialect::Emby => "/emby",
        }
    }
    pub fn url(self, base: &str, path: &str) -> String {
        format!("{}{}{}", base.trim_end_matches('/'), self.base_path(), path)
    }
    /// Request headers. Jellyfin: one `Authorization: MediaBrowser …` (never X-Emby-*: 12.x turns
    /// legacy auth off). Emby: `X-Emby-Authorization` + `X-Emby-Token`.
    pub fn headers(
        self,
        device: &str,
        device_id: &str,
        version: &str,
        token: Option<&str>,
    ) -> Vec<(&'static str, String)> {
        match self {
            MbDialect::Jellyfin => vec![(
                "Authorization",
                auth_header("MediaBrowser", device, device_id, version, token),
            )],
            MbDialect::Emby => {
                let mut h = vec![(
                    "X-Emby-Authorization",
                    auth_header("Emby", device, device_id, version, None),
                )];
                if let Some(t) = token.filter(|t| !t.is_empty()) {
                    h.push(("X-Emby-Token", t.to_string()));
                }
                h
            }
        }
    }
    pub fn views(self, uid: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/UserViews?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/Views?UserId={uid}"),
        }
    }
    pub fn items(self, uid: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/Items?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/Items?UserId={uid}"),
        }
    }
    pub fn item(self, uid: &str, id: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/Items/{id}?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/Items/{id}?UserId={uid}"),
        }
    }
    pub fn resume(self, uid: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/UserItems/Resume?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/Items/Resume?UserId={uid}&Recursive=true"),
        }
    }
    pub fn latest(self, uid: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/Items/Latest?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/Items/Latest?UserId={uid}"),
        }
    }
    /// ✅ Emby's Next Up list stays empty without `LegacyNextUp=true` (4.10).
    pub fn next_up(self, uid: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/Shows/NextUp?userId={uid}"),
            MbDialect::Emby => format!("/Shows/NextUp?UserId={uid}&LegacyNextUp=true"),
        }
    }
    pub fn played(self, uid: &str, id: &str) -> String {
        match self {
            MbDialect::Jellyfin => format!("/UserPlayedItems/{id}?userId={uid}"),
            MbDialect::Emby => format!("/Users/{uid}/PlayedItems/{id}"),
        }
    }
    pub fn subtitle_path(self, id: &str, source: &str, index: i64, ext: &str) -> String {
        match self {
            MbDialect::Jellyfin => {
                format!("/Videos/{id}/{source}/Subtitles/{index}/0/Stream.{ext}")
            }
            MbDialect::Emby => format!("/Videos/{id}/{source}/Subtitles/{index}/Stream.{ext}"),
        }
    }
    pub fn image_size(self, w: u32, h: u32) -> String {
        match self {
            MbDialect::Jellyfin => format!("fillWidth={w}&fillHeight={h}"),
            MbDialect::Emby => format!("maxWidth={w}&maxHeight={h}"),
        }
    }
    pub fn server_key(self, server_id: &str) -> String {
        format!("{}{server_id}", self.id_prefix())
    }
    pub fn for_server_key(key: &str) -> Option<MbDialect> {
        [MbDialect::Jellyfin, MbDialect::Emby]
            .into_iter()
            .find(|d| key.starts_with(d.id_prefix()))
    }
}

fn auth_header(
    scheme: &str,
    device: &str,
    device_id: &str,
    version: &str,
    token: Option<&str>,
) -> String {
    let device = if device.trim().is_empty() {
        "Windows"
    } else {
        device
    };
    let mut s = format!(
        "{scheme} Client=\"{}\", Device=\"{}\", DeviceId=\"{}\", Version=\"{}\"",
        enc(CLIENT),
        enc(device),
        enc(device_id),
        enc(version)
    );
    if let Some(t) = token.filter(|t| !t.trim().is_empty()) {
        s.push_str(&format!(", Token=\"{}\"", enc(t)));
    }
    s
}

pub const DEFAULT_PORT: u16 = 8096;

/// A typed server address: `host:8096`, `host` (port 8096 added), or a full http(s) URL; `/web`
/// and trailing slashes dropped. `None` when it isn't an address.
pub fn normalise_url(input: &str) -> Option<String> {
    let s = input.trim();
    if s.is_empty() || s.chars().any(char::is_whitespace) {
        return None;
    }
    let had_scheme = s.find("://").is_some_and(|i| {
        i > 0
            && s[..i]
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || "+.-".contains(c))
    });
    let full = if had_scheme {
        s.to_string()
    } else {
        format!("http://{s}")
    };
    let u = url::Url::parse(&full).ok()?;
    let scheme = u.scheme().to_lowercase();
    if scheme != "http" && scheme != "https" || !u.username().is_empty() || u.password().is_some() {
        return None;
    }
    let host = u.host_str()?;
    let port = match u.port() {
        Some(p) => Some(p),
        None if !had_scheme => Some(DEFAULT_PORT),
        None => None,
    };
    let mut path = u.path().trim_end_matches('/').to_string();
    let lower = path.to_lowercase();
    for suffix in ["/web/index.html", "/web"] {
        if lower.ends_with(suffix) {
            path.truncate(path.len() - suffix.len());
            break;
        }
    }
    let mut out = format!("{scheme}://{host}");
    if let Some(p) = port {
        out.push_str(&format!(":{p}"));
    }
    out.push_str(&path);
    Some(out)
}

/// Emby: the same, minus a trailing `/emby` (the client adds it).
pub fn normalise_emby_url(input: &str) -> Option<String> {
    let u = normalise_url(input)?;
    let lower = u.to_lowercase();
    for suffix in ["/emby/web/index.html", "/emby/web", "/emby"] {
        if lower.ends_with(suffix) {
            return Some(u[..u.len() - suffix.len()].to_string());
        }
    }
    Some(u)
}

pub fn quick_connect_page(base: &str) -> String {
    format!("{}/web/#/quickconnect", base.trim_end_matches('/'))
}

/// "10.11.3" → [10, 11, 3]; `None` when it isn't a version.
pub fn parse_version(v: &str) -> Option<[i64; 3]> {
    let parts: Vec<&str> = v.trim().split('.').collect();
    if parts.len() < 2 {
        return None;
    }
    let mut out = [0i64; 3];
    for (i, p) in parts.iter().take(3).enumerate() {
        let digits: String = p.chars().take_while(char::is_ascii_digit).collect();
        out[i] = digits.parse().ok()?;
    }
    Some(out)
}

/// The words Klex shows for a server's version (None = fine).
pub fn version_problem(
    dialect: MbDialect,
    version: &str,
    product_name: Option<&str>,
) -> Option<String> {
    let v = parse_version(version);
    match dialect {
        MbDialect::Jellyfin => match v {
            None => Some("This doesn't look like a Jellyfin server.".into()),
            Some(v) if v < [10, 10, 0] => Some(format!(
                "Jellyfin {version} is too old. Klex needs Jellyfin 10.10 or later."
            )),
            _ => None,
        },
        MbDialect::Emby => match v {
            None => Some("This doesn't look like an Emby server.".into()),
            Some(v)
                if product_name.is_some_and(|p| p.to_lowercase().contains("jellyfin"))
                    || v[0] >= 10 =>
            {
                Some("This is a Jellyfin server. Go back and choose Jellyfin.".into())
            }
            Some(v) if v < [4, 8, 0] => Some(format!(
                "Emby {version} is too old. Klex needs Emby 4.8 or later."
            )),
            _ => None,
        },
    }
}

pub const TICKS_PER_MS: i64 = 10_000;

pub fn ticks_to_ms(t: Option<i64>) -> Option<i64> {
    t.map(|t| t / TICKS_PER_MS)
}

pub fn ms_to_ticks(ms: i64) -> i64 {
    ms.max(0) * TICKS_PER_MS
}

/// Images as `jf:<itemId>:<type>:<tag>` paths in `thumb`/`art` (both dialects).
pub fn image_path(item: Option<&str>, kind: &str, tag: Option<&str>) -> Option<String> {
    match (
        item.filter(|s| !s.trim().is_empty()),
        tag.filter(|s| !s.trim().is_empty()),
    ) {
        (Some(i), Some(t)) => Some(format!("jf:{i}:{kind}:{t}")),
        _ => None,
    }
}

pub fn is_image_path(p: Option<&str>) -> bool {
    p.is_some_and(|p| p.starts_with("jf:"))
}

/// The image URL for a `jf:` path (no auth needed: no token in image URLs).
pub fn image_url(dialect: MbDialect, base: &str, path: &str, w: u32, h: u32) -> Option<String> {
    let rest = path.strip_prefix("jf:")?;
    let parts: Vec<&str> = rest.split(':').collect();
    if parts.len() != 3 || parts.iter().any(|p| p.trim().is_empty()) {
        return None;
    }
    Some(dialect.url(
        base,
        &format!(
            "/Items/{}/Images/{}?tag={}&{}&quality=90",
            parts[0],
            parts[1],
            parts[2],
            dialect.image_size(w, h)
        ),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auth_headers() {
        let h = MbDialect::Jellyfin.headers("My PC", "dev 1", "1.0.0", Some("tok"));
        assert_eq!(h, vec![("Authorization", "MediaBrowser Client=\"Klex\", Device=\"My%20PC\", DeviceId=\"dev%201\", Version=\"1.0.0\", Token=\"tok\"".to_string())]);
        assert!(
            !MbDialect::Jellyfin.headers("d", "i", "v", None)[0]
                .1
                .contains("Token")
        );
        let e = MbDialect::Emby.headers("d", "i", "v", Some("t"));
        assert_eq!(e[0].0, "X-Emby-Authorization");
        assert!(e[0].1.starts_with("Emby Client=\"Klex\""));
        assert_eq!(e[1], ("X-Emby-Token", "t".to_string()));
    }

    #[test]
    fn addresses() {
        assert_eq!(
            normalise_url("nas.local").as_deref(),
            Some("http://nas.local:8096")
        );
        assert_eq!(
            normalise_url("192.168.1.5:9000").as_deref(),
            Some("http://192.168.1.5:9000")
        );
        assert_eq!(
            normalise_url("https://jf.example.com/web/index.html").as_deref(),
            Some("https://jf.example.com")
        );
        assert_eq!(
            normalise_url("https://example.com/jellyfin/").as_deref(),
            Some("https://example.com/jellyfin")
        );
        assert_eq!(normalise_url("ftp://x"), None);
        assert_eq!(normalise_url("a b"), None);
        assert_eq!(normalise_url("http://u:p@x"), None);
        assert_eq!(
            normalise_emby_url("https://emby.example.com/emby").as_deref(),
            Some("https://emby.example.com")
        );
        assert_eq!(
            quick_connect_page("http://h:8096/"),
            "http://h:8096/web/#/quickconnect"
        );
    }

    #[test]
    fn versions_and_routes() {
        assert_eq!(version_problem(MbDialect::Jellyfin, "10.11.3", None), None);
        assert_eq!(version_problem(MbDialect::Jellyfin, "12.4.0", None), None);
        assert!(
            version_problem(MbDialect::Jellyfin, "10.9.11", None)
                .unwrap()
                .contains("too old")
        );
        assert!(version_problem(MbDialect::Jellyfin, "nope", None).is_some());
        assert_eq!(version_problem(MbDialect::Emby, "4.10.3.0", None), None);
        assert!(
            version_problem(MbDialect::Emby, "4.7.0", None)
                .unwrap()
                .contains("too old")
        );
        assert!(
            version_problem(MbDialect::Emby, "10.11.0", None)
                .unwrap()
                .contains("Jellyfin")
        );
        assert_eq!(
            MbDialect::Emby.url("http://h/", "/Users/1"),
            "http://h/emby/Users/1"
        );
        assert_eq!(
            MbDialect::Emby.next_up("u"),
            "/Shows/NextUp?UserId=u&LegacyNextUp=true"
        );
        assert_eq!(MbDialect::for_server_key("emby:abc"), Some(MbDialect::Emby));
        assert_eq!(ticks_to_ms(Some(900_000_000)), Some(90_000));
        assert_eq!(
            image_path(Some("a"), "Primary", Some("t")).as_deref(),
            Some("jf:a:Primary:t")
        );
        assert_eq!(
            image_url(MbDialect::Jellyfin, "http://h", "jf:a:Primary:t", 10, 20).as_deref(),
            Some("http://h/Items/a/Images/Primary?tag=t&fillWidth=10&fillHeight=20&quality=90")
        );
        assert!(
            image_url(MbDialect::Emby, "http://h", "jf:a:Primary:t", 10, 20)
                .unwrap()
                .contains("/emby/Items/a/Images/Primary?tag=t&maxWidth=10")
        );
    }
}
