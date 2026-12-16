//! Port of `PlexConnectionsTest`.

use std::collections::{BTreeMap, HashMap};

use klex_core::model::{Backend, PlexConnection, PlexServer};
use klex_core::plex::connections::{self as pc, ConnectionPolicy, Race};

fn conn(uri: &str, local: bool, relay: bool, address: &str, port: Option<i32>) -> PlexConnection {
    PlexConnection {
        uri: uri.into(),
        address: address.into(),
        port,
        local,
        relay,
        ipv6: false,
    }
}

struct Fx {
    lan_https: PlexConnection,
    lan_http: PlexConnection,
    wan_https: PlexConnection,
    relay: PlexConnection,
    all: Vec<PlexConnection>,
}

fn fx() -> Fx {
    let lan_https = conn(
        "https://192-168-1-20.abc.plex.direct:32400",
        true,
        false,
        "192.168.1.20",
        Some(32400),
    );
    let lan_http = conn(
        "http://192.168.1.20:32400",
        true,
        false,
        "192.168.1.20",
        Some(32400),
    );
    let wan_https = conn(
        "https://203-0-113-7.abc.plex.direct:32400",
        false,
        false,
        "203.0.113.7",
        Some(32400),
    );
    let relay = conn(
        "https://203-0-113-99.abc.plex.direct:8443",
        false,
        true,
        "203.0.113.99",
        Some(8443),
    );
    let all = vec![
        wan_https.clone(),
        lan_http.clone(),
        relay.clone(),
        lan_https.clone(),
    ];
    Fx {
        lan_https,
        lan_http,
        wan_https,
        relay,
        all,
    }
}

fn pins(p: &[(&str, &str)]) -> BTreeMap<String, String> {
    p.iter()
        .map(|(a, b)| (a.to_string(), b.to_string()))
        .collect()
}

#[test]
fn parse_reads_attributes_and_rejects_other_schemes() {
    let attrs: HashMap<&str, &str> = [
        ("uri", "https://h.plex.direct:32400/"),
        ("address", "10.0.0.2"),
        ("port", "32400"),
        ("local", "1"),
        ("relay", "0"),
    ]
    .into();
    let c = pc::parse(|k| attrs.get(k).map(|v| v.to_string())).unwrap();
    assert_eq!(c.uri, "https://h.plex.direct:32400");
    assert!(c.local);
    assert!(!c.relay);
    assert!(c.secure());
    assert_eq!(c.port, Some(32400));
    assert!(pc::parse(|k| (k == "uri").then(|| "ftp://x".to_string())).is_none());
    assert!(pc::parse(|_| None).is_none());
}

#[test]
fn secure_only_drops_http_and_orders_direct_before_relay() {
    let f = fx();
    assert_eq!(
        pc::allowed(&f.all, true),
        vec![f.lan_https, f.wan_https, f.relay]
    );
}

#[test]
fn http_allowed_comes_after_every_secure_connection() {
    let f = fx();
    assert_eq!(
        pc::allowed(&f.all, false),
        vec![f.lan_https, f.wan_https, f.relay, f.lan_http]
    );
}

#[test]
fn pin_is_the_only_candidate() {
    let f = fx();
    let policy = ConnectionPolicy {
        pins: pins(&[("srv", &format!("{}/", f.wan_https.uri))]),
        ..Default::default()
    };
    assert_eq!(
        pc::candidates("srv", &f.all, &policy),
        vec![f.wan_https.clone()]
    );
    assert_eq!(pc::candidates("other", &f.all, &policy).len(), 3);
}

#[test]
fn pin_gone_or_ruled_out_falls_back_to_automatic() {
    let f = fx();
    let gone = ConnectionPolicy {
        pins: pins(&[("srv", "https://old.plex.direct:32400")]),
        ..Default::default()
    };
    assert!(pc::active_pin("srv", &f.all, &gone).is_none());
    assert_eq!(pc::candidates("srv", &f.all, &gone).len(), 3);
    let http_pin = ConnectionPolicy {
        secure_only: true,
        pins: pins(&[("srv", &f.lan_http.uri)]),
    };
    assert!(pc::active_pin("srv", &f.all, &http_pin).is_none());
    assert!(!pc::candidates("srv", &f.all, &http_pin).contains(&f.lan_http));
    let off = ConnectionPolicy {
        secure_only: false,
        ..http_pin
    };
    assert_eq!(pc::candidates("srv", &f.all, &off), vec![f.lan_http]);
}

