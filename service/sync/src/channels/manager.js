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
 * Limits (env): MAX_CHANNELS_PER_SERVER, MAX_ITEMS_PER_CHANNEL, MAX_SERVERS_PER_ACCOUNT.
 */

const crypto = require("node:crypto");
const { wallNow, monoMs } = require("../lib/clock");
const { logI, logW } = require("../lib/log");
const { makeRoomKey } = require("../lib/ids");
const rooms = require("../domain/rooms");
const { bumpSemantic } = require("../domain/sync");
const { nowPlaying } = require("./schedule");
const { validateChannel } = require("./validate");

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

/** What a manager sees of a channel (the full item list, for editing). */
function publicChannel(ch, room) {
  const now = wallNow();
  const np = nowPlaying(ch, now);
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
    now: np ? { ratingKey: np.item.ratingKey, title: np.item.title, grandparentTitle: np.item.grandparentTitle, offsetMs: np.offsetMs } : null,
    updatedAt: ch.updatedAt,
  };
}

/**
 * @param {{store: ReturnType<import("../store").openStore>, limits: {channelsPerServer, itemsPerChannel,
 *          serversPerAccount}, prefix?: string, now?: () => number}} opts
 */
function createChannelManager({ store, limits, prefix = "" }) {
  /** @type {Map<string, object>} channel id -> room */
  const roomsById = new Map();

  const all = () => store.channels();
  const forServer = (serverId) =>
    all()
      .filter((c) => c.serverId === serverId)
      .sort((a, b) => a.order - b.order || a.createdAt - b.createdAt);

  function roomName(ch) {
    return prefix ? `${prefix} ${ch.name}` : ch.name;
  }

  /** Point the room's state at the schedule's current item and offset. */
  function applySchedule(room, ch) {
    const now = wallNow();
    const np = nowPlaying(ch, now);
    if (!np) {
      room.state = null;
      return;
    }
    const prevKey = room.state?.media?.ratingKey ?? null;
    room.state = {
      source: { serverId: ch.serverId, serverName: ch.serverName },
      media: mediaFor(np.item),
      playing: true,
      posMs: np.offsetMs,
      rate: 1.0,
      durMs: np.item.durationMs,
      updatedAt: now,
    };
    room.hostClock = now;
    room.advanceMono = monoMs();
    room.updatedAt = now;
    room.stateV = (room.stateV | 0) + 1;
    // A new item (or the first one) is a semantic change, so stale controls can't apply to it.
    if (prevKey !== np.item.ratingKey || room.stateV === 1) bumpSemantic(room);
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
    rooms.handleHostLoss(room, "ROOM_CLOSED", "This channel was removed by its owner.");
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
    const now = wallNow();

    if (input.id) {
      const ch = list.find((c) => c.id === input.id);
      if (!ch || ch.serverId !== ctx.serverId) return err("NOT_MANAGER", "That channel isn't on this Plex server.");
      const contentChanged =
        ch.mode !== input.mode || JSON.stringify(ch.items.map((i) => [i.ratingKey, i.durationMs])) !== JSON.stringify(input.items.map((i) => [i.ratingKey, i.durationMs]));
      Object.assign(ch, {
        name: input.name,
        group: input.group,
        mode: input.mode,
        sources: input.sources,
        items: input.items,
        serverName: ctx.serverName,
        updatedAt: now,
      });
      if (input.order != null && input.order !== ch.order) {
        const others = forServer(ctx.serverId).filter((c) => c.id !== ch.id);
        others.splice(Math.min(input.order, others.length), 0, ch);
        others.forEach((c, i) => (c.order = i));
      }
      // New content starts from its beginning; a rename or regroup keeps the programme running.
      if (contentChanged) {
        ch.epochMs = now;
        ch.seed = crypto.randomInt(0, 2 ** 31);
      }
      store.setChannels(list);
      renumber(ctx.serverId);
      ensureRoom(ch);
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
    const accountServers = new Set(list.filter((c) => c.ownerAccountId === ctx.accountId).map((c) => c.serverId));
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
      ownerAccountId: ctx.accountId,
      name: input.name,
      group: input.group,
      order: onServer.length,
      mode: input.mode,
      seed: crypto.randomInt(0, 2 ** 31),
      epochMs: now,
      roomKey: makeRoomKey((k) => !!rooms.getRoom(k) || list.some((c) => c.roomKey === k)),
      sources: input.sources,
      items: input.items,
      createdAt: now,
      updatedAt: now,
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

  /** Handle a channel* message for a verified manager. */
  function handle(msg, ctx) {
    switch (msg.t) {
      case "channelList":
        return {};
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

  function listForServer(serverId) {
    return forServer(serverId).map((c) => publicChannel(c, roomsById.get(c.id)));
  }

  /** Per tick: every channel room follows its schedule (the tick loop then sends `sync`). */
  function tick() {
    for (const [id, room] of roomsById) {
      const ch = all().find((c) => c.id === id);
      if (ch) applySchedule(room, ch);
    }
  }

  return { start, stop, tick, handle, listForServer, roomFor: (id) => roomsById.get(id) || null };
}

module.exports = { createChannelManager, mediaFor };
