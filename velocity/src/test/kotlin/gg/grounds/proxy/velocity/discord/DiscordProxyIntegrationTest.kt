package gg.grounds.proxy.velocity.discord

import com.velocitypowered.api.proxy.ProxyServer
import gg.grounds.i18n.Translations
import gg.grounds.presentation.VelocitySystemMessages
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DiscordProxyIntegrationTest {
    private val proxy =
        Proxy.newProxyInstance(
            ProxyServer::class.java.classLoader,
            arrayOf(ProxyServer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAllPlayers" -> emptyList<Any>()
                else -> null
            }
        } as ProxyServer
    private val messages =
        Translations.forBundleWithSystemRenderer(
            "gg.grounds.proxy.messages",
            javaClass.classLoader,
            systemRenderer = VelocitySystemMessages.renderer,
        )

    @Test
    fun `optional hint subscription failure preserves an owned closeable integration`() {
        val poller = Executors.newSingleThreadScheduledExecutor()
        val api = IdleApi()
        try {
            val integration =
                assertDoesNotThrow<DiscordProxyIntegration> {
                    DiscordProxyIntegration(
                        proxy,
                        messages,
                        DiscordHintBus { _, _ -> throw IllegalStateException("invalid subject") },
                        api,
                        "invalid.subject",
                        poller,
                    )
                }
            integration.close()
            assertTrue(api.closed)
            assertTrue(poller.isShutdown)
        } finally {
            poller.shutdownNow()
        }
    }

    @Test
    fun `unsubscribe failure cannot skip poller and http cleanup`() {
        val poller = Executors.newSingleThreadScheduledExecutor()
        val api = IdleApi()
        try {
            val integration =
                DiscordProxyIntegration(
                    proxy,
                    messages,
                    DiscordHintBus { _, _ ->
                        AutoCloseable { throw IllegalStateException("disconnected") }
                    },
                    api,
                    "hints",
                    poller,
                )
            assertDoesNotThrow { integration.close() }
            assertTrue(api.closed)
            assertTrue(poller.isShutdown)
        } finally {
            poller.shutdownNow()
        }
    }

    private class IdleApi : DiscordProxyApi {
        var closed = false

        override fun connection(player: UUID): DiscordAccountView = error("unused")

        override fun current(player: UUID): DiscordLinkRequest? = error("unused")

        override fun request(player: UUID, request: UUID): DiscordLinkRequest = error("unused")

        override fun start(player: UUID): DiscordLinkChallenge = error("unused")

        override fun accept(player: UUID, code: String): DiscordLinkRequest = error("unused")

        override fun confirm(player: UUID, request: UUID): DiscordAccountView = error("unused")

        override fun cancel(player: UUID, request: UUID) {
            error("unused")
        }

        override fun close() {
            closed = true
        }
    }
}
