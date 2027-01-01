"use strict";

/**
 * Live channels: owner-made, stored in the data volume, each running as an AutoHost room.
 *
 * A channel belongs to exactly one Plex server (`serverId`); its room is tagged with it, so it is
 * listed to, and joinable by, only people with access to that server (see domain/access.js). The
 * room's playhead comes from the schedule (./schedule.js), recomputed on every tick and on every
 * join, so every viewer gets the same item at the same offset. Viewers play the item from their
 * own access to that Plex server: the server streams nothing and holds no token.
 *
 * Ownership: a channel stores the Plex account id of the person who made it (`creatorAccountId`).
 * Its creator or the Plex server's owner may edit, delete and control it (access.canAdminChannel);
 * any manager of the server may still create channels and reorder the list.
 *
 * Live control (pause / play / skip) only moves the schedule's inputs, so the room stays
 * deterministic and survives a restart:
 *   pause  pausedAt = now                    (the schedule is read at pausedAt while it is set)
 *   play   epochMs += now - pausedAt          (resumes at exactly the paused offset)
 *   skip   epochMs -= remaining of the item   (the next slot starts "now", across passes too)
 *
 * Limits (env): MAX_CHANNELS_PER_SERVER, MAX_ITEMS_PER_CHANNEL, MAX_SERVERS_PER_ACCOUNT, and for all
 * channels together MAX_CHANNELS and MAX_CHANNEL_DATA_BYTES (plex.tv accounts and servers are free).
 */

const crypto = require("node:crypto");
const { wallNow, monoMs } = require("../lib/clock");
const { config } = require("../config");
const { logI, logW } = require("../lib/log");
const { makeRoomKey } = require("../lib/ids");
const rooms = require("../domain/rooms");
const { bumpSemantic } = require("../domain/sync");
const { sendNotification } = require("../domain/notify");
const access = require("../domain/access");
const { sendClients } = require("../ws/transport");
const proto = require("../ws/protocol");
const { nowPlaying, upcoming } = require("./schedule");
const { validateChannel } = require("./validate");

const SCHEDULE_COUNT = 50;
const SCHEDULE_HORIZON_MS = 24 * 3600 * 1000;

/** The media payload the clients expect (mirrors the web player's buildHostMediaPayload). */
function mediaFor(item) {
  return {
    id: item.ratingKey,
    ratingKey: item.ratingKey,
    key: item.ratingKey,
    type: item.type,
    title: item.title,
    grandparentTitle: item.grandparentTitle ?? null,
    parentTitle: item.parentTitle ?? null,
    parentIndex: item.parentIndex ?? null,
    index: item.index ?? null,
    year: item.year ?? null,
    guid: item.guid ?? null,
    durationMs: item.durationMs,
    duration: item.durationMs,
    plex: { ratingKey: item.ratingKey },
  };
}

/** The instant the schedule is read at: the pause moment while paused, else now. */
function effectiveNow(ch, now) {
  return Number.isFinite(ch.pausedAt) ? ch.pausedAt : now;
}

/** Episode label for announcements: "Show · S01E02" or the title. */
function itemLabel(item) {
  if (!item) return "the next item";
  if (item.type === "episode" && item.grandparentTitle) {
    const pad = (n) => String(n ?? 0).padStart(2, "0");
    return `${item.grandparentTitle} · S${pad(item.parentIndex)}E${pad(item.index)}`;
  }
  return item.title || "the next item";
}

/**
 * What a manager sees of a channel (the full item list, for editing), with the rights of the
 * peer asking: `mine` (made by them), `canAdmin` (may edit, delete, control), and the creator's
 * name when this process happens to know it (never stored).
 */
