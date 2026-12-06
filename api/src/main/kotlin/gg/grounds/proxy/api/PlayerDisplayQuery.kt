package gg.grounds.proxy.api

import java.util.UUID

/** Authenticated edition and the corresponding user-facing name for one technical profile. */
interface PlayerDisplayQuery {
    fun displayOf(playerId: UUID): PlayerDisplaySnapshot?
}

/** Display a canonical name already obtained by the caller using locally known edition data. */
interface KnownPlayerDisplayQuery : PlayerDisplayQuery {
    fun displayOfKnownName(playerId: UUID, technicalName: String): PlayerDisplaySnapshot
}

data class PlayerDisplaySnapshot(
    val technicalName: String,
    val displayName: String,
    val isBedrock: Boolean?,
)

object PlayerDisplayNames {
    /** The technical dot is removed only for a profile independently verified as Bedrock. */
    @JvmStatic
    fun displayName(technicalName: String, isBedrock: Boolean?): String =
        if (isBedrock == true && technicalName.startsWith('.')) technicalName.drop(1)
        else technicalName
}
