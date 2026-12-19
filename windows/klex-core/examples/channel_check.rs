//! TEST ONLY: a headless live-channel round trip through the desktop's `Room` (the code the app
//! uses) against a sync server with mocked plex.tv (`service/test/compose.mock.yaml`).
//!
//!   cargo run -p klex-core --example channel_check -- ws://dind:8899/ <owner-token> <shared-token>
//!
//! Steps: auth (servers + limits) → channelList → channelSave (create) → channelSave (update with
//! id) → channelControl pause → a shared user's delete is refused (NOT_CHANNEL_OWNER) without
//! ending anything → channelSave with a bad id (BAD_CHANNEL) → channelReorder → channelDelete.
//! Prints one line per step; exits non-zero on the first failure. Tokens are never printed.

use std::sync::Arc;
use std::time::{Duration, Instant};

use klex_core::sync::room::{PlayerPhase, Room, RoomPlayer};
use klex_core::sync::{ChannelItem, ChannelMode, ChannelSource, SyncMode, auth};

struct NoPlayer;

impl RoomPlayer for NoPlayer {
    fn loaded_key(&self) -> Option<String> {
        None
    }
    fn position_ms(&self) -> i64 {
        0
    }
    fn buffered_ms(&self) -> i64 {
        0
    }
    fn duration_ms(&self) -> i64 {
        0
    }
    fn play_intent(&self) -> bool {
        false
    }
    fn phase(&self) -> PlayerPhase {
        PlayerPhase::Idle
    }
    fn set_play(&mut self, _: bool) {}
    fn seek(&mut self, _: i64) {}
    fn set_speed(&mut self, _: f32) {}
}

fn room(rt: &tokio::runtime::Runtime, url: &str, token: &str, name: &str) -> Room {
    let t = token.to_string();
    Room::new(
        rt.handle(),
        url.to_string(),
        Arc::new(move || Some(auth(&t))),
        Arc::new(|| {}),
        name.into(),
    )
}