function publicChannel(ch, room, peer, names, now) {
  const np = nowPlaying(ch, effectiveNow(ch, now));
  const creatorName = names.get(String(ch.creatorAccountId));
  return {
    id: ch.id,
    name: ch.name,
    group: ch.group,
    order: ch.order,
    mode: ch.mode,
    roomKey: room?.key ?? ch.roomKey,
    sources: ch.sources,
    items: ch.items,
    itemCount: ch.items.length,
    totalMs: ch.items.reduce((s, it) => s + it.durationMs, 0),
    epochMs: ch.epochMs,
    viewers: room ? room.clients.size : 0,
    now: np
      ? {
          ratingKey: np.item.ratingKey,
          title: np.item.title,
          grandparentTitle: np.item.grandparentTitle,
          parentIndex: np.item.parentIndex ?? null,
          index: np.item.index ?? null,
          type: np.item.type,
          offsetMs: np.offsetMs,
          durationMs: np.item.durationMs,
        }
      : null,
    paused: Number.isFinite(ch.pausedAt),
    mine: !!peer?.auth && String(peer.auth.accountId) === String(ch.creatorAccountId),
    canAdmin: access.canAdminChannel(peer, ch),
    ...(creatorName ? { creatorName } : {}),
    updatedAt: ch.updatedAt,
  };
}

/**
 * @param {{store: ReturnType<import("../store").openStore>, limits: {channelsPerServer, itemsPerChannel,
 *          serversPerAccount, channels?, dataBytes?}, prefix?: string, now?: () => number}} opts
 */
