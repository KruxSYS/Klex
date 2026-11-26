"use strict";

const test = require("node:test");
const assert = require("node:assert");



process.env.LOG_LEVEL = "quiet";

const { applyHostState, roomTick, mediaKey, emptyState, RATE_MIN, RATE_MAX } = require("../src/domain/sync");
const { monoMs, wallNow } = require("../src/lib/clock");

function makeRoom() {
  return {
    key: "TEST-ROOM",
    host: { id: "h1", name: "Host", isAuto: false, ws: null },
    clients: new Set(),
    createdAt: wallNow(),
    updatedAt: wallNow(),
    state: null,
    hostClock: wallNow(),
    advanceMono: monoMs(),
    stateV: 0,
    controlSeq: 0,
    lastSemanticV: 0,
    lastAnnouncedMediaKey: null,
    lastDiscordAnnounceAt: 0,
    autoHostMeta: null,
  };
}

const MEDIA = { id: "1", ratingKey: "1", type: "movie", title: "A" };

test("mediaKey is stable for the same item and differs across items", () => {
  assert.equal(mediaKey({ ratingKey: "1", type: "movie" }), mediaKey({ ratingKey: "1", type: "movie" }));
  assert.notEqual(mediaKey({ ratingKey: "1", type: "movie" }), mediaKey({ ratingKey: "2", type: "movie" }));
  assert.equal(mediaKey(null), null);
});

test("mediaKey falls back to titles when there is no id", () => {
  const k = mediaKey({ type: "episode", grandparentTitle: "Show", parentTitle: "S1" });
  assert.ok(k.includes("Show"));
});

test("applyHostState stores a validated snapshot", () => {
  const room = makeRoom();
  applyHostState(room, {
    source: { serverId: "m1", serverName: "PMS", baseUrl: "http://x" },
    media: MEDIA,
    playing: true,
    posMs: 5000,
    rate: 1,
    durMs: 600000,
  });

  assert.equal(room.state.playing, true);
  assert.equal(room.state.posMs, 5000);
  assert.equal(room.state.durMs, 600000);
  assert.equal(room.state.source.serverId, "m1");
  assert.equal(room.stateV, 1);
});

test("applyHostState clamps a runaway rate", () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, rate: 1000, durMs: 1000 });
  assert.equal(room.state.rate, RATE_MAX);

  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, rate: -5, durMs: 1000 });
  assert.equal(room.state.rate, RATE_MIN);
});

test("applyHostState refuses a negative position and caps at the duration", () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: -9999, durMs: 1000 });
  assert.equal(room.state.posMs, 0);

  applyHostState(room, { media: MEDIA, playing: true, posMs: 99999, durMs: 1000 });
  assert.equal(room.state.posMs, 1000, "position must not exceed the duration");
});

test("no media means not playing and position zero", () => {
  const room = makeRoom();
  applyHostState(room, { media: null, playing: true, posMs: 5000 });
  assert.equal(room.state.playing, false);
  assert.equal(room.state.posMs, 0);
});

test("a position-only update does NOT mark a semantic change", () => {
  // This is the S7 fix: the host pushes state every second, and those pushes
  // must not invalidate a client's in-flight control.
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 1000, durMs: 600000 });
  const semanticAfterFirst = room.lastSemanticV;

  applyHostState(room, { media: MEDIA, playing: true, posMs: 1050, durMs: 600000 });
  applyHostState(room, { media: MEDIA, playing: true, posMs: 1100, durMs: 600000 });

  assert.ok(room.stateV > semanticAfterFirst, "stateV keeps moving");
  assert.equal(room.lastSemanticV, semanticAfterFirst, "semantic version must not move");
});

test("a media change marks a semantic change", () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, durMs: 600000 });
  const before = room.lastSemanticV;
  const res = applyHostState(room, {
    media: { id: "2", ratingKey: "2", type: "movie", title: "B" },
    playing: true,
    posMs: 0,
    durMs: 600000,
  });
  assert.ok(room.lastSemanticV > before);
  assert.equal(res.mediaChanged, true);
});

test("a play/pause transition marks a semantic change", () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, durMs: 600000 });
  const before = room.lastSemanticV;
  applyHostState(room, { media: MEDIA, playing: false, posMs: 0, durMs: 600000 });
  assert.ok(room.lastSemanticV > before, "pausing is semantic");
});

test("a large position jump is treated as a seek, so it is semantic", () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 1000, durMs: 600000 });
  const before = room.lastSemanticV;
  applyHostState(room, { media: MEDIA, playing: true, posMs: 400000, durMs: 600000 });
  assert.ok(room.lastSemanticV > before, "a jump well beyond the prediction is a seek");
});

test("roomTick advances the playhead while playing", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, rate: 1, durMs: 600000 });

  await new Promise((r) => setTimeout(r, 220));
  roomTick(room);

  assert.ok(room.state.posMs >= 150, `expected progress, got ${room.state.posMs}`);
  assert.ok(room.state.posMs <= 500, `expected roughly real time, got ${room.state.posMs}`);
});

test("roomTick does not advance while paused", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: false, posMs: 1234, durMs: 600000 });

  await new Promise((r) => setTimeout(r, 220));
  roomTick(room);

  assert.equal(room.state.posMs, 1234);
});

test("roomTick honours the playback rate", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, rate: 2, durMs: 600000 });

  await new Promise((r) => setTimeout(r, 220));
  roomTick(room);

  assert.ok(room.state.posMs >= 300, `rate 2 should roughly double progress, got ${room.state.posMs}`);
});

test("roomTick never runs past the duration", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 900, rate: 1, durMs: 1000 });

  await new Promise((r) => setTimeout(r, 300));
  roomTick(room);

  assert.equal(room.state.posMs, 1000, "position is capped at the duration");
});

test("roomTick keeps hostClock aligned with the position it reports", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, durMs: 600000 });

  await new Promise((r) => setTimeout(r, 120));
  const before = wallNow();
  roomTick(room);

  // hostClock must describe "now", since posMs is current as of the send.
  assert.ok(room.hostClock >= before, "hostClock should be stamped at send time");
  assert.ok(room.hostClock <= wallNow());
});

test("roomTick is a no-op without a host, state or media", () => {
  const room = makeRoom();
  assert.doesNotThrow(() => roomTick(room));

  room.state = emptyState();
  assert.doesNotThrow(() => roomTick(room));

  applyHostState(room, { media: MEDIA, playing: true, posMs: 10, durMs: 100 });
  room.host = null;
  const pos = room.state.posMs;
  roomTick(room);
  assert.equal(room.state.posMs, pos, "no host means no advance");
});

test("a non-finite position is repaired rather than poisoning the playhead", async () => {
  const room = makeRoom();
  applyHostState(room, { media: MEDIA, playing: true, posMs: 0, durMs: 600000 });
  room.state.posMs = NaN;

  await new Promise((r) => setTimeout(r, 120));
  roomTick(room);

  assert.ok(Number.isFinite(room.state.posMs), "posMs must be finite again");
});
