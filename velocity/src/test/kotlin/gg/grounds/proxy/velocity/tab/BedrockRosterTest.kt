package gg.grounds.proxy.velocity.tab

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import gg.grounds.proxy.velocity.GroundsProxyPlugin
import gg.grounds.proxy.velocity.handler.NatsHandler
import io.nats.client.Connection
import java.lang.reflect.Proxy
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.helpers.MessageFormatter

class BedrockRosterTest {
    private val linked = UUID.fromString("12345678-1234-4234-8234-123456789abc")
    private val java = UUID.fromString("87654321-1234-4234-8234-123456789abc")

    @Test
    fun `known names use the local and remote edition roster without any presence read`() {
        val west = Peer("west")
        val east = Peer("east")
        west.clock.advanceTo(0)
        west.payloads.clear()
        west.roster.joined(west.connect(linked, true))
        west.clock.advanceTo(250)
        east.roster.receive(west.payloads.single())
        east.roster.joined(east.connect(java, false))
        val unknown = UUID.randomUUID()
        var reads = 0
        val directory =
            fake<gg.grounds.proxy.api.PlayerSessionQuery> {
                reads++
                gg.grounds.proxy.api.PlayerSessionInfo(linked, ".Alias", "west", null, 0)
            }
        val display =
            PlayerDisplayQueryImpl(fake<ProxyServer> { Optional.empty<Player>() }, east.roster)
        gg.grounds.proxy.api.ProxyServiceRegistry.register(
            gg.grounds.proxy.api.PlayerSessionQuery::class.java,
            directory,
        )
        try {
            for ((id, edition) in listOf(linked to true, java to false, unknown to null)) {
                repeat(100) {
                    val visual = display.displayOfKnownName(id, ".Alias")
                    assertEquals(edition, visual.isBedrock)
                    assertEquals(if (edition == true) "Alias" else ".Alias", visual.displayName)
                }
            }
            assertEquals(0, reads)
        } finally {
            gg.grounds.proxy.api.ProxyServiceRegistry.unregister(
                gg.grounds.proxy.api.PlayerSessionQuery::class.java,
                directory,
            )
        }
    }

    @Test
    fun `join burst classifies players immediately without full scans or publications`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        val plugin = source.plugin()
        source.clock.advanceTo(0)
        source.payloads.clear()

        repeat(1_000) { index ->
            val id = UUID(0, index.toLong())
            val bedrock = index % 2 == 0
            plugin.onLogin(PostLoginEvent(source.connect(id, bedrock)))
            assertEquals(bedrock, source.roster.classification(id))
        }

