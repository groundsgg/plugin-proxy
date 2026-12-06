package gg.grounds.proxy.api

import java.util.UUID
import java.util.concurrent.CompletionStage
import net.kyori.adventure.audience.Audience

/**
 * Authoritative network reads. Obtain the registered [PlayerSessionQuery] and safe-cast to this
 * capability. An absent capability means unavailable. An older provider can still serve legacy
 * lookups. Each read observes current leases and completes asynchronously.
 */
interface ResolvedPlayerSessionQuery : PlayerSessionQuery {
    /** Success(null) confirms that the profile has no active lease. */
    fun resolveSession(playerId: UUID): CompletionStage<SessionRead<NetworkPlayerSession?>>

    /**
     * Exact, case-insensitive name lookup. Multiple active matches return [SessionRead.Ambiguous].
     */
    fun resolveSessionByName(name: String): CompletionStage<SessionRead<NetworkPlayerSession?>>

    /**
     * At most 512 input entries, including duplicates. A successful map contains active leases in
     * first-requested order. Missing keys are confirmed absent. Incomplete leases remain present.
     */
    fun lookupSessions(
        playerIds: Collection<UUID>
    ): CompletionStage<SessionRead<Map<UUID, NetworkPlayerSession>>>

    /** In-memory check of this concrete recipient's current, locally admitted connection. */
    fun currentSessionId(recipient: Audience): UUID?
}

sealed interface SessionRead<out T> {
    data class Success<T>(val value: T) : SessionRead<T>

    data object Invalid : SessionRead<Nothing>

    data object Ambiguous : SessionRead<Nothing>

    data object Unavailable : SessionRead<Nothing>
}

data class NetworkPlayerSession(
    val playerId: UUID,
    val name: String?,
    val proxyId: String?,
    val sessionId: UUID?,
    val server: String?,
    val region: String?,
    val connectedAt: Long,
) {
    /** An active legacy or incomplete session can be present without an exact delivery target. */
    fun targetOrNull(): ResolvedPlayerTarget? =
        if (name.isNullOrBlank() || proxyId.isNullOrBlank() || sessionId == null) null
        else ResolvedPlayerTarget(playerId, name, proxyId, sessionId)
}

data class ResolvedPlayerTarget(
    val playerId: UUID,
    val name: String,
    val proxyId: String,
    val sessionId: UUID,
)
