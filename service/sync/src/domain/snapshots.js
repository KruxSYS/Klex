"use strict";

/**
 * Read-only views of room state that go out on the wire.
 *
 * Shapes are fixed by the player: it reads peers[].{id,name,role,posMs,playing,
 * playbackState,bufferedMs} and hosts[].{key,hostName,clientCount,source,media,
 * playing}.
 */

const { config } = require("../config");
const { broadcastRoom } = require("../ws/transport");
const proto = require("../ws/protocol");

function buildPeersSnapshot(room) {
  const out = [];

  if (room.host) {
    const hostPos = Number.isFinite(room.state?.posMs) ? Math.max(0, Math.floor(room.state.posMs)) : 0;
    out.push({
      id: room.host.id,
      name: room.host.name || "Host",
      role: "host",
      posMs: hostPos,
      playing: !!room.state?.playing,
      at: room.state?.updatedAt ?? room.updatedAt,
      isAuto: !!room.host.isAuto,
    });
  }

  for (const c of room.clients) {
    const st = c.clientState || null;
    out.push({
      id: c.id,
      name: c.name || "Client",
      role: "client",
      posMs: st?.posMs ?? 0,
      bufferedMs: st?.bufferedMs ?? 0,
      playbackState: st?.playbackState ?? "unknown",
      playing: st?.playing ?? false,
      at: st?.at ?? 0,
    });
  }

  out.sort((a, b) => {
    if (a.role !== b.role) return a.role === "host" ? -1 : 1;
    return String(a.name).localeCompare(String(b.name));
  });

  return out;
}

function broadcastPeersSnapshot(room) {
  broadcastRoom(room, proto.clients(room.key, buildPeersSnapshot(room)));
}

/**
 * The room browser list.
 *
 * Note `key` is included so the player's room picker can offer a Join button,
 * which also means anyone connected can enumerate every room. Set
 * HIDE_ROOM_KEYS=1 to withhold it (the picker then cannot join, so this is off
 * by default).
 */
function buildHostsList(rooms) {
  const out = [];
  for (const room of rooms) {
    if (!room.host) continue;
    const state = room.state;

    out.push({
      key: config.HIDE_ROOM_KEYS ? null : room.key,
      hostName: room.host.name || "Host",
      clientCount: room.clients.size,
      hasState: !!state,
      source: state?.source
        ? {
            serverId: state.source.serverId ?? null,
            serverName: state.source.serverName ?? null,
            baseUrl: state.source.baseUrl ?? null,
          }
        : null,
      media: state?.media
        ? {
            id: state.media.id ?? null,
            title: state.media.title || state.media.grandparentTitle || state.media.parentTitle || null,
            type: state.media.type ?? null,
            ratingKey: state.media.ratingKey ?? null,
            duration: state.media.duration ?? null,
            year: state.media.year ?? null,
            grandparentTitle: state.media.grandparentTitle ?? null,
            parentIndex: state.media.parentIndex ?? null,
            index: state.media.index ?? null,
          }
        : null,
      playing: state?.playing ?? false,
      posMs: state?.posMs ?? 0,
      updatedAt: state?.updatedAt ?? room.updatedAt,
      stateV: room.stateV,
      isAutoHost: !!room.host.isAuto,
      // AutoHost only: the player's dropdown section and position.
      channel:
        room.host.isAuto && room.autoHostMeta
          ? { group: room.autoHostMeta.group ?? null, order: room.autoHostMeta.sortKey ?? null }
          : null,
    });
  }
  return out;
}

module.exports = { buildPeersSnapshot, broadcastPeersSnapshot, buildHostsList };
