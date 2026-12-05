package gg.grounds.proxy.velocity.discord

import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.proxy.Player
import gg.grounds.i18n.Translations

class DiscordCommand(
    private val controller: DiscordLinkController?,
    private val messages: Translations,
) : SimpleCommand {
    override fun execute(invocation: SimpleCommand.Invocation) {
        val player = invocation.source() as? Player
        if (player == null) {
            messages.send(invocation.source(), DiscordText.PLAYER_ONLY)
            return
        }
        val service = controller
        if (service == null) {
            messages.send(player, DiscordText.UNAVAILABLE)
            return
        }
        service.execute(player.uniqueId, invocation.arguments().toList())
    }

    override fun suggest(invocation: SimpleCommand.Invocation): List<String> =
        if (invocation.arguments().size > 1) emptyList()
        else
            listOf("link", "status").filter {
                it.startsWith(invocation.arguments().firstOrNull().orEmpty(), ignoreCase = true)
            }
}
