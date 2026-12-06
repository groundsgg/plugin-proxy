package gg.grounds.proxy.velocity

import com.velocitypowered.api.proxy.ProxyServer
import gg.grounds.proxy.api.NetworkPlayerCounts
import gg.grounds.proxy.api.NetworkProxyCounts
import gg.grounds.proxy.api.PlayerMessageRenderers
import gg.grounds.proxy.api.PlayerPresence
import gg.grounds.proxy.api.PlayerSessionQuery
import gg.grounds.proxy.api.PlayerSessionTransfer
import gg.grounds.proxy.api.ProxyService
import gg.grounds.proxy.api.ProxyServiceRegistry
import gg.grounds.proxy.api.ResolvedPlayerSessionQuery
import gg.grounds.proxy.api.ResolvedPlayerTarget
import gg.grounds.proxy.api.ResolvedSystemMessageService
import gg.grounds.proxy.velocity.handler.NatsHandler
import java.util.UUID
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer

/**
 * [ProxyService.getNetworkPlayerCounts]: the broadcast's counts when [countsFromNats] and a fresh
 * one carries them, else the network query. Null only when neither can answer.
 */
internal fun networkPlayerCounts(
    countsFromNats: Boolean,
    broadcast: () -> NetworkPlayerCounts?,
    query: () -> NetworkPlayerCounts?,
): NetworkPlayerCounts? = (if (countsFromNats) broadcast() else null) ?: query()