        assertEquals(1, source.scans, "join must not enumerate the proxy's local players")
        assertEquals(1_000, source.detections)
        source.clock.advanceTo(249)
        assertTrue(source.payloads.isEmpty(), "publishing from PostLoginEvent defeats coalescing")
        source.clock.advanceTo(250)
        viewer.roster.receive(source.payloads.single())
        repeat(1_000) { index ->
            assertEquals(index % 2 == 0, viewer.roster.classification(UUID(0, index.toLong())))
        }
    }

    @Test
    fun `continuous joins keep publishing each window without postponing the deadline`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        source.payloads.clear()
        repeat(100) { index ->
            source.clock.advanceTo(index * 10L)
            source.roster.joined(source.connect(UUID(0, index.toLong()), true))
        }
        source.clock.advanceTo(1_000)
        assertEquals(4, source.payloads.size)
        source.payloads.forEachIndexed { index, payload ->
            viewer.roster.receive(payload)
            assertEquals(true, viewer.roster.classification(UUID(0, (index + 1) * 25L - 1)))
            assertNull(viewer.roster.classification(UUID(0, (index + 1) * 25L)))
        }
    }

    @Test
    fun `a slow publication does not move the next window`() {
        var attempts = 0
        lateinit var source: Peer
        source =
            Peer(
                "velocity-a",
                onPublish = {
                    if (++attempts == 2) {
                        source.roster.joined(source.connect(java, false))
                        source.clock.consume(200)
                    }
                },
            )
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        source.roster.joined(source.connect(linked, true))
        source.clock.advanceTo(250)
        assertEquals(2, attempts)
        source.clock.advanceTo(500)
        assertEquals(3, attempts)
        viewer.roster.receive(source.payloads.last())
        assertEquals(false, viewer.roster.classification(java))
    }

    @Test
    fun `a stalled timer catches up with only one snapshot in the current window`() {
        var attempts = 0
        val later = UUID(0, 3)
        lateinit var source: Peer
        source =
            Peer(
                "velocity-a",
                onPublish = {
                    when (++attempts) {
                        2 -> {
                            source.roster.joined(source.connect(java, false))
                            source.clock.consume(1_000)
                        }
                        3 -> source.roster.joined(source.connect(later, true))
                    }
                },
            )
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        source.roster.joined(source.connect(linked, true))
        source.clock.advanceTo(1_250)
        assertEquals(3, attempts)
        viewer.roster.receive(source.payloads.last())
        assertEquals(false, viewer.roster.classification(java))
        assertNull(viewer.roster.classification(later))
        source.clock.advanceTo(1_500)
        viewer.roster.receive(source.payloads.last())
        assertEquals(4, attempts)
        assertEquals(true, viewer.roster.classification(later))
    }

    @Test
    fun `updates during a held publication are coalesced into the next snapshot`() {
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var attempts = 0
        val source =
            Peer(
                "velocity-a",
                onPublish = {
                    if (++attempts == 2) {
                        publishing.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                },
            )
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        val departing = source.connect(linked, true)
        source.roster.joined(departing)
        val inFlight = CompletableFuture.runAsync { source.clock.advanceTo(250) }
        try {
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            val joins =
                CompletableFuture.runAsync {
                    source.disconnect(departing)
                    source.roster.left(departing)
                    repeat(1_000) { index ->
                        source.roster.joined(source.connect(UUID(0, index.toLong()), true))
                    }
                }
            joins.get(5, TimeUnit.SECONDS)
            assertNull(source.roster.classification(linked))
            assertEquals(true, source.roster.classification(UUID(0, 999)))
            assertEquals(1, source.clock.periodicSchedules)
            assertEquals(0, source.clock.queuedTasks)
            assertEquals(2, attempts)
        } finally {
            release.countDown()
        }
        inFlight.get(5, TimeUnit.SECONDS)
        source.clock.advanceTo(500)
        assertEquals(3, attempts)
        viewer.roster.receive(source.payloads.last())
        assertNull(viewer.roster.classification(linked))
        assertEquals(true, viewer.roster.classification(UUID(0, 999)))
    }

    @Test
    fun `late callbacks cannot overwrite a reconnect with the same UUID`() {
        val source = Peer("velocity-a")
        val plugin = source.plugin()
        val old = source.connect(linked, true)
        plugin.onLogin(PostLoginEvent(old))
        assertEquals(true, source.roster.classification(linked))
        val current = source.connect(linked, false)
        plugin.onLogin(PostLoginEvent(current))
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        plugin.onLogin(PostLoginEvent(old))
        assertEquals(false, source.roster.classification(linked))
        source.disconnect(current)
        plugin.onDisconnect(DisconnectEvent(current, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        assertNull(source.roster.classification(linked))
    }

    @Test
    fun `periodic reconciliation repairs a missed disconnect during a cross-proxy switch`() {
        val source = Peer("velocity-a")
        val destination = Peer("velocity-b")
        val old = source.connect(linked, true)
        source.roster.joined(old)
        source.clock.advanceTo(0)
        destination.roster.receive(source.payloads.single())
        assertEquals(true, destination.roster.classification(linked))

        val current = destination.connect(linked, false)
        destination.roster.joined(current)
        destination.clock.advanceTo(0)
        source.roster.receive(destination.payloads.single())
        source.disconnect(old)
        assertEquals(false, destination.roster.classification(linked))
        assertEquals(true, source.roster.classification(linked))

        source.clock.advanceTo(4_999)
        assertEquals(1, source.payloads.size)
        source.clock.advanceTo(5_000)
        destination.roster.receive(source.payloads.last())
        assertEquals(2, source.scans)
        assertEquals(2, source.payloads.size)
        assertEquals(false, source.roster.classification(linked))
        assertEquals(false, destination.roster.classification(linked))
        destination.disconnect(current)
        destination.roster.left(current)
        assertNull(destination.roster.classification(linked))
        destination.clock.advanceTo(250)
        source.roster.receive(destination.payloads.last())
        assertNull(source.roster.classification(linked))
    }

    @Test
    fun `periodic reconciliation publishes a join without a login callback`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        source.connect(linked, true)
        assertNull(source.roster.classification(linked))
        source.clock.advanceTo(5_000)
        viewer.roster.receive(source.payloads.last())
        assertEquals(true, source.roster.classification(linked))
        assertEquals(true, viewer.roster.classification(linked))
    }

    @Test
    fun `periodic heartbeat repairs a dropped departure publication on another proxy`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        val player = source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        source.disconnect(player)
        source.roster.left(player)
        source.clock.advanceTo(250)
        assertEquals(2, source.payloads.size)
        assertEquals(true, viewer.roster.classification(linked))
        source.clock.advanceTo(5_000)
        viewer.roster.receive(source.payloads.last())
        assertEquals(3, source.payloads.size)
        assertNull(viewer.roster.classification(linked))
    }

    @Test
    fun `failed publication keeps the latest state dirty for the next window`() {
        var attempts = 0
        val source =
            Peer("velocity-a", onPublish = { if (++attempts == 2) error("connection unavailable") })
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        source.roster.joined(source.connect(linked, true))
        source.clock.advanceTo(250)
        assertEquals(1, source.payloads.size)
        source.clock.advanceTo(500)
        viewer.roster.receive(source.payloads.last())
        assertEquals(true, viewer.roster.classification(linked))
        assertEquals(3, attempts)
    }

    @Test
    fun `close sends one empty snapshot and cancels pending and future windows`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        assertTrue(viewer.roster.isBedrock(linked))
        source.roster.joined(source.connect(java, false))

        val closed = source.roster.close()
        assertSame(closed, source.roster.close())
        assertFalse(closed.isDone)
        source.clock.runQueuedTasks()
        assertTrue(closed.isDone)
        viewer.roster.receive(source.payloads.last())
        assertNull(source.roster.classification(linked))
        assertNull(viewer.roster.classification(linked))
        assertNull(viewer.roster.classification(java))
        assertEquals(setOf("velocity-a"), viewer.roster.remoteProxies())
        source.roster.joined(source.connect(linked, true))
        source.clock.advanceTo(30_000)
        assertEquals(2, source.payloads.size)
    }

    @Test
    fun `close reports a skipped NATS publication and still closes the client`() {
        val warnings = mutableListOf<String>()
        val logger =
            Proxy.newProxyInstance(Logger::class.java.classLoader, arrayOf(Logger::class.java)) {
                _,
                method,
                args ->
                if (method.name == "warn") {
                    val format = args.first() as String
                    warnings.add(
                        MessageFormatter.arrayFormat(format, args.drop(1).toTypedArray()).message
                    )
                }
                null
            } as Logger
        val handler = NatsHandler("nats://localhost:4222", logger)
        var clientClosed = false
        val connection =
            fake<Connection> { method ->
                when (method) {
                    "getStatus" -> Connection.Status.DISCONNECTED
                    "close" -> {
                        clientClosed = true
                        null
                    }
                    else -> error("Unexpected NATS client call $method")
                }
            }
        handler.javaClass
            .getDeclaredField("connection")
            .apply { isAccessible = true }
            .set(handler, connection)
        val subject = requireNotNull(BedrockRoster.subject("stage"))
        val clock = ManualWorker()
        val roster =
            BedrockRoster(
                "velocity-a",
                connectedPlayers = { emptyList() },
                currentPlayer = { null },
                detect = { false },
                publish = { handler.tryPublish(subject, it) },
                logger = logger,
                nowMillis = { clock.now },
                worker = clock,
            )

        val closed = roster.close().thenRun(handler::close)
        clock.runQueuedTasks()
        assertFalse(closed.isCompletedExceptionally)
        assertTrue(clientClosed)
        assertEquals(1, warnings.size, "the skipped shutdown publication must be observable")
        val warning = warnings.single()
        assertTrue(warning.contains("proxyId=velocity-a"), warning)
        assertTrue(warning.contains("operation=shutdown"), warning)
        assertTrue(warning.contains("reason=nats_disconnected"), warning)
    }

    @Test
    fun `a Java proxy sees a linked Bedrock player on another proxy`() {
        val source = Peer("bedrock")
        val viewer = Peer("java")
        source.connect(linked, true)
        source.connect(java, false)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        assertTrue(viewer.roster.isBedrock(linked))
        assertEquals(false, viewer.roster.classification(java))
    }

    @Test
    fun `an empty proxy is still listed until its snapshot expires`() {
        val source = Peer("velocity-a")
        val viewer = Peer("velocity-b")
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        assertEquals(setOf("velocity-a"), viewer.roster.remoteProxies())
        viewer.clock.advanceTo(BedrockRoster.EXPIRY_MILLIS)
        assertTrue(viewer.roster.remoteProxies().isEmpty())
    }

    @Test
    fun `replacement snapshot removes disconnected players`() {
        val source = Peer("bedrock")
        val viewer = Peer("java")
        val player = source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        source.disconnect(player)
        source.roster.left(player)
        source.clock.advanceTo(250)
        viewer.roster.receive(source.payloads.last())
        assertNull(viewer.roster.classification(linked))
    }

    @Test
    fun `expired remote snapshots do not mark linked Java accounts`() {
        val source = Peer("bedrock")
        val viewer = Peer("java")
        source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        viewer.clock.advanceTo(BedrockRoster.EXPIRY_MILLIS)
        assertFalse(viewer.roster.isBedrock(linked))
    }

    @Test
    fun `local connection overrides an older remote Bedrock snapshot`() {
        val source = Peer("bedrock")
        val viewer = Peer("java")
        source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        viewer.roster.joined(viewer.connect(linked, false))
        assertEquals(false, viewer.roster.classification(linked))
    }

    @Test
    fun `malformed snapshots are ignored and own echoes cannot replace local state`() {
        val peer = Peer("java")
        peer.roster.joined(peer.connect(linked, false))
        listOf(
                "not json",
                "[]",
                "{}",
                "{\"schemaVersion\":1,\"proxy\":\"other\",\"players\":{\"invalid\":true}}",
                "{\"schemaVersion\":1,\"proxy\":\"java\",\"players\":{\"$linked\":true}}",
            )
            .forEach { peer.roster.receive(it) }
        assertEquals(false, peer.roster.classification(linked))
        assertTrue(peer.roster.remoteProxies().isEmpty())
    }

    @Test
    fun `UUID shape without a verified Floodgate snapshot is unknown`() {
        val roster = Peer("java").roster
        val xuidShaped = UUID.fromString("00000000-0000-0000-0009-01f64d9a38a8")
        assertNull(roster.classification(xuidShaped))
        assertFalse(roster.isBedrock(xuidShaped))
        assertFalse(roster.isBedrock(UUID(0, 0)))
        assertFalse(roster.isBedrock(java))
    }

    @Test
    fun `newer Java connection clears a remote linked Bedrock indication in the same millisecond`() {
        val source = Peer("velocity-a")
        val destination = Peer("velocity-b")
        val viewer = Peer("viewer")
        source.connect(linked, true)
        source.clock.advanceTo(0)
        viewer.roster.receive(source.payloads.single())
        assertEquals(true, viewer.roster.classification(linked))
        destination.connect(linked, false)
        destination.clock.advanceTo(0)
        viewer.roster.receive(destination.payloads.single())
        assertEquals(false, viewer.roster.classification(linked))
    }

    @Test
    fun `platform broadcasts are scoped to a literal environment`() {
        assertEquals("proxy.platform.stage", BedrockRoster.subject("stage"))
        assertEquals("proxy.platform.prod", BedrockRoster.subject("prod"))
        assertNull(BedrockRoster.subject(null))
        assertNull(BedrockRoster.subject(""))
        assertNull(BedrockRoster.subject("stage.>"))
    }

    private class Peer(id: String, onPublish: (String) -> Unit = {}) {
        val clock = ManualWorker()
        val payloads = mutableListOf<String>()
        var scans = 0
            private set

        var detections = 0
            private set

        private val players = ConcurrentHashMap<UUID, Player>()
        private val editions = ConcurrentHashMap<UUID, Boolean>()
        val roster =
            BedrockRoster(
                id,
                connectedPlayers = {
                    scans++
                    players.values.toList()
                },
                currentPlayer = players::get,
                detect = {
                    detections++
                    editions.getValue(it)
                },
                publish = {
                    onPublish(it)
                    payloads.add(it)
                },
                logger = LoggerFactory.getLogger(BedrockRosterTest::class.java),
                nowMillis = { clock.now },
                worker = clock,
            )

        fun connect(id: UUID, bedrock: Boolean): Player {
            val player =
                fake<Player> { method ->
                    when (method) {
                        "getUniqueId" -> id
                        "toString" -> "test-player"
                        else -> error("Unexpected Player method $method on $id")
                    }
                }
            editions[id] = bedrock
            players[id] = player
            return player
        }

        fun disconnect(player: Player) {
            players.remove(player.uniqueId)
        }

        fun plugin(): GroundsProxyPlugin =
            GroundsProxyPlugin(fake<ProxyServer> { error(it) }, LoggerFactory.getLogger(javaClass))
                .also { plugin ->
                    plugin.javaClass
                        .getDeclaredField("bedrockRoster")
                        .apply { isAccessible = true }
                        .set(plugin, roster)
                }
    }

    private class ManualWorker : ScheduledThreadPoolExecutor(1) {
        var now = 0L
            private set

        var periodicSchedules = 0
            private set

        private lateinit var timer: ScheduledCall
        private var next = 0L
        private var period = 0L
        private var fixedRate = false
        private val pending = ArrayDeque<Runnable>()
        val queuedTasks
            get() = pending.size

        override fun scheduleWithFixedDelay(
            command: Runnable,
            initialDelay: Long,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            return schedule(command, initialDelay, delay, unit)
        }

        override fun scheduleAtFixedRate(
            command: Runnable,
            initialDelay: Long,
            period: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            fixedRate = true
            return schedule(command, initialDelay, period, unit)
        }

        private fun schedule(
            command: Runnable,
            initialDelay: Long,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            periodicSchedules++
            next = unit.toMillis(initialDelay)
            period = unit.toMillis(delay)
            timer = ScheduledCall(command)
            return timer
        }

        override fun execute(command: Runnable) {
            pending.addLast(command)
        }

        fun advanceTo(millis: Long) {
            check(millis >= now)
            while (next <= millis && !timer.isCancelled) {
                now = maxOf(now, next)
                timer.tick()
                next = (if (fixedRate) next else now) + period
            }
            now = maxOf(now, millis)
        }

        fun consume(millis: Long) {
            now += millis
        }

        fun runQueuedTasks() {
            while (pending.isNotEmpty()) pending.removeFirst().run()
        }

        private class ScheduledCall(command: Runnable) :
            FutureTask<Unit>(command, Unit), ScheduledFuture<Unit> {
            fun tick() {
                runAndReset()
            }

            override fun getDelay(unit: TimeUnit): Long = error("The test clock drives the timer")

            override fun compareTo(other: Delayed): Int = error("The test clock drives the timer")
        }
    }

    private companion object {
        inline fun <reified T> fake(crossinline call: (String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _
                ->
                call(method.name)
            } as T
    }
}
