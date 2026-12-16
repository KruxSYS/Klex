//! One error type for every request, and its plain-words description (port of `ErrorText`).

use crate::redact::redact_url;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NetKind {
    /// No network, or the name didn't resolve.
    Dns,
    Timeout,
    /// Connection refused or no route.
    Refused,
    /// The TLS handshake or certificate check failed.
    Tls,
    Other(String),
}

#[derive(Debug, Clone, thiserror::Error, PartialEq, Eq)]
pub enum KlexError {
    /// An HTTP error status. `url` is already redacted.
    #[error("HTTP {status} for {url}")]
    Status { status: u16, url: String },
    #[error("{}", describe_net(.0))]
    Network(NetKind),
    #[error("{0}")]
    Parse(String),
    #[error("{0}")]
    Other(String),
}

pub type Result<T> = std::result::Result<T, KlexError>;

impl KlexError {
    pub fn status(status: u16, url: &str) -> KlexError {
        KlexError::Status {
            status,
            url: redact_url(url),
        }
    }

    /// The HTTP status, if this is one.
    pub fn http_status(&self) -> Option<u16> {
        match self {
            KlexError::Status { status, .. } => Some(*status),
            _ => None,
        }
    }

    /// A network failure (as opposed to the server answering with an error).
    pub fn is_network(&self) -> bool {
        matches!(self, KlexError::Network(_))
    }
}

fn describe_net(k: &NetKind) -> String {
    match k {
        NetKind::Dns => "no network or the name didn't resolve".into(),
        NetKind::Timeout => "timed out".into(),
        NetKind::Refused => "connection refused or no route".into(),
        NetKind::Tls => "secure connection failed".into(),
        NetKind::Other(m) => m.clone(),
    }
}

/// Short, plain words for a failed request (ErrorText.describe): the network reason, or the
/// message when it is short.
pub fn describe(e: &KlexError) -> String {
    match e {
        KlexError::Network(k) => describe_net(k),
        other => {
            let m = other.to_string();
            if !m.trim().is_empty() && m.chars().count() <= 60 {
                m
            } else {
                "network error".into()
            }
        }
    }
}

/// Classifies a transport error by walking its source chain (reqwest wraps hyper wraps io).
pub fn classify(err: &(dyn std::error::Error + 'static)) -> NetKind {
    let mut chain = String::new();
    let mut cur: Option<&(dyn std::error::Error + 'static)> = Some(err);
    let mut io_kind = None;
    while let Some(e) = cur {
        chain.push_str(&e.to_string().to_lowercase());
        chain.push(' ');
        if let Some(io) = e.downcast_ref::<std::io::Error>() {
            io_kind = Some(io.kind());
        }
        cur = e.source();
    }
    use std::io::ErrorKind as K;
    if chain.contains("timed out") || chain.contains("timeout") || io_kind == Some(K::TimedOut) {
        NetKind::Timeout
    } else if chain.contains("dns error")
        || chain.contains("failed to lookup")
        || chain.contains("name or service not known")
    {
        NetKind::Dns
    } else if chain.contains("certificate") || chain.contains("tls") || chain.contains("handshake")
    {
        NetKind::Tls
    } else if matches!(
        io_kind,
        Some(K::ConnectionRefused | K::HostUnreachable | K::NetworkUnreachable)
    ) || chain.contains("connection refused")
        || chain.contains("no route")
    {
        NetKind::Refused
    } else {
        let first = err.to_string();
        NetKind::Other(if first.chars().count() <= 60 {
            first
        } else {
            "network error".into()
        })
    }
}

impl From<reqwest::Error> for KlexError {
    fn from(e: reqwest::Error) -> Self {
        if let (Some(status), Some(url)) = (e.status(), e.url()) {
            return KlexError::status(status.as_u16(), url.as_str());
        }
        if e.is_timeout() {
            return KlexError::Network(NetKind::Timeout);
        }
        KlexError::Network(classify(&e))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wording() {
        assert_eq!(
            describe(&KlexError::Network(NetKind::Dns)),
            "no network or the name didn't resolve"
        );
        assert_eq!(describe(&KlexError::Network(NetKind::Timeout)), "timed out");
        assert_eq!(describe(&KlexError::Other("x".repeat(61))), "network error");
        let e = KlexError::status(401, "https://h/library?X-Plex-Token=secret");
        assert_eq!(
            e.to_string(),
            "HTTP 401 for https://h/library?X-Plex-Token=***"
        );
        assert_eq!(e.http_status(), Some(401));
    }

    #[test]
    fn io_refused_is_classified() {
        let io = std::io::Error::new(std::io::ErrorKind::ConnectionRefused, "nope");
        assert_eq!(classify(&io), NetKind::Refused);
    }
}
