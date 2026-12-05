package gg.grounds.proxy.velocity.discord

import gg.grounds.i18n.SystemCategory
import gg.grounds.i18n.SystemLevel
import gg.grounds.i18n.SystemMessageKey

enum class DiscordText(
    override val id: String,
    override val level: SystemLevel = SystemLevel.INFO,
) : SystemMessageKey {
    ACCOUNT_REQUIRED("discord.account-required", SystemLevel.ERROR),
    SERVER("discord.server"),
    PLAYER_ONLY("discord.player-only", SystemLevel.ERROR),
    USAGE("discord.usage"),
    LINK("discord.link"),
    CODE("discord.code"),
    COPY_HINT("discord.copy-hint"),
    RESUME("discord.resume"),
    WAITING("discord.waiting"),
    CONFIRM("discord.confirm"),
    CONFIRM_HINT("discord.confirm-hint"),
    CONFIRM_HUB("discord.confirm-hub"),
    CONFIRM_DISCORD("discord.confirm-discord"),
    CANCEL("discord.cancel"),
    CANCEL_HINT("discord.cancel-hint"),
    CANCELLED("discord.cancelled"),
    EXPIRED("discord.expired", SystemLevel.ERROR),
    CONNECTED("discord.connected"),
    NOT_LINKED("discord.not-linked"),
    ROLES_CURRENT("discord.roles-current"),
    ROLES_PENDING("discord.roles-pending"),
    ROLES_DELAYED("discord.roles-delayed"),
    ROLES_MEMBERSHIP("discord.roles-membership"),
    CLEANUP("discord.cleanup"),
    INVALID_CODE("discord.invalid-code", SystemLevel.ERROR),
    CONFLICT("discord.conflict", SystemLevel.ERROR),
    RATE_LIMITED("discord.rate-limited", SystemLevel.ERROR),
    BUSY("discord.busy", SystemLevel.ERROR),
    UNAVAILABLE("discord.unavailable", SystemLevel.ERROR);

    override val category = SystemCategory.GENERAL
}

data class DiscordReply(
    val key: DiscordText,
    val arguments: Map<String, String> = emptyMap(),
    val command: String? = null,
    val copy: String? = null,
    val hint: DiscordText? = null,
    val url: String? = null,
)

interface DiscordViewer {
    val name: String

    fun send(reply: DiscordReply)
}