function createChannelManager({ store, limits, prefix = "", now = wallNow }) {
  /** @type {Map<string, object>} channel id -> room */
  const roomsById = new Map();
  /** @type {Map<string, string>} Plex account id -> display name, from this process's sign-ins only */
  const names = new Map();

  const all = () => store.channels();
  /** @type {WeakMap<object, number>} items array -> its size as stored (a channel's items are replaced, never edited) */
  const itemBytes = new WeakMap();
  const sizeOf = (ch) => {
    let n = itemBytes.get(ch.items);
    if (n == null) itemBytes.set(ch.items, (n = Buffer.byteLength(JSON.stringify(ch.items))));
    return n;
  };
  /** Is there room for `items` in place of channel `replaced` (null: a new channel)? */
  function hasRoom(items, replaced) {
    if (!Number.isFinite(limits.dataBytes)) return true;
    const others = all().reduce((sum, c) => (c === replaced ? sum : sum + sizeOf(c)), 0);
    return others + sizeOf({ items }) <= limits.dataBytes;
  }
  const full = () => err("LIMIT_REACHED", "This sync server has no room for more channels.", { limit: "channels", max: limits.channels });
  const forServer = (serverId) =>
    all()
      .filter((c) => c.serverId === serverId)
      .sort((a, b) => a.order - b.order || a.createdAt - b.createdAt);

  function roomName(ch) {
    return prefix ? `${prefix} ${ch.name}` : ch.name;
  }

  /** Point the room's state at the schedule's current item and offset. */
  function applySchedule(room, ch) {
    const t = now();
    const paused = Number.isFinite(ch.pausedAt);
    const np = nowPlaying(ch, effectiveNow(ch, t));
    if (!np) {
      room.state = null;
      return;
    }
    const prevKey = room.state?.media?.ratingKey ?? null;
    const prevPlaying = room.state ? !!room.state.playing : null;
    room.state = {
      source: { serverId: ch.serverId, serverName: ch.serverName },
      media: mediaFor(np.item),
      playing: !paused,
      posMs: np.offsetMs,
      rate: 1.0,
      durMs: np.item.durationMs,
      updatedAt: t,
    };
    room.hostClock = t;
    room.advanceMono = monoMs();
    room.updatedAt = t;
    room.stateV = (room.stateV | 0) + 1;
    // A new item (or the first one) or a pause/play is a semantic change, so stale controls can't
    // apply to it.
    if (prevKey !== np.item.ratingKey || prevPlaying !== !paused || room.stateV === 1) bumpSemantic(room);
    // The item rolled over on its own: viewers' Schedule tabs move on with it.
    if (prevKey != null && prevKey !== np.item.ratingKey && room.clients.size) pushSchedule(room, ch);
  }

  function scheduleMessage(room, ch) {
    const t = now();
    const up = upcoming(ch, t, { count: SCHEDULE_COUNT, horizonMs: SCHEDULE_HORIZON_MS });
    return proto.schedule({ key: room.key, channelId: ch.id, paused: up.paused, items: up.items, serverTime: t });
  }

  function pushSchedule(room, ch) {
    if (room.clients.size) sendClients(room, scheduleMessage(room, ch));
  }

  function ensureRoom(ch) {
    let room = roomsById.get(ch.id);
    if (!room) {
      const host = rooms.makeAutoHostPeer(roomName(ch));
      room = rooms.createRoom(host, { serverId: ch.serverId, serverName: ch.serverName, key: ch.roomKey, channelId: ch.id });
      if (room.key !== ch.roomKey) ch.roomKey = room.key; // only when the stored key was taken
      roomsById.set(ch.id, room);
    }
    room.host.name = roomName(ch);
    room.serverName = ch.serverName;
    room.autoHostMeta = { group: ch.group, sortKey: ch.order, channelId: ch.id };
    // The schedule, not dead reckoning, decides the position (domain/sync.js advancePlayhead).
    room.liveState = () => applySchedule(room, ch);
    applySchedule(room, ch);
    return room;
  }

  function dropRoom(id) {
    const room = roomsById.get(id);
    if (!room) return;
    roomsById.delete(id);
    rooms.handleHostLoss(room, "ROOM_CLOSED", "This channel was removed.");
  }

  /** Start every stored channel. */
  function start() {
    let changed = false;
    for (const ch of all()) {
      const before = ch.roomKey;
      ensureRoom(ch);
      if (ch.roomKey !== before) changed = true;
    }
    if (changed) store.save();
    logI(`[channels] ${all().length} live channel(s) on ${new Set(all().map((c) => c.serverId)).size} server(s)`);
  }

  function stop() {
    store.flushSync();
    for (const id of [...roomsById.keys()]) {
      const room = roomsById.get(id);
      roomsById.delete(id);
      rooms.deleteRoom(room, "shutdown");
    }
  }

  function renumber(serverId) {
    forServer(serverId).forEach((c, i) => {
      c.order = i;
      const room = roomsById.get(c.id);
      if (room) room.autoHostMeta = { ...room.autoHostMeta, sortKey: i };
    });
  }

  function err(code, message, extra) {
    return { error: { code, message, extra } };
  }

  function save(msg, ctx) {
    const v = validateChannel(msg.channel, { maxItems: limits.itemsPerChannel });
    if (!v.ok) return err(v.code, v.message, v.extra);
    const input = v.channel;
    const list = all();
    const t = now();

    if (input.id) {
      const ch = list.find((c) => c.id === input.id);
      if (!ch || ch.serverId !== ctx.serverId) return err("NOT_MANAGER", "That channel isn't on this Plex server.");
      if (!access.canAdminChannel(ctx.peer, ch)) {
        return err("NOT_CHANNEL_OWNER", "Only the channel's creator or the server owner can change it.");
      }
      if (!hasRoom(input.items, ch)) return full();
      const contentChanged =
        ch.mode !== input.mode || JSON.stringify(ch.items.map((i) => [i.ratingKey, i.durationMs])) !== JSON.stringify(input.items.map((i) => [i.ratingKey, i.durationMs]));
      Object.assign(ch, {
        name: input.name,
        group: input.group,
        mode: input.mode,
        sources: input.sources,
        items: input.items,
        serverName: ctx.serverName,
        updatedAt: t,
      });
      if (input.order != null && input.order !== ch.order) {
        const others = forServer(ctx.serverId).filter((c) => c.id !== ch.id);
        others.splice(Math.min(input.order, others.length), 0, ch);
        others.forEach((c, i) => (c.order = i));
      }
      // New content starts from its beginning; a rename or regroup keeps the programme running.
      if (contentChanged) {
        ch.epochMs = t;
        ch.seed = crypto.randomInt(0, 2 ** 31);
        ch.pausedAt = null;
      }
      store.setChannels(list);
      renumber(ctx.serverId);
      const room = ensureRoom(ch);
      if (contentChanged) {
        bumpSemantic(room);
        sendClients(room, proto.sync(room));
      }
      pushSchedule(room, ch);
      logI("[channels] updated", ch.id, `items=${ch.items.length}`, contentChanged ? "restarted" : "kept schedule");
      return { channel: ch };
    }

    const onServer = forServer(ctx.serverId);
    if (onServer.length >= limits.channelsPerServer) {
      return err("LIMIT_REACHED", `A Plex server can have up to ${limits.channelsPerServer} channels.`, {
        limit: "channelsPerServer",
        max: limits.channelsPerServer,
      });
    }
    if (list.length >= (limits.channels ?? Infinity) || !hasRoom(input.items, null)) return full();
    const accountServers = new Set(list.filter((c) => c.creatorAccountId === ctx.accountId).map((c) => c.serverId));
    if (!accountServers.has(ctx.serverId) && accountServers.size >= limits.serversPerAccount) {
      return err("LIMIT_REACHED", `One account can run channels on up to ${limits.serversPerAccount} Plex servers.`, {
        limit: "serversPerAccount",
        max: limits.serversPerAccount,
      });
    }

    const ch = {
      id: crypto.randomUUID(),
      serverId: ctx.serverId,
      serverName: ctx.serverName,
      creatorAccountId: ctx.accountId,
      name: input.name,
      group: input.group,
      order: onServer.length,
      mode: input.mode,
      seed: crypto.randomInt(0, 2 ** 31),
      epochMs: t,
      pausedAt: null,
      roomKey: makeRoomKey((k) => !!rooms.getRoom(k) || list.some((c) => c.roomKey === k)),
      sources: input.sources,
      items: input.items,
      createdAt: t,
      updatedAt: t,
    };
    if (input.order != null && input.order < onServer.length) {
      onServer.splice(input.order, 0, ch);
      onServer.forEach((c, i) => (c.order = i));
    }
    list.push(ch);
    store.setChannels(list);
    renumber(ctx.serverId);
    ensureRoom(ch);
    logI("[channels] created", ch.id, `items=${ch.items.length}`);
    return { channel: ch };
  }

  function remove(msg, ctx) {
    const id = String(msg.id || "");
    const list = all();
    const ch = list.find((c) => c.id === id);
    if (!ch || ch.serverId !== ctx.serverId) return err("NOT_MANAGER", "That channel isn't on this Plex server.");
    if (!access.canAdminChannel(ctx.peer, ch)) {
      return err("NOT_CHANNEL_OWNER", "Only the channel's creator or the server owner can remove it.");
    }
    store.setChannels(list.filter((c) => c.id !== id));
    renumber(ctx.serverId);
    store.save();
    dropRoom(id);
    logI("[channels] deleted", id);
    return {};
  }

  function reorder(msg, ctx) {
    const ids = Array.isArray(msg.ids) ? msg.ids.map(String) : [];
    const mine = forServer(ctx.serverId);
    if (ids.length !== mine.length || !mine.every((c) => ids.includes(c.id))) {
      return err("BAD_CHANNEL", "Send every channel of this server, in the new order.");
    }
    ids.forEach((id, i) => {
      mine.find((c) => c.id === id).order = i;
    });
    store.save();
    renumber(ctx.serverId);
    store.save();
    return {};
  }

  /**
   * Pause, play or skip a channel for everyone watching it. The one entry point for both the
   * in-room `control` and the manager's `channelControl`.
   *
   * @param {string} id channel id
   * @param {"pause"|"play"|"skip"} action
   * @param {object} peer the verified peer asking
   * @param {{ratingKey?: string}} [opts] act only if this item is still on (stale guard)
   * @returns {{ok: true, changed: boolean} | {error: {code, message}}}
   */
  function control(id, action, peer, { ratingKey } = {}) {
    const ch = all().find((c) => c.id === String(id || ""));
    if (!ch) return err("NOT_MANAGER", "That channel no longer exists.");
    if (!["pause", "play", "skip"].includes(action)) return err("BAD_CHANNEL", "A channel can be paused, played or skipped.");
    if (!access.canAdminChannel(peer, ch)) {
      return err("NOT_CHANNEL_OWNER", "Only the channel's creator or the server owner can control it.");
    }
    const t = now();
    if (t - (peer.lastControlAt || 0) < config.CONTROL_COOLDOWN_MS) return { ok: true, changed: false };
    peer.lastControlAt = t;

    const paused = Number.isFinite(ch.pausedAt);
    const np = nowPlaying(ch, effectiveNow(ch, t));
    if (!np) return { ok: true, changed: false };
    if (ratingKey != null && String(ratingKey) !== String(np.item.ratingKey)) {
      return err("STALE_CONTROL", "The channel has moved on; look again.");
    }

    if (action === "pause") {
      if (paused) return { ok: true, changed: false };
      ch.pausedAt = t;
    } else if (action === "play") {
      if (!paused) return { ok: true, changed: false };
      ch.epochMs += t - ch.pausedAt;
      ch.pausedAt = null;
    } else {
      // The rest of this item, taken off the clock: the next slot (in this pass or, from the last
      // slot, the first of the next pass with its own shuffle) starts at the effective "now".
      ch.epochMs -= np.remainingMs;
    }
    ch.updatedAt = t;
    store.save();

    const room = roomsById.get(ch.id) || ensureRoom(ch);
    applySchedule(room, ch);
    bumpSemantic(room);
    sendClients(room, proto.sync(room));
    const who = peer.name || names.get(String(peer.auth?.accountId)) || "Someone";
    const text =
      action === "pause"
        ? `${who} paused the channel`
        : action === "play"
          ? `${who} resumed the channel`
          : `${who} skipped to ${itemLabel(nowPlaying(ch, effectiveNow(ch, t))?.item)}`;
    sendNotification(room, peer, { text, level: "info", ttlMs: 3000 });
    pushSchedule(room, ch);
    logI("[channels] control", ch.id, action, `by=${peer.id}`, Number.isFinite(ch.pausedAt) ? "paused" : "playing");
    return { ok: true, changed: true };
  }

  /** The channel behind a room, or null for a people's room. */
  function channelForRoom(room) {
    const id = room?.channelId || room?.autoHostMeta?.channelId;
    return id ? all().find((c) => c.id === id) || null : null;
  }

  /** `welcome.channel` for a peer joining a channel room. */
  function welcomeInfo(room, peer) {
    const ch = channelForRoom(room);
    if (!ch) return null;
    return { id: ch.id, name: ch.name, canControl: access.canAdminChannel(peer, ch), paused: Number.isFinite(ch.pausedAt) };
  }

  /** The `schedule` reply for a channel room, or null for a people's room. */
  function scheduleForRoom(room) {
    const ch = channelForRoom(room);
    return ch ? scheduleMessage(room, ch) : null;
  }

  /** Remember a display name for an account (memory only; shown as a channel's creator). */
  function noteName(accountId, name) {
    if (accountId == null || typeof name !== "string" || !name.trim()) return;
    names.set(String(accountId), name.trim().slice(0, 48));
    if (names.size > 5000) names.delete(names.keys().next().value);
  }

  /** Handle a channel* message for a verified manager. */
  function handle(msg, ctx) {
    switch (msg.t) {
      case "channelList":
        return {};
      case "channelControl": {
        const r = control(msg.id, msg.action, ctx.peer, { ratingKey: msg.ratingKey });
        return r.error ? r : {};
      }
      case "channelSave":
        return save(msg, ctx);
      case "channelDelete":
        return remove(msg, ctx);
      case "channelReorder":
        return reorder(msg, ctx);
      default:
        logW("[channels] unknown", msg.t);
        return err("UNKNOWN_TYPE", "Unknown channel message.");
    }
  }

  function listForServer(serverId, peer) {
    const t = now();
    return forServer(serverId).map((c) => publicChannel(c, roomsById.get(c.id), peer, names, t));
  }

  /** Per tick: every channel room follows its schedule (the tick loop then sends `sync`). */
  function tick() {
    for (const [id, room] of roomsById) {
      const ch = all().find((c) => c.id === id);
      if (ch) applySchedule(room, ch);
    }
  }

  return {
    start,
    stop,
    tick,
    handle,
    control,
    listForServer,
    welcomeInfo,
    scheduleForRoom,
    channelForRoom,
    noteName,
    roomFor: (id) => roomsById.get(id) || null,
  };
}

module.exports = { createChannelManager, mediaFor, itemLabel };
