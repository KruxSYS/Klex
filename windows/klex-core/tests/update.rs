//! The Windows updater: feed parsing (Android UpdateFeedTest/UpdateUrlsTest cases adapted),
//! policy (UpdatePolicyTest), and the installer check (ApkCheck → size, SHA-256, ed25519):
//! a tampered byte, a wrong key, a missing/damaged signature and a short file are refused.

use base64::Engine as _;
use ed25519_dalek::{Signer, SigningKey};
use klex_core::update::*;
use sha2::Digest;

const FEED: &str = "https://klex.example.com/downloads/windows/latest-windows.json";

fn key(seed: u8) -> SigningKey {
    SigningKey::from_bytes(&[seed; 32])
}

fn feed_for(bytes: &[u8], k: &SigningKey, version: &str) -> String {
    let sig = base64::engine::general_purpose::STANDARD.encode(k.sign(bytes).to_bytes());
    let sha = hex(&sha2::Sha256::digest(bytes));
    serde_json::json!({
        "name": "Klex for Windows", "version": version, "file": "Klex-setup.exe", "url": "Klex-setup.exe",
        "sizeBytes": bytes.len(), "sha256": sha, "signature": sig, "minWindows": "10.0.17763",
        "publishedAt": "2026-12-17T00:00:00Z", "notes": "Fixes."
    })
    .to_string()
}

#[test]
fn feed_parses_and_resolves_relative_urls() {
    let body = b"installer".to_vec();
    let info = parse_feed(&feed_for(&body, &key(1), "1.0.1"), FEED, false).unwrap();
    assert_eq!(info.version, "1.0.1");
    assert_eq!(
        info.url,
        "https://klex.example.com/downloads/windows/Klex-setup.exe"
    );
    assert_eq!(info.size_bytes, 9);
    assert_eq!(info.min_windows_build, Some(17763));
    assert_eq!(info.notes.as_deref(), Some("Fixes."));
}

#[test]
fn feed_rejects_missing_fields_and_bad_urls() {
    for (field, why) in [
        ("version", "version"),
        ("url", "download address"),
        ("sha256", "SHA-256"),
        ("signature", "signature"),
        ("sizeBytes", "size"),
    ] {
        let mut v: serde_json::Value =
            serde_json::from_str(&feed_for(b"x", &key(1), "1.0.1")).unwrap();
        v.as_object_mut().unwrap().remove(field);
        let e = parse_feed(&v.to_string(), FEED, false).unwrap_err();
        assert!(e.contains(why), "{field}: {e}");
    }
    assert!(parse_feed("not json", FEED, false).is_err());
    assert_eq!(resolve(FEED, "http://klex.example.com/x.exe", false), None);
    assert_eq!(
        resolve("http://10.0.0.5:8791/latest-windows.json", "x.exe", true).as_deref(),
        Some("http://10.0.0.5:8791/x.exe")
    );
    assert_eq!(
        resolve(FEED, "https://user:pw@klex.example.com/x.exe", false),
        None
    );
    assert_eq!(
        resolve(FEED, "https://cdn.example.com/x.exe", false).as_deref(),
        Some("https://cdn.example.com/x.exe")
    );
    assert_eq!(cap_notes(&"a".repeat(600)).chars().count(), NOTES_MAX);
}

#[test]
fn versions_and_availability() {
    assert!(is_newer("1.0.1", "1.0.0"));
    assert!(is_newer("1.1", "1.0.9"));
    assert!(!is_newer("1.0.0", "1.0.0"));
    assert!(!is_newer("0.9.9", "1.0.0"));
    assert!(is_newer("1.0.1", "1.0.1-test"));
    assert!(!is_newer("1.0.1-test", "1.0.1"));
    assert!(!is_newer("garbage", "1.0.0"));
    let info = parse_feed(&feed_for(b"x", &key(1), "1.0.1"), FEED, false).unwrap();
    assert_eq!(
        availability(&info, "1.0.0", Some(22631)),
        Availability::Available
    );
    assert_eq!(
        availability(&info, "1.0.1", Some(22631)),
        Availability::UpToDate
    );
    assert_eq!(
        availability(&info, "1.0.2", Some(22631)),
        Availability::UpToDate
    );
    assert_eq!(
        availability(&info, "1.0.0", Some(17134)),
        Availability::Unsupported
    );
    assert_eq!(availability(&info, "1.0.0", None), Availability::Available);
}

