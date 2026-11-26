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
const { canSeeRoom } = require("./access");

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
 * The room browser list for one connection.
 *
 * Krex: only rooms tagged with a Plex server the viewer verified access to are included (a room
 * whose server is not known yet - an older host that hasn't sent `state` - is listed to nobody).
 * Keys are published so the picker can offer Join; joining checks access again.
 *
 * @param {Iterable<object>} rooms
 * @param {object|null} viewer  the asking peer; null lists nothing
 */
function buildHostsList(rooms, viewer) {
  const out = [];
  if (!viewer) return out;
  for (const room of rooms) {
    if (!room.host) continue;
    if (!canSeeRoom(viewer, room)) continue;
    const state = room.state;

    out.push({
      serverId: room.serverId,
      key: config.HIDE_ROOM_KEYS ? null : room.key,
      hostName: room.host.name || "Host",
      clientCount: room.clients.size,
      hasState: !!state,
      // Always the room's verified server, so a viewer never sees a server id other than its own.
      source: {
        serverId: room.serverId,
        serverName: viewer.auth.servers.get(room.serverId)?.name ?? state?.source?.serverName ?? room.serverName ?? null,
      },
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

/**
 * The `servers` list of a `hosts` reply: every Plex server the viewer can reach that has a room or
 * channel, in the order clients group by (owned first, then by name), with counts.
 */
function buildServersSummary(list, viewer) {
  if (!viewer?.auth) return [];
  const by = new Map();
  for (const h of list) {
    const e = by.get(h.serverId) || { serverId: h.serverId, serverName: h.source?.serverName || h.serverId, rooms: 0, channels: 0 };
    if (h.isAutoHost) e.channels += 1;
    else e.rooms += 1;
    by.set(h.serverId, e);
  }
  const owned = (id) => !!viewer.auth.servers.get(id)?.owned;
  return [...by.values()].sort(
    (a, b) => Number(owned(b.serverId)) - Number(owned(a.serverId)) || String(a.serverName).localeCompare(String(b.serverName))
  );
}

module.exports = { buildPeersSnapshot, broadcastPeersSnapshot, buildHostsList, buildServersSummary };
