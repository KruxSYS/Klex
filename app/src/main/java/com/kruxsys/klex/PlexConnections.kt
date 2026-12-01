package com.kruxsys.klex

/**
 * One of a Plex server's addresses, from a `<Connection>` of plex.tv's resources list: on the LAN
 * (`local`), on the internet, or through Plex Relay (`relay`, bandwidth-limited). https ones are
 * `*.plex.direct` names for the same addresses.
 */
data class PlexConnection(
    val uri: String,
    val address: String,
    val port: Int?,
    val local: Boolean,
    val relay: Boolean,
    val ipv6: Boolean
) {
    val secure: Boolean get() = uri.startsWith("https://", ignoreCase = true)
}

/**
 * How the app connects to Plex servers (Settings › Plex connection). [secureOnly] (default) keeps every
 * request, and so the Plex token, on https; off, plain http is used only when no https connection answers.
 * [pins] maps a server's clientIdentifier to the one connection uri the user chose for it (else Automatic).
 */
data class ConnectionPolicy(
    val secureOnly: Boolean = true,
    val pins: Map<String, String> = emptyMap()
)

/** Pure connection choice; [PlexApi] does the network part. */
object PlexConnections {

    /** A connection from a `<Connection>` element's attributes, or null without a usable uri. */
    fun parse(attr: (String) -> String?): PlexConnection? {
        val uri = attr("uri")?.trim().orEmpty().trimEnd('/')
        if (!uri.startsWith("http://", ignoreCase = true) && !uri.startsWith("https://", ignoreCase = true)) return null
        return PlexConnection(
            uri = uri,
            address = attr("address")?.trim().orEmpty(),
            port = attr("port")?.trim()?.toIntOrNull(),
            local = attr("local") == "1",
            relay = attr("relay") == "1",
            ipv6 = attr("IPv6") == "1"
        )
    }

    /**
     * Preference while racing (lower is better): https before http, direct before relay. Local vs remote
     * isn't ranked: whichever answers first wins, which is the LAN when the device is on it.
     */
    fun rank(c: PlexConnection): Int = (if (c.secure) 0 else 2) + (if (c.relay) 1 else 0)

    /** The connections [policy] lets the app use for [serverId], in the order to list and probe them. */
    fun allowed(connections: List<PlexConnection>, secureOnly: Boolean): List<PlexConnection> =
        connections
            .filter { it.secure || !secureOnly }
            .distinctBy { it.uri }
            // Stable: plex.tv's own order within a tier. Local first so it is listed and probed first.
            .sortedWith(compareBy<PlexConnection>({ rank(it) }, { if (it.local) 0 else 1 }))

    /** The pinned connection for [serverId] when it is still listed and allowed, else null (Automatic). */
    fun activePin(serverId: String, connections: List<PlexConnection>, policy: ConnectionPolicy): PlexConnection? {
        val pin = policy.pins[serverId] ?: return null
        return allowed(connections, policy.secureOnly).firstOrNull { it.uri.equals(pin.trimEnd('/'), ignoreCase = true) }
    }

    /** What to try for a server: only the pin when there is one, else every allowed connection. */
    fun candidates(serverId: String, connections: List<PlexConnection>, policy: ConnectionPolicy): List<PlexConnection> =
        activePin(serverId, connections, policy)?.let { listOf(it) } ?: allowed(connections, policy.secureOnly)

    /** Every connection is plain http and the policy refuses those. */
    fun blockedBySecureOnly(connections: List<PlexConnection>, policy: ConnectionPolicy): Boolean =
        policy.secureOnly && connections.isNotEmpty() && connections.none { it.secure }

    /**
     * [server] under [policy] (candidates recomputed from its connections; the address in use kept when it
     * is still a candidate), or null when it has nothing the policy allows.
     */
    fun apply(server: PlexServer, policy: ConnectionPolicy): PlexServer? {
        if (server.connections.isEmpty()) return server
        val list = candidates(server.clientIdentifier, server.connections, policy)
        if (list.isEmpty()) return null
        val uris = list.map { it.uri }
        val base = server.baseUrl.takeIf { it in uris } ?: uris.first()
        return server.copy(baseUrl = base, candidates = uris)
    }

    /** "Local · 192.168.1.20:32400", "Remote · 203.0.113.7:32400", "Plex Relay". */
    fun label(c: PlexConnection): String {
        if (c.relay) return "Plex Relay"
        val where = if (c.local) "Local" else "Remote"
        val host = c.address.ifBlank { hostOf(c.uri) }
        val shown = if (c.ipv6 || host.contains(':')) "[$host]" else host
        val port = c.port ?: portOf(c.uri)
        return "$where · " + (port?.let { "$shown:$it" } ?: shown)
    }

    /** The second line: encryption, and what a relay costs. */
    fun detail(c: PlexConnection): String {
        val security = if (c.secure) "Secure (https)" else "Not encrypted (http) · your Plex token is sent in the clear"
        return if (c.relay) "$security · through Plex, limited speed" else security
    }

    /** The connection of [connections] whose uri is [uri], for labelling the one in use. */
    fun find(connections: List<PlexConnection>, uri: String?): PlexConnection? =
        uri?.let { u -> connections.firstOrNull { it.uri.equals(u.trimEnd('/'), ignoreCase = true) } }

    private fun authority(uri: String): String = uri.substringAfter("://").substringBefore('/')

    private fun hostOf(uri: String): String = authority(uri).let { a -> if (a.contains(':')) a.substringBeforeLast(':') else a }

    private fun portOf(uri: String): Int? = authority(uri).substringAfterLast(':', "").toIntOrNull()

    /**
     * Picks a winner as parallel probes come back: a candidate wins once it answered and every better-ranked
     * candidate has failed — so a fast http or relay reply waits for https / direct ones still in flight.
     * [finish] (deadline reached) gives the best that answered so far.
     */
    class Race(candidates: List<Pair<String, Int>>) {
        private val rankOf = candidates.associate { it }
        private val pending = candidates.map { it.first }.toMutableSet()
        private val answered = mutableListOf<String>()

        /** Record [uri]'s probe; returns the winner when one is decided. */
        fun result(uri: String, ok: Boolean): String? {
            pending.remove(uri)
            if (ok) answered.add(uri)
            val best = best() ?: return null
            val bestRank = rankOf.getValue(best)
            return best.takeIf { pending.none { rankOf.getValue(it) < bestRank } }
        }

        /** The best candidate that answered, or null. */
        fun finish(): String? = best()

        private fun best(): String? = answered.minByOrNull { rankOf.getValue(it) }
    }
}
