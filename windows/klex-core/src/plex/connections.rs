//! Which of a Plex server's addresses to use (port of `PlexConnections.kt`). Pure; the network
//! part is in the API client.

use std::collections::{BTreeMap, HashMap, HashSet};

use crate::model::{PlexConnection, PlexServer};

/// Settings › Server connection. `secure_only` (default) keeps every request, and so the Plex
/// token, on https. `pins` maps a server's clientIdentifier to the one uri chosen for it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectionPolicy {
    pub secure_only: bool,
    pub pins: BTreeMap<String, String>,
}

impl Default for ConnectionPolicy {
    fn default() -> Self {
        ConnectionPolicy {
            secure_only: true,
            pins: BTreeMap::new(),
        }
    }
}

/// A connection from a `<Connection>` element's attributes, or `None` without an http(s) uri.
pub fn parse(attr: impl Fn(&str) -> Option<String>) -> Option<PlexConnection> {
    let uri = attr("uri")
        .unwrap_or_default()
        .trim()
        .trim_end_matches('/')
        .to_string();
    let lower = uri.to_ascii_lowercase();
    if !lower.starts_with("http://") && !lower.starts_with("https://") {
        return None;
    }
    Some(PlexConnection {
        uri,
        address: attr("address").unwrap_or_default().trim().to_string(),
        port: attr("port").and_then(|p| p.trim().parse().ok()),
        local: attr("local").as_deref() == Some("1"),
        relay: attr("relay").as_deref() == Some("1"),
        ipv6: attr("IPv6").as_deref() == Some("1"),
    })
}

/// Lower is better while racing: https before http, direct before relay. Local vs remote isn't
/// ranked (whichever answers first wins, which is the LAN when the device is on it).
pub fn rank(c: &PlexConnection) -> i32 {
    (if c.secure() { 0 } else { 2 }) + i32::from(c.relay)
}

/// The connections the policy allows, in the order to list and probe them (stable: plex.tv's
/// own order within a tier, local first).
pub fn allowed(connections: &[PlexConnection], secure_only: bool) -> Vec<PlexConnection> {
    let mut seen = HashSet::new();
    let mut list: Vec<PlexConnection> = connections
        .iter()
        .filter(|c| c.secure() || !secure_only)
        .filter(|c| seen.insert(c.uri.clone()))
        .cloned()
        .collect();
    list.sort_by_key(|c| (rank(c), i32::from(!c.local)));
    list
}

fn same_uri(a: &str, b: &str) -> bool {
    a.eq_ignore_ascii_case(b.trim_end_matches('/'))
}

/// The pinned connection when it is still listed and allowed, else `None` (Automatic).
pub fn active_pin(
    server_id: &str,
    connections: &[PlexConnection],
    policy: &ConnectionPolicy,
) -> Option<PlexConnection> {
    let pin = policy.pins.get(server_id)?;
    allowed(connections, policy.secure_only)
        .into_iter()
        .find(|c| same_uri(&c.uri, pin))
}

/// What to try for a server: only the pin when there is one, else every allowed connection.
pub fn candidates(
    server_id: &str,
    connections: &[PlexConnection],
    policy: &ConnectionPolicy,
) -> Vec<PlexConnection> {
    match active_pin(server_id, connections, policy) {
        Some(p) => vec![p],
        None => allowed(connections, policy.secure_only),
    }
}

/// Every connection is plain http and the policy refuses those.
pub fn blocked_by_secure_only(connections: &[PlexConnection], policy: &ConnectionPolicy) -> bool {
    policy.secure_only && !connections.is_empty() && connections.iter().all(|c| !c.secure())
}

