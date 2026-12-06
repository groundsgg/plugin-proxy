package gg.grounds.proxy.velocity.tab

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.velocitypowered.api.proxy.Player
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.Logger

/** Short-lived edition snapshots let Java proxies label Bedrock profiles connected elsewhere. */
internal class BedrockRoster(
    private val proxyId: String,
    private val connectedPlayers: () -> Collection<Player>,
    private val currentPlayer: (UUID) -> Player?,
    private val detect: (UUID) -> Boolean,
    private val publish: ((String) -> Boolean)?,
    private val logger: Logger,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val coalesceMillis: Long = 250,
    private val reconcileMillis: Long = 5_000,
    private val worker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("proxy-edition-roster").factory()
        ),
) {
    private class LocalConnection(val player: Player, val bedrock: Boolean)

    private data class Snapshot(
        val players: Map<UUID, Boolean>,
        val receivedAt: Long,
        val arrivalOrder: Long,
    )

    private val remote = ConcurrentHashMap<String, Snapshot>()
    private val arrivalOrder = AtomicLong()
    private val local = ConcurrentHashMap<UUID, LocalConnection>()
    private val dirty = AtomicBoolean()
    private val closing = AtomicBoolean()
    private val closed = CompletableFuture<Void>()
    private val startedAt = nowMillis()
    private var processedWindow = -1L
    private var reconciledWindow = -1L

    // The single worker owns enumeration, snapshot serialization and NATS publication. A dirty
    // window never enqueues more work, even if a publication holds the worker for several windows.
    private val maintenance =
        worker.scheduleAtFixedRate(::maintain, 0, coalesceMillis, TimeUnit.MILLISECONDS)

    fun joined(player: Player) {
        if (closing.get()) return
        val id = player.uniqueId
        val bedrock = detect(id)
        var changed = false
        local.compute(id) { _, member ->
            if (closing.get() || currentPlayer(id) !== player) return@compute member
            changed = member?.bedrock != bedrock
            if (member?.player === player && !changed) member else LocalConnection(player, bedrock)
        }
        if (changed) dirty.set(true)
    }

    fun left(player: Player) {
        var removed = false
        local.computeIfPresent(player.uniqueId) { _, member ->
            if (member.player !== player) return@computeIfPresent member
            removed = true
            null
        }
        if (removed) dirty.set(true)
    }

    private fun maintain() {
        val elapsed = nowMillis() - startedAt
        val window = elapsed / coalesceMillis
        if (closing.get() || window == processedWindow) return
        // The fixed-rate timer keeps its deadlines. Delayed ticks can catch up without sending
        // several snapshots in the same window.
        processedWindow = window
        try {
            val reconciliation = elapsed / reconcileMillis
            if (reconciliation != reconciledWindow) {
                refresh()
                reconciledWindow = reconciliation
                dirty.set(true)
            }
            // Claim the dirty bit before serializing. An update that races with the snapshot sets
            // it again, so the following window will always send the latest state.
            if (!closing.get() && dirty.getAndSet(false)) send(local)
        } catch (failure: RuntimeException) {
            dirty.set(true)
            logger.warn(
                "Failed to update edition roster (proxyId={}, reason={})",
                proxyId,
                failure.javaClass.simpleName,
            )
        }
    }

    private fun refresh() {
        connectedPlayers().forEach(::joined)
        local.forEach { (id, member) ->
            if (currentPlayer(id) !== member.player) local.remove(id, member)
        }
        expire()
    }

    fun close(): CompletableFuture<Void> {
        if (closing.compareAndSet(false, true)) {
            maintenance.cancel(false)
            worker.execute {
                try {
                    local.clear()
                    remote.clear()
                    if (send(emptyMap()) == false) warnShutdownPublication("nats_disconnected")
                } catch (failure: RuntimeException) {
                    warnShutdownPublication(failure.javaClass.simpleName)
                } finally {
                    closed.complete(null)
                }
            }
            worker.shutdown()
        }
        return closed
    }

    private fun warnShutdownPublication(reason: String) {
        logger.warn(
            "Failed to publish empty edition roster (proxyId={}, operation=shutdown, reason={})",
            proxyId,
            reason,
        )
    }

    fun isBedrock(id: UUID): Boolean {
        return classification(id) ?: false
    }

    fun classification(id: UUID): Boolean? {
        if (closing.get()) return null
        local[id]?.let {
            return it.bedrock
        }
        val now = nowMillis()
        val current =
            remote.values
                .filter { now - it.receivedAt < EXPIRY_MILLIS && id in it.players }
                .maxByOrNull { it.arrivalOrder }
        current?.players?.get(id)?.let {
            return it
        }
        // A UUID pattern is only a convention, not authenticated edition evidence. If no current
        // proxy snapshot can classify this profile, leave its display unchanged.
        return null
    }

    /**
     * The other proxies that sent a snapshot within [EXPIRY_MILLIS] — empty ones included, since
     * every proxy publishes on its timer whether or not anyone is on it.
     */
    fun remoteProxies(): Set<String> {
        if (closing.get()) return emptySet()
        val now = nowMillis()
        return remote.filterValues { now - it.receivedAt < EXPIRY_MILLIS }.keys
    }

    fun receive(raw: String) {
        if (closing.get() || raw.length > MAX_PAYLOAD) return
        val parsed =
            try {
                val root = JsonParser.parseString(raw)
                if (!root.isJsonObject) return
                val obj = root.asJsonObject
                if (obj.get("schemaVersion")?.asInt != 1) return
                val owner =
                    obj.get("proxy")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString ?: return
                if (owner == proxyId || !owner.matches(PROXY_ID)) return
                val entries = obj.get("players")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
                if (entries.size() > MAX_PLAYERS) return
                val players =
                    entries.entrySet().associate { (key, value) ->
                        val id = UUID.fromString(key)
                        if (
                            id.toString() != key ||
                                !value.isJsonPrimitive ||
                                !value.asJsonPrimitive.isBoolean
                        )
                            return
                        id to value.asBoolean
                    }
                owner to Snapshot(players, nowMillis(), arrivalOrder.incrementAndGet())
            } catch (_: RuntimeException) {
                return
            }
        if (closing.get()) return
        expire()
        if (!remote.containsKey(parsed.first) && remote.size >= MAX_PROXIES) return
        remote[parsed.first] = parsed.second
    }

    /**
     * Returns null when no snapshot is eligible for publication, or the publisher's attempt status.
     */
    private fun send(players: Map<UUID, LocalConnection>): Boolean? {
        val publisher = publish ?: return null
        if (!proxyId.matches(PROXY_ID) || players.size > MAX_PLAYERS) return null
        val entries = JsonObject()
        for ((id, member) in players) {
            if (entries.size() >= MAX_PLAYERS) return null
            entries.addProperty(id.toString(), member.bedrock)
        }
        val root = JsonObject()
        root.addProperty("schemaVersion", 1)
        root.addProperty("proxy", proxyId)
        root.add("players", entries)
        return publisher(root.toString())
    }

    private fun expire() {
        val now = nowMillis()
        remote.entries.removeIf { now - it.value.receivedAt >= EXPIRY_MILLIS }
    }

    companion object {
        const val EXPIRY_MILLIS = 30_000L
        private const val MAX_PAYLOAD = 512 * 1024
        private const val MAX_PLAYERS = 10_000
        private const val MAX_PROXIES = 256
        private val PROXY_ID = Regex("[A-Za-z0-9_-]{1,128}")

        fun subject(environment: String?): String? =
            environment?.trim()?.takeIf { it.matches(PROXY_ID) }?.let { "proxy.platform.$it" }
    }
}