#[test]
fn http_only_server_is_blocked_by_secure_only() {
    let f = fx();
    let only = vec![f.lan_http];
    assert!(pc::blocked_by_secure_only(
        &only,
        &ConnectionPolicy::default()
    ));
    assert!(pc::candidates("srv", &only, &ConnectionPolicy::default()).is_empty());
    let off = ConnectionPolicy {
        secure_only: false,
        ..Default::default()
    };
    assert!(!pc::blocked_by_secure_only(&only, &off));
    assert!(!pc::blocked_by_secure_only(
        &[],
        &ConnectionPolicy::default()
    ));
}

#[test]
fn apply_keeps_the_address_in_use_when_still_allowed() {
    let f = fx();
    let server = PlexServer {
        name: "Home".into(),
        client_identifier: "srv".into(),
        base_url: f.wan_https.uri.clone(),
        candidates: vec![],
        access_token: "t".into(),
        connections: f.all.clone(),
        kind: Backend::Plex,
        owned: true,
    };
    let auto = pc::apply(&server, &ConnectionPolicy::default()).unwrap();
    assert_eq!(auto.base_url, f.wan_https.uri);
    assert_eq!(
        auto.candidates,
        vec![
            f.lan_https.uri.clone(),
            f.wan_https.uri.clone(),
            f.relay.uri.clone()
        ]
    );

    let on_http = PlexServer {
        base_url: f.lan_http.uri.clone(),
        ..server.clone()
    };
    assert_eq!(
        pc::apply(&on_http, &ConnectionPolicy::default())
            .unwrap()
            .base_url,
        f.lan_https.uri
    );

    let pinned = pc::apply(
        &server,
        &ConnectionPolicy {
            pins: pins(&[("srv", &f.relay.uri)]),
            ..Default::default()
        },
    )
    .unwrap();
    assert_eq!(pinned.base_url, f.relay.uri);
    assert_eq!(pinned.candidates, vec![f.relay.uri.clone()]);

    let http_only = PlexServer {
        connections: vec![f.lan_http.clone()],
        base_url: f.lan_http.uri.clone(),
        ..server
    };
    assert!(pc::apply(&http_only, &ConnectionPolicy::default()).is_none());
}

#[test]
fn labels() {
    let f = fx();
    assert_eq!(pc::label(&f.lan_https), "Local · 192.168.1.20:32400");
    assert_eq!(pc::label(&f.wan_https), "Remote · 203.0.113.7:32400");
    assert_eq!(pc::label(&f.relay), "Plex Relay");
    assert_eq!(
        pc::label(&conn(
            "https://x.plex.direct:32400",
            false,
            false,
            "2001:db8::1",
            Some(32400)
        )),
        "Remote · [2001:db8::1]:32400"
    );
    assert_eq!(
        pc::label(&conn("http://10.0.0.5:32400", true, false, "", None)),
        "Local · 10.0.0.5:32400"
    );
    assert!(pc::detail(&f.lan_http).starts_with("Not encrypted"));
    assert!(pc::detail(&f.relay).contains("limited speed"));
}

fn race(c: &[(&str, i32)]) -> Race {
    Race::new(
        &c.iter()
            .map(|(u, r)| (u.to_string(), *r))
            .collect::<Vec<_>>(),
    )
}

#[test]
fn race_waits_for_better_ranked_probes() {
    let mut r = race(&[("https-wan", 0), ("relay", 1), ("http-lan", 2)]);
    assert_eq!(r.result("http-lan", true), None);
    assert_eq!(r.result("relay", true), None);
    assert_eq!(r.result("https-wan", false).as_deref(), Some("relay"));
}

#[test]
fn race_takes_best_rank_at_once() {
    let mut r = race(&[("a", 0), ("b", 0), ("c", 2)]);
    assert_eq!(r.result("b", true).as_deref(), Some("b"));
}

#[test]
fn race_finish_gives_best_answered() {
    let mut r = race(&[("a", 0), ("b", 2), ("c", 3)]);
    assert_eq!(r.result("c", true), None);
    assert_eq!(r.result("b", true), None);
    assert_eq!(r.finish().as_deref(), Some("b"));
    assert_eq!(race(&[("a", 0)]).finish(), None);
}

#[test]
fn race_all_failed() {
    let mut r = race(&[("a", 0), ("b", 1)]);
    assert_eq!(r.result("a", false), None);
    assert_eq!(r.result("b", false), None);
    assert_eq!(r.finish(), None);
}
