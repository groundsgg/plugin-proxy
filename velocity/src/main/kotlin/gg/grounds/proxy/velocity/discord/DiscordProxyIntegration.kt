package gg.grounds.proxy.velocity.discord

import com.google.gson.JsonParser
import com.velocitypowered.api.proxy.ProxyServer
import gg.grounds.i18n.Translations
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent

fun interface DiscordHintBus {
    fun subscribe(subject: String, handler: (String) -> Unit): AutoCloseable
}

/** Each proxy observes only its current players. Switching proxies resumes shared API state. */
class DiscordProxyIntegration(
    private val proxy: ProxyServer,
    private val messages: Translations,
    private val hints: DiscordHintBus,
    private val api: DiscordProxyApi,
    subject: String?,
    private val poller: java.util.concurrent.ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("discord-account-poll").factory()
        ),
    private val hintFailure: (String) -> Unit = {},
) : AutoCloseable {
    private val workers =
        ThreadPoolExecutor(
            4,
            4,
            0,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(128),
            Thread.ofPlatform().name("discord-account-", 0).factory(),
            ThreadPoolExecutor.AbortPolicy(),
        )
    val controller = DiscordLinkController(api, ::viewer, workers)
    private var subscription: AutoCloseable? = null

    init {
        poller.scheduleWithFixedDelay({ runCatching { controller.poll() } }, 3, 3, TimeUnit.SECONDS)
        try {
            if (!subject.isNullOrBlank())
                subscription =
                    hints.subscribe(subject) { body ->
                        if (body.length <= 4096)
                            runCatching {
                                val hint = JsonParser.parseString(body).asJsonObject
                                if (
                                    hint["kind"]?.asString == "link_request" &&
                                        hint["playerId"]?.isJsonPrimitive == true
                                ) {
                                    controller.hint(
                                        UUID.fromString(hint["playerId"].asString),
                                        UUID.fromString(hint["requestId"].asString),
                                    )
                                }
                            }
                    }
        } catch (error: Exception) {
            hintFailure("subscription_failed")
        }
        proxy.allPlayers.forEach { controller.resume(it.uniqueId) }
    }

    private fun viewer(id: UUID): DiscordViewer? {
        val player = proxy.getPlayer(id).orElse(null)?.takeIf { it.isActive } ?: return null
        return object : DiscordViewer {
            override val name = player.username

            override fun send(reply: DiscordReply) {
                // A network request can outlive a session or proxy switch. Resolve the local
                // audience again, and let the current proxy resume from persistent API state.
                if (proxy.getPlayer(id).orElse(null) !== player || !player.isActive) return
                val values = reply.arguments.map { it.key to it.value as Any }.toTypedArray()
                var rendered = messages.render(reply.key, player, *values)
                if (reply.copy != null)
                    rendered = rendered.clickEvent(ClickEvent.copyToClipboard(reply.copy))
                else if (reply.command != null)
                    rendered = rendered.clickEvent(ClickEvent.runCommand(reply.command))
                else if (reply.url != null)
                    rendered = rendered.clickEvent(ClickEvent.openUrl(reply.url))
                reply.hint?.let {
                    rendered = rendered.hoverEvent(HoverEvent.showText(messages.render(it, player)))
                }
                messages.sendRendered(player, reply.key, rendered)
            }
        }
    }

    override fun close() {
        try {
            subscription?.close()
        } catch (error: Exception) {
            hintFailure("unsubscribe_failed")
        }
        poller.shutdownNow()
        workers.shutdownNow()
        api.close()
    }
}