/// Tick until `done` holds (or 10 s pass).
fn wait(r: &mut Room, what: &str, done: impl Fn(&Room) -> bool) {
    let until = Instant::now() + Duration::from_secs(10);
    while Instant::now() < until {
        r.tick(&mut NoPlayer, None);
        if done(r) {
            return;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    fail(&format!("timed out waiting for {what}"));
}

fn fail(msg: &str) -> ! {
    println!("FAIL {msg}");
    std::process::exit(1);
}

fn check(ok: bool, msg: &str) {
    if ok {
        println!("ok   {msg}");
    } else {
        fail(msg);
    }
}

fn item(rk: &str, title: &str, ms: i64) -> ChannelItem {
    ChannelItem {
        rating_key: rk.into(),
        kind: "movie".into(),
        title: title.into(),
        grandparent_title: None,
        parent_title: None,
        parent_index: None,
        index: None,
        year: Some(2001),
        guid: Some(format!("plex://movie/{rk:0>24}")),
        duration_ms: ms,
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [url, owner_token, shared_token] = args.as_slice() else {
        eprintln!("usage: channel_check <ws-url> <owner-token> <shared-token>");
        std::process::exit(2);
    };
    let rt = tokio::runtime::Runtime::new().unwrap();
    let mut a = room(&rt, url, owner_token, "Owner (channel check)");
    // The socket connects on its first send (the app's Watch party / Details do the same).
    a.refresh_list();

    wait(&mut a, "auth", |r| !r.channels.servers.is_empty());
    let server = a
        .channels
        .manageable()
        .first()
        .map(|s| s.server_id.clone())
        .unwrap_or_else(|| fail("no manageable Plex server in the auth reply"));
    let limits = a.channels.limits;
    check(
        limits.channels_per_server > 0 && limits.items_per_channel > 0,
        &format!(
            "auth: {} server(s), limits {} channels / {} items",
            a.channels.servers.len(),
            limits.channels_per_server,
            limits.items_per_channel
        ),
    );

    let rev = a.channels.rev;
    a.channel_list(&server);
    wait(&mut a, "channelList", |r| r.channels.rev != rev);
    let before = a.channels.list(&server).len();
    let before_ids: Vec<String> = a
        .channels
        .list(&server)
        .iter()
        .map(|c| c.id.clone())
        .collect();
    check(
        a.channels.error.is_none(),
        &format!("channelList: {before} channel(s)"),
    );

    let sources = vec![ChannelSource::new("movie", "500", "Example Film (2001)")];
    let items = vec![
        item("500", "Example Film", 5_400_000),
        item("600", "Another Film", 6_000_000),
    ];
    let rev = a.channels.rev;
    a.channel_save(
        &server,
        None,
        "Klex check",
        "Tests",
        ChannelMode::InOrder,
        &sources,
        &items,
    );
    wait(&mut a, "channelSave (create)", |r| r.channels.rev != rev);
    let row = a
        .channels
        .list(&server)
        .iter()
        .find(|c| !before_ids.contains(&c.id))
        .cloned()
        .unwrap_or_else(|| fail("the new channel isn't in the channels reply"));
    check(
        row.mine && row.can_admin && row.item_count == 2 && row.total_ms == 11_400_000,
        &format!(
            "channelSave create: id {}, mine, canAdmin, {} items, {} ms",
            row.id, row.item_count, row.total_ms
        ),
    );

    let mut more = sources.clone();
    more.push(ChannelSource::new("movie", "700", "Third Film"));
    let mut items3 = items.clone();
    items3.push(item("700", "Third Film", 3_600_000));
    let rev = a.channels.rev;
    a.channel_save(
        &server,
        Some(&row.id),
        "Klex check",
        "Tests",
        ChannelMode::Shuffle,
        &more,
        &items3,
    );
    wait(&mut a, "channelSave (update)", |r| r.channels.rev != rev);
    let row2 = a
        .channels
        .list(&server)
        .iter()
        .find(|c| c.id == row.id)
        .cloned();
    check(
        row2.as_ref().is_some_and(|c| {
            c.item_count == 3 && c.mode == ChannelMode::Shuffle && c.sources.len() == 2
        }),
        "channelSave update (same id): 3 items, shuffle, 2 sources",
    );

    let rev = a.channels.rev;
    let now = row2.and_then(|c| c.now).and_then(|n| n.rating_key);
    a.channel_control_out(&server, &row.id, "pause", now.as_deref());
    wait(&mut a, "channelControl", |r| r.channels.rev != rev);
    check(
        a.channels
            .list(&server)
            .iter()
            .any(|c| c.id == row.id && c.paused),
        "channelControl pause: paused",
    );

    // Another manager (the server is shared with them) may not touch it.
    let mut b = room(&rt, url, shared_token, "Shared (channel check)");
    b.refresh_list();
    wait(&mut b, "auth (shared user)", |r| {
        !r.channels.servers.is_empty()
    });
    let rev = b.channels.rev;
    b.channel_list(&server);
    wait(&mut b, "channelList (shared user)", |r| {
        r.channels.rev != rev
    });
    let seen = b
        .channels
        .list(&server)
        .iter()
        .find(|c| c.id == row.id)
        .cloned();
    check(
        seen.as_ref().is_some_and(|c| !c.mine && !c.can_admin),
        "shared user sees it: not mine, no canAdmin",
    );
    let rev = b.channels.rev;
    b.channel_delete(&server, &row.id);
    wait(&mut b, "refusal", |r| r.channels.rev != rev);
    check(
        b.channels
            .error
            .as_ref()
            .is_some_and(|e| e.code == "NOT_CHANNEL_OWNER")
            && b.mode() == SyncMode::None
            && b.is_open(),
        &format!(
            "shared user's delete refused: {} (connection kept)",
            b.channels
                .error
                .as_ref()
                .map(|e| e.text.as_str())
                .unwrap_or("")
        ),
    );

    let rev = a.channels.rev;
    a.channel_save(
        &server,
        Some("not-a-uuid"),
        "Bad",
        "",
        ChannelMode::InOrder,
        &sources,
        &items,
    );
    wait(&mut a, "BAD_CHANNEL", |r| r.channels.rev != rev);
    check(
        a.channels
            .error
            .as_ref()
            .is_some_and(|e| e.code == "BAD_CHANNEL")
            && a.is_open(),
        &format!(
            "bad id refused: {}",
            a.channels
                .error
                .as_ref()
                .map(|e| e.text.as_str())
                .unwrap_or("")
        ),
    );

    let mut ids: Vec<String> = a
        .channels
        .list(&server)
        .iter()
        .map(|c| c.id.clone())
        .collect();
    ids.reverse();
    let rev = a.channels.rev;
    a.channel_reorder(&server, &ids);
    wait(&mut a, "channelReorder", |r| r.channels.rev != rev);
    let got: Vec<String> = a
        .channels
        .list(&server)
        .iter()
        .map(|c| c.id.clone())
        .collect();
    check(got == ids, "channelReorder: the server keeps the new order");

    let rev = a.channels.rev;
    a.channel_delete(&server, &row.id);
    wait(&mut a, "channelDelete", |r| r.channels.rev != rev);
    check(
        a.channels.error.is_none()
            && !a.channels.list(&server).iter().any(|c| c.id == row.id)
            && a.channels.list(&server).len() == before,
        "channelDelete: gone",
    );
    println!("PASS channel round trip");
}