#[test]
fn policy() {
    let h = 60 * 60 * 1000;
    assert!(should_auto_check(true, 100 * h, 0, 0));
    assert!(!should_auto_check(false, 100 * h, 0, 0));
    assert!(!should_auto_check(true, 100 * h, 90 * h, 0));
    assert!(should_auto_check(true, 100 * h, 76 * h, 0));
    assert!(
        !should_auto_check(true, 100 * h, 0, 100 * h - 1000),
        "a failed try waits an hour"
    );
    assert!(should_auto_check(true, 100 * h, 0, 98 * h));
    assert!(
        should_auto_check(true, 10 * h, 50 * h, 0),
        "a clock gone backwards is due"
    );
    assert!(!should_offer("1.0.1", Some("1.0.1"), false));
    assert!(should_offer("1.0.1", Some("1.0.1"), true));
    assert!(should_offer("1.0.2", Some("1.0.1"), false));
    assert!(can_offer_now(false, false));
    assert!(!can_offer_now(true, false));
    assert!(!can_offer_now(false, true));
}

#[test]
fn the_installer_check_refuses_every_kind_of_bad_file() {
    let k = key(7);
    let pubkey = k.verifying_key().to_bytes();
    let bytes: Vec<u8> = (0..10_000u32).map(|i| (i % 251) as u8).collect();
    let info = parse_feed(&feed_for(&bytes, &k, "1.0.1"), FEED, false).unwrap();
    assert_eq!(verify(&bytes, &info, &pubkey), Ok(()));
    // Short file.
    assert!(
        verify(&bytes[..9_999], &info, &pubkey)
            .unwrap_err()
            .contains("wrong size")
    );
    // One byte changed: the hash catches it first.
    let mut bad = bytes.clone();
    bad[500] ^= 1;
    assert!(
        verify(&bad, &info, &pubkey)
            .unwrap_err()
            .contains("SHA-256")
    );
    // A tampered file with a matching hash (the feed was edited too): the signature catches it.
    let forged = UpdateInfo {
        sha256: hex(&sha2::Sha256::digest(&bad)),
        ..info.clone()
    };
    assert!(
        verify(&bad, &forged, &pubkey)
            .unwrap_err()
            .contains("isn't signed by KruxSYS")
    );
    // Signed with another key.
    let other = parse_feed(&feed_for(&bytes, &key(8), "1.0.1"), FEED, false).unwrap();
    assert!(
        verify(&bytes, &other, &pubkey)
            .unwrap_err()
            .contains("isn't signed by KruxSYS")
    );
    // Missing or damaged signature.
    for sig in ["", "not base64!", "AAAA"] {
        let broken = UpdateInfo {
            signature: sig.into(),
            ..info.clone()
        };
        assert!(
            verify(&bytes, &broken, &pubkey)
                .unwrap_err()
                .contains("signature"),
            "{sig:?}"
        );
    }
}

#[test]
fn the_built_in_key_is_a_valid_ed25519_key() {
    assert!(ed25519_dalek::VerifyingKey::from_bytes(PUBLIC_KEY).is_ok());
    assert!(feed_url().is_some());
}

/// The publish side signs with `openssl pkeyutl -sign -rawin` (publish-windows.sh); this checks
/// such a signature against the built-in key. Runs when KLEX_SIG_SAMPLE=<file> (a file signed
/// with the real key, `<file>.sig` beside it); skipped otherwise.
#[test]
fn an_openssl_signature_verifies_with_the_built_in_key() {
    let Ok(path) = std::env::var("KLEX_SIG_SAMPLE") else {
        return;
    };
    let bytes = std::fs::read(&path).unwrap();
    let sig = std::fs::read(format!("{path}.sig")).unwrap();
    let info = UpdateInfo {
        version: "9.9.9".into(),
        url: "https://klex.example.com/x.exe".into(),
        size_bytes: bytes.len() as u64,
        sha256: hex(&sha2::Sha256::digest(&bytes)),
        signature: base64::engine::general_purpose::STANDARD.encode(sig),
        min_windows_build: None,
        notes: None,
        published_at: None,
    };
    assert_eq!(verify(&bytes, &info, PUBLIC_KEY), Ok(()));
}

/// Regression: 1.0.0 shipped reading /downloads/windows/latest-windows.json while the feed is
/// published at /downloads/latest-windows.json (404 on the live site; the service now serves both).
#[test]
fn the_default_feed_is_the_published_path() {
    assert_eq!(
        DEFAULT_FEED_URL,
        "https://klex.kruxsys.com/downloads/latest-windows.json"
    );
}
