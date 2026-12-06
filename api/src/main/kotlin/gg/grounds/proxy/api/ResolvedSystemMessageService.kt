package gg.grounds.proxy.api

import java.util.concurrent.CompletionStage
import net.kyori.adventure.text.Component

/** Optional capability of the registered [ProxyService]. A missing capability means unavailable. */
interface ResolvedSystemMessageService : ProxyService {
    /**
     * Submit optional feedback using an already observed route and lease. True means the local send
     * or remote publish was submitted. Remote holders can drop a stale lease. False includes
     * overload, an unavailable route, shutdown or the three-second deadline. A publish or local
     * send already in progress at timeout/shutdown can still take effect. Never retry through the
     * UUID-only legacy path.
     */
    fun submitSystemMessage(
        target: ResolvedPlayerTarget,
        message: Component,
    ): CompletionStage<Boolean>
}
