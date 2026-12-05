package gg.grounds.proxy.velocity.discord

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** Session-local observation only. Ownership, requests and rate limits live in service-account. */
class DiscordLinkController(
    private val api: DiscordProxyApi,
    private val viewer: (UUID) -> DiscordViewer?,
    private val executor: Executor,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) {
    private data class Watch(val id: UUID, val status: String)

    private val watches = ConcurrentHashMap<UUID, Watch>()
    private val discoveries = ConcurrentHashMap<UUID, java.time.Instant>()
    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()

    fun execute(player: UUID, arguments: List<String>) =
        submit(player, false) {
            when (arguments.firstOrNull()?.lowercase()) {
                null,
                "status" -> status(player)
                "link" -> {
                    if (arguments.size == 2) show(player, api.accept(player, arguments[1]))
                    else if (arguments.size == 1) {
                        val connection = api.connection(player)
                        if (connection.discordId != null) connected(player, connection)
                        else {
                            val current = api.current(player)
                            if (current != null) show(player, current)
                            else {
                                val challenge = api.start(player)
                                watches[player] = Watch(challenge.id, "WAITING")
                                send(
                                    player,
                                    DiscordReply(
                                        DiscordText.CODE,
                                        mapOf("code" to challenge.code),
                                        copy = challenge.code,
                                        hint = DiscordText.COPY_HINT,
                                    ),
                                )
                                send(
                                    player,
                                    DiscordReply(
                                        DiscordText.SERVER,
                                        url = "https://grounds.gg/discord",
                                    ),
                                )
                                cancelAction(player, challenge.id)
                            }
                        }
                    } else send(player, DiscordReply(DiscordText.USAGE))
                }
                "confirm" -> {
                    val id =
                        arguments.getOrNull(1)?.let {
                            runCatching { UUID.fromString(it) }.getOrNull()
                        }
                    if (arguments.size != 2 || id == null)
                        send(player, DiscordReply(DiscordText.USAGE))
                    else {
                        val link = api.confirm(player, id)
                        forget(player, id)
                        connected(player, link)
                    }
                }
                "cancel" -> {
                    val id =
                        arguments.getOrNull(1)?.let {
                            runCatching { UUID.fromString(it) }.getOrNull()
                        }
                    if (arguments.size != 2 || id == null)
                        send(player, DiscordReply(DiscordText.USAGE))
                    else {
                        api.cancel(player, id)
                        forget(player, id)
                        send(player, DiscordReply(DiscordText.CANCELLED))
                    }
                }
                else -> send(player, DiscordReply(DiscordText.USAGE))
            }
        }

    fun resume(player: UUID) {
        discoveries[player] = clock.instant()
        discover(player)
    }

    private fun discover(player: UUID) {
        val due = discoveries[player] ?: return
        if (due.isAfter(clock.instant())) return
        if (viewer(player) == null) {
            discoveries.remove(player, due)
            return
        }
        val next = clock.instant().plusSeconds(30)
        if (!discoveries.replace(player, due, next)) return
        submit(player, true) {
            val current = api.current(player)
            if (current != null && watches[player] != Watch(current.id, current.status))
                show(player, current)
            discoveries.remove(player, next)
        }
    }

    fun poll() {
        discoveries.keys.forEach(::discover)
        watches.forEach { (player, watch) -> check(player, watch) }
    }

    private fun forget(player: UUID, id: UUID) {
        watches.computeIfPresent(player) { _, watch -> if (watch.id == id) null else watch }
    }

    fun hint(player: UUID, request: UUID) {
        watches[player]?.takeIf { it.id == request }?.let { check(player, it) }
    }

    private fun check(player: UUID, watch: Watch) {
        if (viewer(player) == null) {
            watches.remove(player, watch)
            return
        }
        submit(player, true) {
            val current = api.request(player, watch.id)
            if (current.status != watch.status) show(player, current)
        }
    }

    private fun status(player: UUID) {
        val link = api.connection(player)
        if (link.discordId != null) {
            connected(player, link)
            return
        }
        if (link.cleanupPending) send(player, DiscordReply(DiscordText.CLEANUP))
        val current = api.current(player)
        if (current != null) show(player, current)
        else
            send(
                player,
                DiscordReply(
                    DiscordText.NOT_LINKED,
                    command = "/discord link",
                    hint = DiscordText.LINK,
                ),
            )
    }

    private fun show(player: UUID, request: DiscordLinkRequest) {
        if (request.status == "CONNECTED") {
            val current = api.connection(player)
            forget(player, request.id)
            if (current.discordId != null) connected(player, current)
            else {
                if (current.cleanupPending) send(player, DiscordReply(DiscordText.CLEANUP))
                send(
                    player,
                    DiscordReply(
                        DiscordText.NOT_LINKED,
                        command = "/discord link",
                        hint = DiscordText.LINK,
                    ),
                )
            }
            return
        }
        watches[player] = Watch(request.id, request.status)
        when (request.status) {
            "WAITING" -> {
                send(player, DiscordReply(DiscordText.RESUME))
                if (request.origin != "DISCORD") cancelAction(player, request.id)
            }
            "AWAITING_CONFIRMATION" ->
                when (request.origin) {
                    "MINECRAFT" -> {
                        send(
                            player,
                            DiscordReply(
                                DiscordText.CONFIRM,
                                mapOf(
                                    "player" to viewer(player)?.name.orEmpty(),
                                    "discord" to
                                        (request.discordName ?: request.discordId.orEmpty()),
                                ),
                                command = "/discord confirm ${request.id}",
                                hint = DiscordText.CONFIRM_HINT,
                            ),
                        )
                        cancelAction(player, request.id)
                    }
                    "DISCORD" -> send(player, DiscordReply(DiscordText.CONFIRM_DISCORD))
                    else -> send(player, DiscordReply(DiscordText.CONFIRM_HUB))
                }
            "CONNECTED" -> {
                watches.remove(player)
                send(
                    player,
                    DiscordReply(
                        DiscordText.CONNECTED,
                        mapOf("discord" to (request.discordName ?: request.discordId.orEmpty())),
                    ),
                )
            }
            "EXPIRED" -> {
                watches.remove(player)
                send(player, DiscordReply(DiscordText.EXPIRED))
            }
            "CANCELLED" -> {
                watches.remove(player)
                send(player, DiscordReply(DiscordText.CANCELLED))
            }
        }
    }

    private fun cancelAction(player: UUID, id: UUID) =
        send(
            player,
            DiscordReply(
                DiscordText.CANCEL,
                command = "/discord cancel $id",
                hint = DiscordText.CANCEL_HINT,
            ),
        )

    private fun connected(player: UUID, connection: DiscordAccountView) {
        send(
            player,
            DiscordReply(
                DiscordText.CONNECTED,
                mapOf("discord" to (connection.discordName ?: connection.discordId.orEmpty())),
            ),
        )
        send(
            player,
            DiscordReply(
                when (connection.roleStatus) {
                    "UP_TO_DATE" -> DiscordText.ROLES_CURRENT
                    "ERROR" -> DiscordText.ROLES_DELAYED
                    "AWAITING_MEMBERSHIP" -> DiscordText.ROLES_MEMBERSHIP
                    else -> DiscordText.ROLES_PENDING
                }
            ),
        )
        if (connection.cleanupPending) send(player, DiscordReply(DiscordText.CLEANUP))
    }

    private fun send(player: UUID, reply: DiscordReply) {
        viewer(player)?.send(reply)
    }

    private fun submit(player: UUID, silent: Boolean, action: () -> Unit) {
        if (viewer(player) == null) return
        if (!inFlight.add(player)) {
            if (!silent) send(player, DiscordReply(DiscordText.BUSY))
            return
        }
        try {
            executor.execute {
                try {
                    action()
                } catch (error: DiscordApiFailure) {
                    if (error.code == "grounds_account_required") discoveries.remove(player)
                    if (!silent)
                        send(
                            player,
                            DiscordReply(
                                when (error.code) {
                                    "grounds_account_required" -> DiscordText.ACCOUNT_REQUIRED
                                    "invalid_link_code" -> DiscordText.INVALID_CODE
                                    "link_expired" -> DiscordText.EXPIRED
                                    "link_rate_limited" -> DiscordText.RATE_LIMITED
                                    "account_already_linked",
                                    "link_in_progress" -> DiscordText.CONFLICT
                                    else -> DiscordText.UNAVAILABLE
                                }
                            ),
                        )
                } catch (error: Exception) {
                    if (!silent) send(player, DiscordReply(DiscordText.UNAVAILABLE))
                } finally {
                    inFlight.remove(player)
                }
            }
        } catch (error: RejectedExecutionException) {
            inFlight.remove(player)
            if (!silent) send(player, DiscordReply(DiscordText.BUSY))
        }
    }
}