/// The server under the policy (candidates recomputed; the address in use kept while it is a
/// candidate), or `None` when nothing is allowed.
pub fn apply(server: &PlexServer, policy: &ConnectionPolicy) -> Option<PlexServer> {
    if server.connections.is_empty() {
        return Some(server.clone());
    }
    let uris: Vec<String> = candidates(&server.client_identifier, &server.connections, policy)
        .into_iter()
        .map(|c| c.uri)
        .collect();
    let base = if uris.contains(&server.base_url) {
        server.base_url.clone()
    } else {
        uris.first()?.clone()
    };
    Some(PlexServer {
        base_url: base,
        candidates: uris,
        ..server.clone()
    })
}

/// "Local · 192.168.1.20:32400", "Remote · 203.0.113.7:32400", "Plex Relay".
pub fn label(c: &PlexConnection) -> String {
    if c.relay {
        return "Plex Relay".into();
    }
    let place = if c.local { "Local" } else { "Remote" };
    let host = if c.address.trim().is_empty() {
        host_of(&c.uri)
    } else {
        c.address.clone()
    };
    let shown = if c.ipv6 || host.contains(':') {
        format!("[{host}]")
    } else {
        host
    };
    match c.port.or_else(|| port_of(&c.uri)) {
        Some(p) => format!("{place} · {shown}:{p}"),
        None => format!("{place} · {shown}"),
    }
}

/// The second line: encryption, and what a relay costs.
pub fn detail(c: &PlexConnection) -> String {
    let security = if c.secure() {
        "Secure (https)"
    } else {
        "Not encrypted (http) · your Plex token is sent in the clear"
    };
    if c.relay {
        format!("{security} · through Plex, limited speed")
    } else {
        security.to_string()
    }
}

/// The connection whose uri is `uri`, for labelling the one in use.
pub fn find<'a>(
    connections: &'a [PlexConnection],
    uri: Option<&str>,
) -> Option<&'a PlexConnection> {
    let u = uri?;
    connections.iter().find(|c| same_uri(&c.uri, u))
}

fn authority(uri: &str) -> &str {
    let rest = uri.split_once("://").map_or(uri, |(_, r)| r);
    rest.split('/').next().unwrap_or(rest)
}

fn host_of(uri: &str) -> String {
    let a = authority(uri);
    match a.rsplit_once(':') {
        Some((h, _)) => h.to_string(),
        None => a.to_string(),
    }
}

fn port_of(uri: &str) -> Option<i32> {
    authority(uri).rsplit_once(':')?.1.parse().ok()
}

/// Picks a winner as parallel probes come back: a candidate wins once it answered and every
/// better-ranked candidate has failed, so a fast http or relay reply waits for https/direct ones
/// still in flight. [`Race::finish`] (deadline) gives the best that answered so far.
#[derive(Debug, Clone)]
pub struct Race {
    rank_of: HashMap<String, i32>,
    order: Vec<String>,
    pending: HashSet<String>,
    answered: Vec<String>,
}

impl Race {
    pub fn new(candidates: &[(String, i32)]) -> Race {
        Race {
            rank_of: candidates.iter().cloned().collect(),
            order: candidates.iter().map(|c| c.0.clone()).collect(),
            pending: candidates.iter().map(|c| c.0.clone()).collect(),
            answered: Vec::new(),
        }
    }

    /// Records a probe; returns the winner once one is decided.
    pub fn result(&mut self, uri: &str, ok: bool) -> Option<String> {
        self.pending.remove(uri);
        if ok {
            self.answered.push(uri.to_string());
        }
        let best = self.best()?;
        let best_rank = self.rank_of[&best];
        let better_pending = self
            .order
            .iter()
            .any(|u| self.pending.contains(u) && self.rank_of[u] < best_rank);
        (!better_pending).then_some(best)
    }

    /// The best candidate that answered.
    pub fn finish(&self) -> Option<String> {
        self.best()
    }

    /// Lowest rank; the first to answer among equals.
    fn best(&self) -> Option<String> {
        let mut best: Option<&String> = None;
        for u in &self.answered {
            if best.is_none_or(|b| self.rank_of[u] < self.rank_of[b]) {
                best = Some(u);
            }
        }
        best.cloned()
    }
}