class ProxyServiceImpl(
    private val natsHandler: NatsHandler,
    private val proxy: ProxyServer,
    private val suggestionCache: SuggestionCache = SuggestionCache(),
    /**
     * The per-server counts from the latest `proxy.player-counts` broadcast, or null when there is
     * no fresh one that carries them.
     */
    private val broadcastCounts: () -> NetworkPlayerCounts? = { null },
    /** `PROXY_COUNTS_FROM_NATS`: answer [getNetworkPlayerCounts] from [broadcastCounts]. */
    private val countsFromNats: Boolean = false,
) : ResolvedSystemMessageService, AutoCloseable {
    private val resolvedDelivery =
        ResolvedSystemDelivery(
            System.getenv("PROXY_ID")?.trim().orEmpty(),
            { id -> proxy.getPlayer(id).orElse(null) },
            { recipient ->
                (sessionQuery() as? ResolvedPlayerSessionQuery)?.currentSessionId(recipient)
            },
            natsHandler::tryPublish,
        )

    override fun submitSystemMessage(target: ResolvedPlayerTarget, message: Component) =
        resolvedDelivery.submit(target, message)

    internal fun receiveResolvedSystemMessage(raw: String) = resolvedDelivery.receive(raw)

    override fun close() = resolvedDelivery.close()

    private fun sessionQuery(): PlayerSessionQuery? =
        ProxyServiceRegistry.get(PlayerSessionQuery::class.java)

    /**
     * Local players are free — they are already in memory. The network-wide half is the expensive
     * one, so it is only asked once the player has typed enough to narrow it down, and the answer
     * is cached briefly: Velocity fires tab-complete on every keystroke.
     */
    override fun suggestPlayerNames(prefix: String, limit: Int): Collection<String> {
        val local =
            proxy.allPlayers
                .map { it.username }
                .filter { it.startsWith(prefix, ignoreCase = true) }
                .sorted()
        if (local.size >= limit) return local.take(limit)

        val remote =
            if (prefix.length >= MIN_REMOTE_PREFIX) {
                suggestionCache.get(prefix) {
                    sessionQuery()?.suggestNames(prefix, limit) ?: emptyList()
                }
            } else {
                emptyList()
            }
        return SuggestionCache.merge(local, remote, limit)
    }

    override fun resolvePlayerId(name: String): UUID? {
        return proxy.getPlayer(name).orElse(null)?.uniqueId
            ?: sessionQuery()?.resolveByName(name)?.playerId
    }

    override fun resolvePlayerName(playerId: UUID): String? {
        return proxy.getPlayer(playerId).orElse(null)?.username
            ?: sessionQuery()?.getSession(playerId)?.name
    }

    override fun isOnline(playerId: UUID): Boolean {
        return proxy.getPlayer(playerId).isPresent || sessionQuery()?.getSession(playerId) != null
    }

    override fun getPresence(playerId: UUID): PlayerPresence? {
        val local = proxy.getPlayer(playerId).orElse(null)
        if (local != null) {
            val serverName = local.currentServer.orElse(null)?.serverInfo?.name ?: ""
            return PlayerPresence(
                proxyId = System.getenv("PROXY_ID") ?: "",
                server = serverName,
                joinedAt = 0,
            )
        }
        val session = sessionQuery()?.getSession(playerId) ?: return null
        return PlayerPresence(
            proxyId = session.proxyId ?: "",
            server = session.server ?: "",
            joinedAt = session.connectedAt,
        )
    }

    /**
     * With [countsFromNats], served from memory: the broadcast arrives every few seconds, while a
     * lobby asks for these on the Velocity event thread on every spawn. Without a fresh broadcast
     * that carries per-server counts (an older service-player, a quiet subscription) the network is
     * asked, as without the flag.
     */
    override fun getNetworkPlayerCounts(): NetworkPlayerCounts? =
        networkPlayerCounts(countsFromNats, broadcastCounts) {
            sessionQuery()?.countPlayersByServer()
        }

    override fun sendToPlayer(targetId: UUID, message: Component) {
        val local = proxy.getPlayer(targetId).orElse(null)
        if (local != null) {
            local.sendMessage(PlayerMessageRenderers.renderOrOriginal(targetId, message))
        } else {
            val json = GsonComponentSerializer.gson().serialize(message)
            publishToHolder(CrossProxyMessage.SYSTEM, targetId, json)
        }
    }

    /**
     * Publishes to the proxy that holds [targetId], or drops the message if nobody does.
     *
     * Dropping is the honest outcome: the old per-player subject let a proxy publish into the void
     * and call it sent. Here the absence of a session is the same answer, reached before the write
     * instead of after it.
     */
    private fun publishToHolder(prefix: String, targetId: UUID, payload: String): Boolean {
        val holder = getPresence(targetId)?.proxyId?.takeIf { it.isNotBlank() } ?: return false
        natsHandler.publish(
            CrossProxyMessage.subjectFor(prefix, holder),
            CrossProxyMessage.encode(targetId, payload),
        )
        return true
    }

    override fun getNetworkProxyCounts(): NetworkProxyCounts? =
        sessionQuery()?.countPlayersByProxy()

    override fun transferToHost(playerId: UUID, host: String, port: Int): Boolean {
        val local = proxy.getPlayer(playerId).orElse(null)
        if (local != null) {
            // The client reconnects to the new address on its own and keeps its session. Nothing
            // to await: the connection this call is running on is the one about to go away.
            return ProxyServiceRegistry.get(PlayerSessionTransfer::class.java)
                ?.transferToHost(playerId, host, port) ?: false
        }
        // Not here — but possibly on another proxy. Publishing is not proof of delivery; false is
        // reserved for "nobody anywhere has them", which the session lookup can actually answer.
        return publishToHolder(CrossProxyMessage.HOST_TRANSFER, playerId, "$host:$port")
    }

    override fun drainToHost(host: String, port: Int): Int {
        // Snapshot first: transferring mutates allPlayers while we walk it.
        val players = proxy.allPlayers.toList()
        val transfer = ProxyServiceRegistry.get(PlayerSessionTransfer::class.java) ?: return 0
        return players.count { transfer.transferToHost(it.uniqueId, host, port) }
    }

    override fun transferPlayer(playerId: UUID, serverName: String) {
        val local = proxy.getPlayer(playerId).orElse(null)
        if (local != null) {
            val server = proxy.getServer(serverName).orElse(null) ?: return
            local.createConnectionRequest(server).fireAndForget()
        } else {
            publishToHolder(CrossProxyMessage.TRANSFER, playerId, serverName)
        }
    }

    companion object {
        /** One letter matches most of the network; make the player narrow it down first. */
        const val MIN_REMOTE_PREFIX = 2
    }
}
