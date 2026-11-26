"use strict";

const test = require("node:test");
const assert = require("node:assert");



process.env.LOG_LEVEL = "quiet";

const { handleControl, isValidAction } = require("../src/domain/controls");
const { applyHostState } = require("../src/domain/sync");
const { monoMs, wallNow } = require("../src/lib/clock");

/** Minimal stand-in for an open WebSocket that records what it was sent. */
function fakeWs() {
  return {
    readyState: 1, // WebSocket.OPEN
    sent: [],
    send(text) {
      this.sent.push(JSON.parse(text));
    },
    ofType(t) {
      return this.sent.filter((m) => m.t === t);
    },
  };
}

function fakePeer(id, role, name) {
  return {
    id,
    role,
    name,
    ws: fakeWs(),
    isAuto: false,
    lastControlAt: 0,
    lastNotifyAt: 0,
    clientState: null,
  };
}

function setup({ playing = true, durMs = 600000 } = {}) {
  const host = fakePeer("h1", "host", "Host");
  const client = fakePeer("c1", "client", "Alice");

  const room = {
    key: "TEST-ROOM",
    host,
    clients: new Set([client]),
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

  applyHostState(room, {
    media: { id: "1", ratingKey: "1", type: "movie", title: "A" },
    playing,
    posMs: 1000,
    durMs,
  });

  return { room, host, client };
}

/** Controls are rate limited per peer; step past the cooldown between calls. */
function pastCooldown(peer) {
  peer.lastControlAt = 0;
}

test("isValidAction accepts only the four playback actions", () => {
  for (const a of ["play", "pause", "seek", "stop"]) assert.equal(isValidAction(a), true);
  for (const a of ["PLAY", "skip", "", null, undefined]) assert.equal(isValidAction(a), false);
});

test("a control with a matching baseV is accepted", () => {
  const { room, client } = setup({ playing: true });
  const res = handleControl(room, client, "pause", undefined, room.stateV);
  assert.equal(res.ok, true);
  assert.equal(room.state.playing, false);
});

test("a control is accepted after position-only updates moved stateV", () => {
  // The regression that made client pause unusable: the host pushes state every
  // second, so baseV was always behind by the time a control landed.
  const { room, client } = setup({ playing: true });
  const baseV = room.stateV;

  for (let i = 0; i < 5; i++) {
    applyHostState(room, {
      media: { id: "1", ratingKey: "1", type: "movie", title: "A" },
      playing: true,
      posMs: 1000 + i * 40,
      durMs: 600000,
    });
  }
  assert.ok(room.stateV > baseV, "stateV moved on");

  const res = handleControl(room, client, "pause", undefined, baseV);
  assert.equal(res.ok, true, "a position-only version gap must not reject the control");
  assert.equal(room.state.playing, false);
  assert.equal(client.ws.ofType("error").length, 0, "no STALE_CONTROL was sent");
});

test("a control is rejected when a semantic change happened since baseV", () => {
  const { room, client } = setup({ playing: true });
  const baseV = room.stateV;

  // The host switches to a different film: the client's view is genuinely stale.
  applyHostState(room, {
    media: { id: "2", ratingKey: "2", type: "movie", title: "B" },
    playing: true,
    posMs: 0,
    durMs: 600000,
  });

  const res = handleControl(room, client, "pause", undefined, baseV);
  assert.equal(res.ok, false);
  assert.equal(res.reason, "stale");

  const errs = client.ws.ofType("error");
  assert.equal(errs.length, 1);
  assert.equal(errs[0].code, "STALE_CONTROL");
  assert.ok(Number.isFinite(errs[0].curV), "the rejection reports the current version");
  assert.equal(client.ws.ofType("sync").length, 1, "a resync follows the rejection");
});

test("a control with no baseV at all is accepted", () => {
  const { room, client } = setup({ playing: true });
  const res = handleControl(room, client, "pause", undefined, undefined);
  assert.equal(res.ok, true);
});

test("pausing an already paused room is a silent no-op", () => {
  const { room, client } = setup({ playing: false });
  const res = handleControl(room, client, "pause", undefined, room.stateV);
  assert.equal(res.ok, false);
  assert.equal(res.reason, "noop");
});

test("playing an already playing room is a silent no-op", () => {
  const { room, client } = setup({ playing: true });
  const res = handleControl(room, client, "play", undefined, room.stateV);
  assert.equal(res.ok, false);
  assert.equal(res.reason, "noop");
});

test("controls are rate limited per peer", () => {
  const { room, client } = setup({ playing: true });
  assert.equal(handleControl(room, client, "pause", undefined, room.stateV).ok, true);
  const second = handleControl(room, client, "play", undefined, room.stateV);
  assert.equal(second.ok, false);
  assert.equal(second.reason, "throttled");
});

test("seek clamps to the item duration and relays the position", () => {
  const { room, client, host } = setup({ playing: true, durMs: 5000 });
  const res = handleControl(room, client, "seek", 999999, room.stateV);
  assert.equal(res.ok, true);
  assert.equal(room.state.posMs, 5000, "seek beyond the end is clamped");

  const ctl = host.ws.ofType("control").pop();
  assert.equal(ctl.action, "seek");
  assert.equal(ctl.posMs, 999999, "the raw request is relayed for the host to apply");
});

test("seek rejects a negative position", () => {
  const { room, client } = setup({ playing: true });
  handleControl(room, client, "seek", -500, room.stateV);
  assert.equal(room.state.posMs, 0);
});

test("stop clears the media and sends a cleared sync", () => {
  const { room, client } = setup({ playing: true });
  const res = handleControl(room, client, "stop", undefined, room.stateV);
  assert.equal(res.ok, true);
  assert.equal(room.state.media, null);
  assert.equal(room.state.playing, false);
  assert.equal(room.state.posMs, 0);

  const syncs = client.ws.ofType("sync");
  const last = syncs[syncs.length - 1];
  assert.equal(last.state.media, null, "clients are told the media is gone");
});

test("a control is refused when the room has no host", () => {
  const { room, client } = setup({ playing: true });
  room.host = null;
  const res = handleControl(room, client, "pause", undefined, room.stateV);
  assert.equal(res.ok, false);
  assert.equal(res.reason, "no-host");
  assert.equal(client.ws.ofType("error")[0].code, "NO_HOST");
});

test("the control is relayed to the host and to other clients, never the sender", () => {
  const { room, client, host } = setup({ playing: true });
  const other = fakePeer("c2", "client", "Bob");
  room.clients.add(other);

  handleControl(room, client, "pause", undefined, room.stateV);

  assert.equal(host.ws.ofType("control").length, 1, "the host is told");
  assert.equal(other.ws.ofType("control").length, 1, "other viewers are told");
  assert.equal(client.ws.ofType("control").length, 0, "the sender is not echoed to");
});

test("every accepted control advances both version counters", () => {
  const { room, client } = setup({ playing: true });
  const v = room.stateV;
  handleControl(room, client, "pause", undefined, room.stateV);
  assert.ok(room.stateV > v);
  assert.equal(room.lastSemanticV, room.stateV, "a control is always a semantic change");
});

test("ctlSeq increases monotonically across controls", () => {
  const { room, client, host } = setup({ playing: true });
  handleControl(room, client, "pause", undefined, room.stateV);
  pastCooldown(client);
  handleControl(room, client, "play", undefined, room.stateV);

  const seqs = host.ws.ofType("control").map((c) => c.ctlSeq);
  assert.equal(seqs.length, 2);
  assert.ok(seqs[1] > seqs[0]);
});
