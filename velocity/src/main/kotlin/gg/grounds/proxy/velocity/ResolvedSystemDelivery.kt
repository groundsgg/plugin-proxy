package gg.grounds.proxy.velocity

import com.velocitypowered.api.proxy.Player
import gg.grounds.proxy.api.PlayerMessageRenderers
import gg.grounds.proxy.api.ResolvedPlayerTarget
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer

internal class ResolvedSystemDelivery
@JvmOverloads
constructor(
    private val proxyId: String,
    private val player: (UUID) -> Player?,
    private val currentSession: (Player) -> UUID?,
    private val publish: (String, String) -> Boolean,
    completionThreads: ThreadFactory =
        Thread.ofPlatform()
            .daemon()
            .inheritInheritableThreadLocals(false)
            .name("grounds-system-result")
            .factory(),
) : AutoCloseable {
    private val admission = Any()
    private val submissions = mutableSetOf<Submission>()
    // With no queue, every accepted result waiter owns an idle or successfully started native
    // thread. Synchronous consumer continuations retain that worker until they return.
    private val completions =
        ThreadPoolExecutor(
            0,
            1 + MAX_WAITING,
            30,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            completionThreads,
        )
    private val deadlines =
        ScheduledThreadPoolExecutor(
                1,
                Thread.ofPlatform().daemon().name("grounds-system-deadline").factory(),
            )
            .apply { removeOnCancelPolicy = true }
    private val worker =
        ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_WAITING),
            Thread.ofPlatform().daemon().name("grounds-resolved-system").factory(),
        )

    fun submit(target: ResolvedPlayerTarget, message: Component): CompletionStage<Boolean> {
        val delivery = Submission(target, message, System.nanoTime() + BUDGET.toNanos())
        synchronized(admission) {
            if (worker.isShutdown || !tryStart { completions.execute(delivery::publishResult) })
                return CompletableFuture.completedFuture(false)
            submissions.add(delivery)
            val dispatched = tryStart {
                // Starting the timer before enqueuing avoids an orphaned timeout on native start
                // failure.
                deadlines.prestartCoreThread()
                delivery.timer =
                    deadlines.schedule(
                        { delivery.finish(false) },
                        delivery.remaining(),
                        TimeUnit.NANOSECONDS,
                    )
                worker.execute(delivery)
            }
            if (!dispatched) {
                delivery.finish(false)
                return CompletableFuture.completedFuture(false)
            }
        }
        return delivery.answer
    }

    // Thread.start can fail at the native process limit while the JVM remains healthy.
    private inline fun tryStart(action: () -> Unit): Boolean =
        try {
            action()
            true
        } catch (_: OutOfMemoryError) {
            false
        } catch (_: RuntimeException) {
            false
        }

    private inner class Submission(
        val target: ResolvedPlayerTarget,
        val message: Component,
        val deadline: Long,
    ) : Runnable {
        val answer = CompletableFuture<Boolean>()
        private val decision = CompletableFuture<Boolean>()

        fun publishResult() {
            answer.complete(decision.join())
        }

        var timer: ScheduledFuture<*>? = null

        fun remaining() = deadline - System.nanoTime()

        fun live() =
            !worker.isShutdown && remaining() > 0 && !answer.isCancelled && !decision.isDone

        fun finish(result: Boolean) {
            val submitted =
                synchronized(admission) {
                    if (!submissions.remove(this)) return
                    worker.remove(this)
                    timer?.cancel(false)
                    result && live()
                }
            decision.complete(submitted)
        }

        override fun run() {
            try {
                val submitted =
                    when {
                        !synchronized(admission) { live() } ||
                            !PROXY_TOKEN.matches(target.proxyId) -> false
                        target.proxyId == proxyId ->
                            deliver(target.playerId, target.sessionId, ::live) { message }
                        else -> {
                            val json = GsonComponentSerializer.gson().serialize(message)
                            val packet = "$PREFIX${target.playerId}/${target.sessionId}\n$json"
                            live() &&
                                publish(
                                    CrossProxyMessage.subjectFor(
                                        CrossProxyMessage.SYSTEM,
                                        target.proxyId,
                                    ),
                                    packet,
                                )
                        }
                    }
                finish(submitted)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                finish(false)
            } catch (_: RuntimeException) {
                finish(false)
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

    private inline fun deliver(
        id: UUID,
        lease: UUID,
        live: () -> Boolean = { !worker.isShutdown },
        message: () -> Component,
    ): Boolean {
        val concrete = player(id) ?: return false
        if (currentSession(concrete) != lease || !live()) return false
        val original = message()
        if (!live()) return false
        val rendered = PlayerMessageRenderers.renderOrOriginal(id, original)
        if (currentSession(concrete) != lease || !live()) return false
        concrete.sendMessage(rendered)
        return true
    }

    override fun close() {
        val accepted =
            synchronized(admission) {
                worker.shutdownNow()
                completions.shutdown()
                deadlines.shutdown()
                submissions.toList()
            }
        accepted.forEach { it.finish(false) }
    }

    companion object {
        private const val MAX_WAITING = 128
        private val BUDGET = Duration.ofSeconds(3)
        private const val PREFIX = "session/"
        private val PROXY_TOKEN = Regex("""[^\s.*>]+(?:\.[^\s.*>]+)*""")
    }
}
