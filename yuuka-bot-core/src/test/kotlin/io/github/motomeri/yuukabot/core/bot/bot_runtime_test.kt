package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.testsupport.FakeBotAdapter
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BotRuntimeTest {

    private val clock = MutableClock()
    private val settings = BotRuntimeSettings(
        deduplicationWindow = Duration.ofSeconds(30),
        deduplicationCapacity = 100,
        membershipTtl = Duration.ofSeconds(1),
        membershipCleanupInterval = Duration.ofMillis(10),
        conversationQueueCapacity = 8,
        shutdownDrainTimeout = Duration.ofSeconds(2),
    )

    @Test
    fun `运行参数默认值与架构基线一致`() {
        val defaults = BotRuntimeSettings()

        assertEquals(Duration.ofSeconds(30), defaults.deduplicationWindow)
        assertEquals(10_000, defaults.deduplicationCapacity)
        assertEquals(Duration.ofMinutes(10), defaults.membershipTtl)
        assertEquals(Duration.ofMinutes(1), defaults.membershipCleanupInterval)
        assertEquals(256, defaults.conversationQueueCapacity)
        assertEquals(Duration.ofSeconds(5), defaults.shutdownDrainTimeout)
    }

    @Test
    fun `非法运行参数在构造时被拒绝`() {
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(deduplicationWindow = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(deduplicationCapacity = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(membershipTtl = Duration.ofSeconds(-1))
        }
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(membershipCleanupInterval = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(conversationQueueCapacity = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            BotRuntimeSettings(shutdownDrainTimeout = Duration.ofMillis(-1))
        }
    }

    @Test
    fun `启动后仅在宿主就绪时发布一次事件并忽略停止后通知`() {
        val fixture = runtimeFixture()
        assertFalse(fixture.runtime.isRunning())

        fixture.runtime.start()
        fixture.runtime.start()
        assertTrue(fixture.runtime.isRunning())
        assertTrue(fixture.readyEvents.isEmpty())

        fixture.runtime.publishHostReady()
        fixture.runtime.publishHostReady()
        assertEquals(listOf(HostReadyEvent(clock.instant())), fixture.readyEvents)

        fixture.runtime.stop()
        fixture.runtime.stop()
        assertFalse(fixture.runtime.isRunning())

        clock.advance(Duration.ofSeconds(1))
        fixture.runtime.publishHostReady()
        assertEquals(1, fixture.readyEvents.size)
    }

    @Test
    fun `未启动时收到就绪通知不会发布事件`() {
        val fixture = runtimeFixture()

        fixture.runtime.publishHostReady()

        assertTrue(fixture.readyEvents.isEmpty())
    }

    @Test
    fun `定期清理会移除会话观察中的过期记录`() {
        val fixture = runtimeFixture()
        val group = MessageTarget.Group(GroupId.parse("qq:100"))
        fixture.runtime.start()
        try {
            fixture.membership.observe(group, BotId.parse("qq:10001"))
            assertEquals(1, fixture.membership.trackedObservations())
            clock.advance(Duration.ofSeconds(1))

            assertTrue(
                awaitCondition { fixture.membership.trackedObservations() == 0 },
                "定期任务应清理到期观察",
            )
        } finally {
            fixture.runtime.stop()
        }
    }

    @Test
    fun `停止时排空已入队事件并拒绝后续提交`() {
        val fixture = runtimeFixture(registerBot = true)
        val completed = CountDownLatch(1)
        val received = CopyOnWriteArrayList<MessageId>()
        fixture.eventBus.subscribe(MessageEvent::class.java) { event ->
            Thread.sleep(80)
            received += event.messageId!!
            completed.countDown()
        }
        fixture.runtime.start()

        fixture.adapter!!.host!!.publish(event("qq:m-1"))
        fixture.runtime.stop()

        assertTrue(completed.await(0, TimeUnit.MILLISECONDS))
        assertEquals(listOf(MessageId.parse("qq:m-1")), received)
        assertEquals(1, fixture.pipeline.dispatchedCount)

        fixture.adapter.host!!.publish(event("qq:m-2"))
        assertEquals(1, fixture.pipeline.rejectedCount)
        assertTrue(fixture.pipeline.awaitIdle(Duration.ofMillis(100)))
    }

    @Test
    fun `停止回调无论是否运行都会被执行`() {
        val fixture = runtimeFixture()
        val called = AtomicBoolean(false)

        fixture.runtime.stop { called.set(true) }

        assertTrue(called.get())
        assertFalse(fixture.runtime.isRunning())
    }

    private fun runtimeFixture(registerBot: Boolean = false): RuntimeFixture {
        val eventBus = EventBusImpl()
        val registry = BotRegistry(eventBus, clock)
        val membership = ConversationMembership(
            ttl = settings.membershipTtl,
            clock = clock,
        )
        val deduplicator = Deduplicator(
            window = settings.deduplicationWindow,
            capacity = settings.deduplicationCapacity,
            clock = clock,
        )
        val pipeline = MessagePipeline(
            eventBus = eventBus,
            botRegistry = registry,
            deduplicator = deduplicator,
            membership = membership,
            maxQueueSize = settings.conversationQueueCapacity,
        )
        val runtime = BotRuntime(
            eventBus = eventBus,
            botRegistry = registry,
            pipeline = pipeline,
            membership = membership,
            settings = settings,
            clock = clock,
        )
        val readyEvents = CopyOnWriteArrayList<HostReadyEvent>()
        eventBus.subscribe(HostReadyEvent::class.java) { readyEvents += it }

        var adapter: FakeBotAdapter? = null
        if (registerBot) {
            val fakeAdapter = FakeBotAdapter()
            val connection = registry.openConnection("adapter-qq", fakeAdapter) {
                pipeline.publish(it)
            }
            fakeAdapter.start(connection)
            connection.registerBot(BotId.parse("qq:10001"), "Yuuka")
            adapter = fakeAdapter
        }

        return RuntimeFixture(
            eventBus = eventBus,
            membership = membership,
            pipeline = pipeline,
            runtime = runtime,
            readyEvents = readyEvents,
            adapter = adapter,
        )
    }

    private fun event(messageId: String): MessageEvent = MessageEvent(
        sourceBotId = BotId.parse("qq:10001"),
        target = MessageTarget.Group(GroupId.parse("qq:100")),
        message = Message.text("hello"),
        messageId = MessageId.parse(messageId),
        senderId = UserId.parse("qq:42"),
        senderName = "Alice",
        occurredAt = Instant.parse("2026-12-19T10:00:00Z"),
    )

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(5)
        }
        return condition()
    }

    private data class RuntimeFixture(
        val eventBus: EventBusImpl,
        val membership: ConversationMembership,
        val pipeline: MessagePipeline,
        val runtime: BotRuntime,
        val readyEvents: CopyOnWriteArrayList<HostReadyEvent>,
        val adapter: FakeBotAdapter?,
    )
}
