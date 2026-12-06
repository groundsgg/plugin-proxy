package gg.grounds.proxy.velocity

import com.velocitypowered.api.proxy.Player
import gg.grounds.proxy.api.*
import io.nats.client.Nats
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import net.kyori.adventure.text.Component
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

class ResolvedSystemDeliveryTest {
    private val id = UUID.randomUUID()
    private val session = UUID.randomUUID()
    private val target = ResolvedPlayerTarget(id, "Robin", "east", session)
    private val message = Component.text("test")
    private val received = LinkedBlockingQueue<Component>()

    private fun player(): Player =
        Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) {
            _,
            method,
            args ->
            when (method.name) {
                "getUniqueId" -> id
                "sendMessage" -> {
                    received.add(args!![0] as Component)
                    null
                }
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Player

    @Test
    fun failedCompletionStartRejectsWithoutLosingPermitsOrOtherAcceptedSends() {
        val failStart = AtomicBoolean(true)
        val firstFailure = CountDownLatch(1)
        val starts = AtomicInteger()
        val completionThreads = ThreadFactory { task ->
            if (failStart.get()) {
                starts.incrementAndGet()
                firstFailure.countDown()
                throw OutOfMemoryError("injected native thread provisioning failure")
            }
            Thread.ofPlatform().daemon().unstarted(task)
        }
        val publishes = AtomicInteger()
        val release = CountDownLatch(1)
        val active = CountDownLatch(1)
        val block = AtomicBoolean()
        ResolvedSystemDelivery(
                "west",
                { null },
                { null },
                { _, _ ->
                    publishes.incrementAndGet()
                    if (block.get()) {
                        active.countDown()
                        while (release.count > 0) try {
                            release.await()
                        } catch (_: InterruptedException) {}
                    }
                    true
                },
                completionThreads = completionThreads,
            )
            .use { sender ->
                fun send() = sender.submit(target, message).toCompletableFuture()
                try {
                    val first = send()
                    assertTrue(firstFailure.await(2, TimeUnit.SECONDS))
                    assertEquals(false, first.getNow(null))
                    repeat(128) { assertEquals(false, send().getNow(null)) }
                    assertEquals(129, starts.get())
                    assertEquals(0, publishes.get())
                    failStart.set(false)
                    assertTrue(send().get(2, TimeUnit.SECONDS))
                    block.set(true)
                    val held = send()
                    assertTrue(active.await(2, TimeUnit.SECONDS))
                    val queued = send()
                    failStart.set(true)
                    val attempts = starts.get()
                    val extra = List(2) { send() }
                    assertTrue(
                        starts.get() > attempts,
                        "a new reservation failed while the publisher was occupied",
                    )
                    assertTrue(extra.any { it.getNow(null) == false })
                    sender.close()
                    (listOf(held, queued) + extra).forEach {
                        assertFalse(it.get(1, TimeUnit.SECONDS))
                    }
                    assertEquals(2, publishes.get())
                } finally {
                    release.countDown()
                }
            }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "GROUNDS_TEST_PINNED_CALLBACKS", matches = "true")
    fun acceptedResultsCompleteWhileBothJvmCarriersAreInNativeCalls() {
        assertEquals(2, Runtime.getRuntime().availableProcessors())
        val linker = Linker.nativeLinker()
        val sleep =
            linker.downcallHandle(
                linker.defaultLookup().find("sleep").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
            )
        val pinned = CountDownLatch(2)
        val blockers =
            List(2) {
                Thread.startVirtualThread {
                    pinned.countDown()
                    check((sleep.invokeExact(5) as Int) == 0)
                }
            }
        try {
            assertTrue(pinned.await(2, TimeUnit.SECONDS))
            val release = CountDownLatch(1)
            val published = AtomicInteger()
            ResolvedSystemDelivery(
                    "west",
                    { null },
                    { null },
                    { _, _ ->
                        published.incrementAndGet()
                        while (release.count > 0) try {
                            release.await()
                        } catch (_: InterruptedException) {}
                        true
                    },
                )
                .use { sender ->
                    try {
                        assertFalse(
                            sender
                                .submit(target, message)
                                .toCompletableFuture()
                                .get(4, TimeUnit.SECONDS)
                        )
                        val accepted = sender.submit(target, message).toCompletableFuture()
                        sender.close()
                        assertFalse(accepted.get(1, TimeUnit.SECONDS))
                        assertEquals(1, published.get())
                    } finally {
                        release.countDown()
                    }
                }
            assertTrue(blockers.all { it.isAlive })
        } finally {
            blockers.forEach { it.join() }
        }
    }

    @Test
    fun onlyTheAddressedConcreteLeaseCanReceiveAnExactEnvelope() {
        val concrete = AtomicReference(player())
        val admitted = AtomicReference<UUID?>(session)
        val packet = AtomicReference("")
        ResolvedSystemDelivery(
                "east",
                { concrete.get() },
                { if (it === concrete.get()) admitted.get() else null },
                { _, _ -> error("local") },
            )
            .use { east ->
                ResolvedSystemDelivery(
                        "west",
                        { error("remote route does not use a local player") },
                        { error("remote") },
                        { subject, raw ->
                            assertEquals("proxy.system.east", subject)
                            packet.set(raw)
                            true
                        },
                    )
                    .use { west ->
                        assertTrue(west.submit(target, message).toCompletableFuture().get())
                        assertNull(
                            CrossProxyMessage.decode(packet.get()),
                            "the legacy receiver must reject this header",
                        )
                        assertTrue(east.receive(packet.get()))
                        assertEquals(message, received.poll())
                        assertTrue(east.submit(target, message).toCompletableFuture().get())
                        assertEquals(message, received.poll())
                        concrete.set(player())
                        admitted.set(UUID.randomUUID())
                        assertTrue(east.receive(packet.get()))
                        assertFalse(east.submit(target, message).toCompletableFuture().get())
                        admitted.set(null)
                        assertTrue(east.receive(packet.get()))
                        assertNull(received.poll())
                        val legacy = CrossProxyMessage.encode(id, "payload")
                        assertFalse(east.receive(legacy))
                        assertEquals(id to "payload", CrossProxyMessage.decode(legacy))
                    }
            }
    }

    @Test
    fun stalledPublicationCannotMakeTheSenderQueueGrow() {
        val publishing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        ResolvedSystemDelivery(
                "west",
                { null },
                { null },
                { _, _ ->
                    publishing.countDown()
                    finish.await()
                    true
                },
            )
            .use { sender ->
                try {
                    val active = sender.submit(target, message)
                    assertTrue(publishing.await(2, TimeUnit.SECONDS))
                    val queued = List(128) { sender.submit(target, message) }
                    assertEquals(
                        false,
                        sender.submit(target, message).toCompletableFuture().getNow(null),
                    )
                    sender.close()
                    (listOf(active) + queued).forEach {
                        assertFalse(it.toCompletableFuture().get(2, TimeUnit.SECONDS))
                    }
                } finally {
                    finish.countDown()
                }
            }
    }

    @Test
    fun deadlinesAndCloseFinishAcceptedCallsWhileAnUninterruptiblePublishOwnsTheWorker() {
        for (closeEarly in listOf(true, false)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val publishes = AtomicInteger()
            ResolvedSystemDelivery(
                    "west",
                    { null },
                    { null },
                    { _, _ ->
                        publishes.incrementAndGet()
                        started.countDown()
                        while (release.count > 0) try {
                            release.await()
                        } catch (_: InterruptedException) {}
                        true
                    },
                )
                .use { sender ->
                    try {
                        val first = sender.submit(target, message).toCompletableFuture()
                        assertTrue(started.await(2, TimeUnit.SECONDS))
                        val waiting =
                            List(128) { sender.submit(target, message).toCompletableFuture() }
                        if (closeEarly) sender.close()
                        assertFalse(first.get(if (closeEarly) 1L else 4L, TimeUnit.SECONDS))
                        waiting.forEach { assertFalse(it.get(1, TimeUnit.SECONDS)) }
                        assertEquals(1, publishes.get())
                        release.countDown()
                        if (!closeEarly)
                            assertTrue(
                                sender
                                    .submit(target, message)
                                    .toCompletableFuture()
                                    .get(2, TimeUnit.SECONDS)
                            )
                        assertEquals(if (closeEarly) 1 else 2, publishes.get())
                    } finally {
                        release.countDown()
                    }
                }
        }
    }

    @Test
    fun expirationWhileCheckingALeaseOrRenderingPreventsTheNextEffect() {
        val concrete = player()
        val onLease = CountDownLatch(1)
        val onRender = CountDownLatch(1)
        val release = CountDownLatch(1)
        val renders = AtomicInteger()
        val renderer = PlayerMessageRenderer { _, original ->
            renders.incrementAndGet()
            onRender.countDown()
            release.await()
            original
        }
        ProxyServiceRegistry.register(PlayerMessageRenderer::class.java, renderer)
        try {
            ResolvedSystemDelivery(
                    "east",
                    { concrete },
                    {
                        onLease.countDown()
                        release.await()
                        session
                    },
                    { _, _ -> false },
                )
                .use { checking ->
                    ResolvedSystemDelivery("east", { concrete }, { session }, { _, _ -> false })
                        .use { rendering ->
                            try {
                                val first = checking.submit(target, message).toCompletableFuture()
                                val second = rendering.submit(target, message).toCompletableFuture()
                                assertTrue(onLease.await(1, TimeUnit.SECONDS))
                                assertTrue(onRender.await(1, TimeUnit.SECONDS))
                                assertFalse(first.get(4, TimeUnit.SECONDS))
                                assertFalse(second.get(1, TimeUnit.SECONDS))
                                release.countDown()
                                // The follow-up on each single worker observes the previous
                                // operation's physical return.
                                assertTrue(
                                    checking
                                        .submit(target, message)
                                        .toCompletableFuture()
                                        .get(1, TimeUnit.SECONDS)
                                )
                                assertTrue(
                                    rendering
                                        .submit(target, message)
                                        .toCompletableFuture()
                                        .get(1, TimeUnit.SECONDS)
                                )
                                assertEquals(3, renders.get())
                                assertEquals(2, received.size)
                            } finally {
                                release.countDown()
                            }
                        }
                }
        } finally {
            ProxyServiceRegistry.unregister(PlayerMessageRenderer::class.java, renderer)
        }
    }

    @Test
    fun recheckAfterRenderingClosesTheReconnectWindow() {
        val current = AtomicReference(player())
        val renderer = PlayerMessageRenderer { _, component ->
            current.set(player())
            component
        }
        ProxyServiceRegistry.register(PlayerMessageRenderer::class.java, renderer)
        try {
            ResolvedSystemDelivery(
                    "east",
                    { current.get() },
                    { if (it === current.get()) session else null },
                    { _, _ -> false },
                )
                .use {
                    assertFalse(it.submit(target, message).toCompletableFuture().get())
                    assertNull(received.poll())
                }
        } finally {
            ProxyServiceRegistry.unregister(PlayerMessageRenderer::class.java, renderer)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "GROUNDS_TEST_NATS_URL", matches = ".+")
    fun twoProxyHoldersUseOneSubjectAndDropARetainedOldPacketOnReconnect() {
        val endpoint = System.getenv("GROUNDS_TEST_NATS_URL")
        Nats.connect(endpoint).use { sending ->
            Nats.connect(endpoint).use { holding ->
                val current = AtomicReference(player())
                val currentLease = AtomicReference(session)
                val packets = LinkedBlockingQueue<String>()
                val dispatcher =
                    holding.createDispatcher { msg -> packets.add(msg.data.decodeToString()) }
                dispatcher.subscribe("proxy.system.east")
                holding.flush(Duration.ofSeconds(2))
                ResolvedSystemDelivery(
                        "east",
                        { current.get() },
                        { if (it === current.get()) currentLease.get() else null },
                        { _, _ -> false },
                    )
                    .use { east ->
                        ResolvedSystemDelivery(
                                "west",
                                { null },
                                { null },
                                { subject, raw ->
                                    sending.publish(subject, raw.toByteArray())
                                    true
                                },
                            )
                            .use { west ->
                                assertTrue(west.submit(target, message).toCompletableFuture().get())
                                val raw = checkNotNull(packets.poll(3, TimeUnit.SECONDS))
                                assertTrue(east.receive(raw))
                                assertEquals(message, received.poll())
                                current.set(player())
                                currentLease.set(UUID.randomUUID())
                                assertTrue(east.receive(raw))
                                assertNull(received.poll())
                            }
                    }
            }
        }
    }
}
