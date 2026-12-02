"use strict";

/**
 * Who may see, join, host on or manage which Plex server.
 *
 * `peer.auth` is set by a successful `auth` (plex/verify.js, or jellyfin/verify.js with one `jf:` server): { accountId, servers: Map(serverId ->
 * {name, owned}), verifiedAt }. Every room and channel carries exactly one `serverId`; a peer sees
 * and joins it only when that id is in its verified set. Nobody gets the full list.
 */

const { config } = require("../config");

function isAuthed(peer) {
  return !!peer?.auth;
}

/** True when the peer's verified Plex servers include `serverId`. */
function canAccess(peer, serverId) {
  return !!(serverId && peer?.auth?.servers?.has(String(serverId)));
}

/** Channel management: the server's owner, or (CHANNEL_MANAGERS=shared) anyone it is shared with. */
function canManage(peer, serverId) {
  // Live channels are Plex-only: nobody manages them on a Jellyfin server (`jf:` ids).
  if (String(serverId || "").startsWith("jf:")) return false;
  const s = peer?.auth?.servers?.get(String(serverId || ""));
  if (!s) return false;
  return s.owned || config.CHANNEL_MANAGERS === "shared";
}

/**
 * May this peer remove, edit or control a live channel? Its creator (the Plex account id stored as
 * `creatorAccountId`, while they still reach the channel's server) or the owner of that server.
 */
function canAdminChannel(peer, ch) {
  if (!peer?.auth || !ch?.serverId || String(ch.serverId).startsWith("jf:")) return false;
  const s = peer.auth.servers?.get(String(ch.serverId));
  if (!s) return false;
  if (s.owned === true) return true;
  return ch.creatorAccountId != null && String(peer.auth.accountId) === String(ch.creatorAccountId);
}

/** A room is visible to a peer when it is tagged with a server the peer can reach. */
function canSeeRoom(peer, room) {
  return !!room?.serverId && canAccess(peer, room.serverId);
}

/** The `servers` list of an `auth` reply: owned first, then by name. */
function serverList(peer) {
  if (!peer?.auth) return [];
  return [...peer.auth.servers.entries()]
    .map(([serverId, s]) => ({ serverId, serverName: s.name, owned: !!s.owned, canManage: canManage(peer, serverId) }))
    .sort((a, b) => Number(b.owned) - Number(a.owned) || a.serverName.localeCompare(b.serverName));
}

module.exports = { isAuthed, canAccess, canManage, canAdminChannel, canSeeRoom, serverList };
