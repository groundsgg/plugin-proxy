package gg.grounds.proxy.api

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ResolvedPlayerSessionTest {
    @Test
    fun onlyACompleteLeaseCanAddressAConcreteConnection() {
        val id = UUID.randomUUID()
        val lease = UUID.randomUUID()
        val session = NetworkPlayerSession(id, "Robin", "proxy-2", lease, null, null, 0)
        assertEquals(ResolvedPlayerTarget(id, "Robin", "proxy-2", lease), session.targetOrNull())
        assertNull(session.copy(sessionId = null).targetOrNull())
        assertNull(session.copy(name = null).targetOrNull())
        assertNull(session.copy(proxyId = " ").targetOrNull())
    }
}
