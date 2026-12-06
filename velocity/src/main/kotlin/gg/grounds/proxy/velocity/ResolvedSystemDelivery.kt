package gg.grounds.proxy.velocity

import com.velocitypowered.api.proxy.Player
import gg.grounds.proxy.api.PlayerMessageRenderers
import gg.grounds.proxy.api.ResolvedPlayerTarget
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer

internal class ResolvedSystemDelivery(
    private val proxyId: String,
    private val player: (UUID) -> Player?,
    private val currentSession: (Player) -> UUID?,
    private val publish: (String, String) -> Boolean,
) : AutoCloseable {
    private val worker =
        ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(128),
            Thread.ofPlatform().daemon().name("grounds-resolved-system").factory(),
        )

    fun submit(target: ResolvedPlayerTarget, message: Component): CompletionStage<Boolean> {
        val delivery = Submission(target, message)
        try {
            worker.execute(delivery)
        } catch (_: RejectedExecutionException) {
            delivery.answer.complete(false)
        }
        return delivery.answer
    }

    private inner class Submission(val target: ResolvedPlayerTarget, val message: Component) :
        Runnable {
        val answer = CompletableFuture<Boolean>()

        override fun run() {
            try {
                val submitted =
                    when {
                        worker.isShutdown || !PROXY_TOKEN.matches(target.proxyId) -> false
                        target.proxyId == proxyId ->
                            deliver(target.playerId, target.sessionId) { message }
                        else -> {
                            val json = GsonComponentSerializer.gson().serialize(message)
                            val packet = "$PREFIX${target.playerId}/${target.sessionId}\n$json"
                            publish(
                                CrossProxyMessage.subjectFor(
                                    CrossProxyMessage.SYSTEM,
                                    target.proxyId,
                                ),
                                packet,
                            )
                        }
                    }
                answer.complete(submitted)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                answer.complete(false)
            } catch (_: RuntimeException) {
                answer.complete(false)
            }
        }
    }

    /** True consumes the new wire format even if the concrete recipient has moved. */
    fun receive(raw: String): Boolean {
        if (!raw.startsWith(PREFIX)) return false
        val newline = raw.indexOf('\n')
        if (newline != PREFIX.length + 36 + 1 + 36 || raw[PREFIX.length + 36] != '/') return true
        val id = uuid(raw.substring(PREFIX.length, PREFIX.length + 36)) ?: return true
        val lease = uuid(raw.substring(PREFIX.length + 37, newline)) ?: return true
        deliver(id, lease) {
            GsonComponentSerializer.gson().deserialize(raw.substring(newline + 1))
        }
        return true
    }

    private fun uuid(value: String) =
        runCatching { UUID.fromString(value) }
            .getOrNull()
            ?.takeIf { it.toString().equals(value, ignoreCase = true) }

    private inline fun deliver(id: UUID, lease: UUID, message: () -> Component): Boolean {
        val concrete = player(id) ?: return false
        if (currentSession(concrete) != lease) return false
        val rendered = PlayerMessageRenderers.renderOrOriginal(id, message())
        if (currentSession(concrete) != lease) return false
        concrete.sendMessage(rendered)
        return true
    }

    override fun close() {
        worker.shutdownNow().forEach { (it as Submission).answer.complete(false) }
    }

    companion object {
        private const val PREFIX = "session/"
        private val PROXY_TOKEN = Regex("""[^\s.*>]+(?:\.[^\s.*>]+)*""")
    }
}
