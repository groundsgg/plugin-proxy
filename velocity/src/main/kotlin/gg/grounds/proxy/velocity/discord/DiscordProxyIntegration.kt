package gg.grounds.proxy.velocity.discord

import com.google.gson.JsonParser
import com.velocitypowered.api.proxy.ProxyServer
import gg.grounds.i18n.Translations
import gg.grounds.proxy.velocity.handler.NatsHandler
import io.nats.client.Subscription
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent

/** Each proxy observes only its current players. Switching proxies resumes shared API state. */
class DiscordProxyIntegration(
    private val proxy: ProxyServer,
    private val messages: Translations,
    private val nats: NatsHandler,
    private val api: DiscordProxyApi,
    subject: String?,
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
    private val poller =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("discord-account-poll").factory()
        )
    val controller = DiscordLinkController(api, ::viewer, workers)
    private var subscription: Subscription? = null

    init {
        poller.scheduleWithFixedDelay({ runCatching { controller.poll() } }, 3, 3, TimeUnit.SECONDS)
        if (!subject.isNullOrBlank())
            subscription =
                nats.subscribe(subject) { body ->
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
        subscription?.let { nats.unsubscribe(it) }
        poller.shutdownNow()
        workers.shutdownNow()
        api.close()
    }
}
