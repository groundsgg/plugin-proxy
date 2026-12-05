package gg.grounds.proxy.velocity.discord

import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DiscordLinkControllerTest {
    private val player = UUID.randomUUID()
    private val id = UUID.randomUUID()
    private val api = SharedAccount()
    private val first = mutableMapOf<UUID, Viewer>()
    private val second = mutableMapOf<UUID, Viewer>()

    private fun controller(viewers: Map<UUID, Viewer>) =
        DiscordLinkController(api, { viewers[it] }, Executor { it.run() })

    @Test
    fun `confirmation survives proxy change and only the players current proxy answers`() {
        val a = controller(first)
        val b = controller(second)
        first[player] = Viewer()
        a.execute(player, listOf("link"))
        assertEquals(DiscordText.CODE, first[player]!!.replies.first().key)
        first.clear()
        second[player] = Viewer()
        api.pending =
            api.pending!!.copy(
                status = "AWAITING_CONFIRMATION",
                discordId = "123456789012345678",
                discordName = "lukas.discord",
            )
        a.poll()
        b.resume(player)
        assertEquals(
            DiscordText.CONFIRM,
            second[player]!!.replies.last { it.key != DiscordText.CANCEL }.key,
        )
        assertEquals(
            "lukas.discord",
            second[player]!!.replies.last { it.key == DiscordText.CONFIRM }.arguments["discord"],
        )
        b.execute(player, listOf("confirm", id.toString()))
        assertTrue(second[player]!!.replies.any { it.key == DiscordText.CONNECTED })
        assertEquals(player, api.confirmingPlayer)
    }

    @Test
    fun `lost hints are recovered by polling without repeated confirmation prompts`() {
        first[player] = Viewer()
        val controller = controller(first)
        controller.execute(player, listOf("link"))
        api.pending =
            api.pending!!.copy(
                status = "AWAITING_CONFIRMATION",
                discordId = "123456789012345678",
                discordName = "lukas.discord",
            )
        controller.poll()
        controller.poll()
        assertEquals(1, first[player]!!.replies.count { it.key == DiscordText.CONFIRM })
    }

    @Test
    fun `a discord code requires original discord confirmation and failures never announce success`() {
        first[player] = Viewer()
        val controller = controller(first)
        api.pending =
            DiscordLinkRequest(
                id,
                "DISCORD",
                "AWAITING_CONFIRMATION",
                Instant.now().plusSeconds(300),
                "123456789012345678",
                "lukas.discord",
            )
        controller.execute(player, listOf("link", "ABC123"))
        assertEquals(DiscordText.CONFIRM_DISCORD, first[player]!!.replies.last().key)
        api.failConfirm = true
        controller.execute(player, listOf("confirm", id.toString()))
        assertEquals(DiscordText.UNAVAILABLE, first[player]!!.replies.last().key)
        assertFalse(first[player]!!.replies.any { it.key == DiscordText.CONNECTED })
    }

    private class Viewer : DiscordViewer {
        override val name = "Lukas"
        val replies = mutableListOf<DiscordReply>()

        override fun send(reply: DiscordReply) {
            replies += reply
        }
    }

    private inner class SharedAccount : DiscordProxyApi {
        var pending: DiscordLinkRequest? = null
        var confirmingPlayer: UUID? = null
        var failConfirm = false

        override fun connection(player: UUID) = DiscordAccountView(null, null, null, false)

        override fun current(player: UUID) = pending

        override fun request(player: UUID, request: UUID) = pending!!

        override fun start(player: UUID): DiscordLinkChallenge {
            pending =
                DiscordLinkRequest(
                    id,
                    "MINECRAFT",
                    "WAITING",
                    Instant.now().plusSeconds(300),
                    null,
                    null,
                )
            return DiscordLinkChallenge(id, "CODE123456", pending!!.expiresAt)
        }

        override fun accept(player: UUID, code: String) = pending!!

        override fun confirm(player: UUID, request: UUID): DiscordAccountView {
            if (failConfirm) throw DiscordApiFailure("account_unavailable")
            confirmingPlayer = player
            pending = pending!!.copy(status = "CONNECTED")
            return DiscordAccountView(pending!!.discordId, pending!!.discordName, "PENDING", false)
        }

        override fun cancel(player: UUID, request: UUID) {
            pending = null
        }

        override fun close() {}
    }
}
