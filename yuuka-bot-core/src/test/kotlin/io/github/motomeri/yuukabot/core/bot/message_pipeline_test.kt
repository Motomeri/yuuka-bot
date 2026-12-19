package io.github.motomeri.yuukabot.core.bot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.ChannelId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.testsupport.FakeBotAdapter
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MessagePipelineTest {

    private val group = MessageTarget.Group(GroupId.parse("qq:100"))
    private val otherGroup = MessageTarget.Group(GroupId.parse("qq:200"))
    private val channel = MessageTarget.Channel(ChannelId.parse("discord:300"))
    private val privateTarget = MessageTarget.Private(UserId.parse("qq:42"))
    private val firstBot = BotId.parse("qq:10001")
    private val secondBot = BotId.parse("qq:10002")

    @Test
    fun `合法事件在线程命名的虚拟工作线程上分发一次并刷新成员观察`() {
        val ids = CopyOnWriteArrayList<String>()
        val threadNames = CopyOnWriteArrayList<String>()
        val fixture = fixture { event ->
            ids += event.messageId.toString()
            threadNames += Thread.currentThread().name
        }

        fixture.adapter.host!!.publish(event("qq:m-1"))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf("qq:m-1"), ids)
        assertTrue(threadNames.single().startsWith("yuuka-pipeline-vt-"))
        assertEquals(1, fixture.pipeline.dispatchedCount)
        assertEquals(0, fixture.pipeline.rejectedCount)
        assertEquals(0, fixture.pipeline.overflowDropCount)
        assertEquals(setOf(firstBot), fixture.membership.bots(group))
    }

    @Test
    fun `同一会话按提交顺序串行处理且使用同一个工作线程`() {
        val ids = CopyOnWriteArrayList<String>()
        val threadNames = CopyOnWriteArrayList<String>()
        val fixture = fixture { event ->
            // 放慢首个事件, 让后续提交进入同一会话队列.
            Thread.sleep(2)
            ids += event.messageId.toString()
            threadNames += Thread.currentThread().name
        }

        repeat(30) { index ->
            fixture.adapter.host!!.publish(event("qq:m-$index"))
        }

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(10)))
        assertEquals((0 until 30).map { "qq:m-$it" }, ids.toList())
        assertEquals(1, threadNames.distinct().size)
        assertEquals(30, fixture.pipeline.dispatchedCount)
    }

    @Test
    fun `不同会话可由各自工作线程并发处理`() {
        val bothEntered = CountDownLatch(2)
        val concurrent = AtomicBoolean(true)
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { event ->
            received += event
            bothEntered.countDown()
            if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                concurrent.set(false)
            }
        }

        fixture.adapter.host!!.publish(event("qq:m-group", target = group))
        fixture.adapter.host!!.publish(event("qq:m-channel", target = otherGroup))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(10)))
        assertTrue(concurrent.get(), "两个会话的监听器应同时进入业务处理")
        assertEquals(2, received.size)
    }

    @Test
    fun `重复消息只分发首发事件并仅观察首发来源 Bot`() {
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { received += it }
        fixture.connection.registerBot(secondBot, "Second")

        fixture.adapter.host!!.publish(event("qq:m-1", sourceBot = firstBot))
        fixture.adapter.host!!.publish(event("qq:m-1", sourceBot = secondBot))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf(firstBot), received.map { it.sourceBotId })
        assertEquals(1, fixture.pipeline.dispatchedCount)
        assertEquals(1, fixture.deduplicator.duplicateCount)
        assertEquals(setOf(firstBot), fixture.membership.bots(group))
    }

    @Test
    fun `会话队列溢出丢弃最旧等待事件并记录告警`() {
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ids = CopyOnWriteArrayList<String>()
        val fixture = fixture(maxQueueSize = 2) { event ->
            ids += event.messageId.toString()
            if (event.messageId.toString() == "qq:m-0") {
                firstEntered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }

        val warnings = captureWarnings(ConversationDispatcher::class.java) {
            try {
                fixture.adapter.host!!.publish(event("qq:m-0"))
                assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
                fixture.adapter.host!!.publish(event("qq:m-1"))
                fixture.adapter.host!!.publish(event("qq:m-2"))
                fixture.adapter.host!!.publish(event("qq:m-3"))
            } finally {
                release.countDown()
            }
            assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(10)))
        }

        assertEquals(listOf("qq:m-0", "qq:m-2", "qq:m-3"), ids.toList())
        assertEquals(1, fixture.pipeline.overflowDropCount)
        assertEquals(3, fixture.pipeline.dispatchedCount)
        val warning = warnings.single { it.formattedMessage.contains("Dropped oldest") }
        assertEquals(Level.WARN, warning.level)
        assertTrue(warning.formattedMessage.contains("qq:m-1"))
        assertTrue(warning.formattedMessage.contains("qq:100"))
    }

    @Test
    fun `重复消息在入队前丢弃且不会挤出唯一等待事件`() {
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ids = CopyOnWriteArrayList<String>()
        val fixture = fixture(maxQueueSize = 2) { event ->
            val messageId = event.messageId.toString()
            ids += messageId
            if (messageId == "qq:m-0") {
                firstEntered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }

        try {
            fixture.adapter.host!!.publish(event("qq:m-0"))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            fixture.adapter.host!!.publish(event("qq:m-1"))
            fixture.adapter.host!!.publish(event("qq:m-2"))
            repeat(100) {
                fixture.adapter.host!!.publish(event("qq:m-0"))
            }
        } finally {
            release.countDown()
        }

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(10)))
        assertEquals(listOf("qq:m-0", "qq:m-1", "qq:m-2"), ids.toList())
        assertEquals(0, fixture.pipeline.overflowDropCount)
        assertEquals(100, fixture.deduplicator.duplicateCount)
        assertEquals(3, fixture.pipeline.dispatchedCount)
    }

    @Test
    fun `溢出淘汰等待事件会撤销去重登记并允许后续重试`() {
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ids = CopyOnWriteArrayList<String>()
        val fixture = fixture(maxQueueSize = 1) { event ->
            val messageId = event.messageId.toString()
            ids += messageId
            if (messageId == "qq:m-0") {
                firstEntered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }

        try {
            fixture.adapter.host!!.publish(event("qq:m-0"))
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            fixture.adapter.host!!.publish(event("qq:m-1"))
            fixture.adapter.host!!.publish(event("qq:m-2"))
        } finally {
            release.countDown()
        }
        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(10)))
        assertEquals(listOf("qq:m-0", "qq:m-2"), ids.toList())
        assertEquals(1, fixture.pipeline.overflowDropCount)

        fixture.adapter.host!!.publish(event("qq:m-1"))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf("qq:m-0", "qq:m-2", "qq:m-1"), ids.toList())
        assertEquals(1, fixture.pipeline.overflowDropCount)
        assertEquals(0, fixture.deduplicator.duplicateCount)
        assertEquals(3, fixture.pipeline.dispatchedCount)
    }

    @Test
    fun `入口校验拒绝未知离线 Bot 及跨平台目标`() {
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { received += it }
        val unknownBot = BotId.parse("qq:99999")
        val mismatchedTarget = MessageTarget.Group(GroupId.parse("discord:100"))

        fixture.pipeline.publish(event("qq:m-unknown", sourceBot = unknownBot))
        fixture.pipeline.publish(event("qq:m-mismatch", target = mismatchedTarget))
        fixture.connection.unregisterBot(firstBot)
        fixture.adapter.host!!.publish(event("qq:m-offline"))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofMillis(100)))
        assertTrue(received.isEmpty())
        assertEquals(3, fixture.pipeline.rejectedCount)
        assertEquals(0, fixture.pipeline.dispatchedCount)
        assertTrue(fixture.membership.bots(group).isEmpty())
    }

    @Test
    fun `连接拒绝发布其它连接拥有的 Bot 且在关闭后忽略事件`() {
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { received += it }
        val otherAdapter = FakeBotAdapter()
        val otherConnection = fixture.registry.openConnection("adapter-qq", otherAdapter) {
            fixture.pipeline.publish(it)
        }
        otherAdapter.start(otherConnection)
        otherConnection.registerBot(secondBot, "Second")

        val foreignWarnings = captureWarnings(AdapterConnection::class.java) {
            fixture.adapter.host!!.publish(event("qq:m-foreign", sourceBot = secondBot))
        }
        fixture.connection.close()
        val closedWarnings = captureWarnings(AdapterConnection::class.java) {
            fixture.adapter.host!!.publish(event("qq:m-closed", sourceBot = firstBot))
        }

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofMillis(100)))
        assertTrue(received.isEmpty())
        assertEquals(0, fixture.pipeline.rejectedCount)
        assertTrue(foreignWarnings.single().formattedMessage.contains("not owned"))
        assertTrue(closedWarnings.single().formattedMessage.contains("closed"))
        otherConnection.close()
    }

    @Test
    fun `停止接收后有界排空且新事件被拒绝`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { event ->
            received += event
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }

        fixture.adapter.host!!.publish(event("qq:m-1"))
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertFalse(fixture.pipeline.awaitIdle(Duration.ofMillis(30)))
        fixture.pipeline.close()
        fixture.pipeline.close()
        fixture.adapter.host!!.publish(event("qq:m-2"))
        assertFalse(fixture.pipeline.awaitIdle(Duration.ofMillis(30)))

        release.countDown()

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf("qq:m-1"), received.map { it.messageId.toString() })
        assertEquals(1, fixture.pipeline.dispatchedCount)
        assertEquals(1, fixture.pipeline.rejectedCount)
        assertEquals(1, fixture.deduplicator.trackedSize())
        assertEquals(0, fixture.deduplicator.duplicateCount)
    }

    @Test
    fun `私聊事件仍分发但不建立群或频道的成员观察`() {
        val received = CopyOnWriteArrayList<MessageEvent>()
        val fixture = fixture { received += it }

        fixture.adapter.host!!.publish(event("qq:m-private", target = privateTarget))
        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))

        assertEquals(1, received.size)
        assertTrue(fixture.membership.bots(privateTarget).isEmpty())
        assertEquals(0, fixture.membership.trackedObservations())
        assertTrue(fixture.membership.bots(channel).isEmpty())
    }

    @Test
    fun `普通监听器异常不会终止工作线程且后续事件继续分发`() {
        val received = CopyOnWriteArrayList<String>()
        val fixture = fixture { event ->
            val messageId = event.messageId.toString()
            if (messageId == "qq:m-fail") {
                throw IllegalStateException("business failure")
            }
            received += messageId
        }

        fixture.adapter.host!!.publish(event("qq:m-fail"))
        fixture.adapter.host!!.publish(event("qq:m-ok"))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf("qq:m-ok"), received.toList())
        assertEquals(2, fixture.pipeline.dispatchedCount)
    }

    @Test
    fun `监听器 Error 不被管线吞掉并传播到工作线程未捕获异常处理`() {
        val uncaught = CountDownLatch(1)
        val captured = AtomicReference<Throwable?>()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val fixture = fixture { event ->
            if (event.messageId.toString() == "qq:m-fatal") {
                throw AssertionError("fatal listener error")
            }
        }
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            captured.set(error)
            uncaught.countDown()
        }

        try {
            fixture.adapter.host!!.publish(event("qq:m-fatal"))

            assertTrue(
                uncaught.await(5, TimeUnit.SECONDS),
                "AssertionError 应逃出工作线程并由未捕获异常处理接收",
            )
            val failure = assertIs<AssertionError>(captured.get())
            assertEquals("fatal listener error", failure.message)
            assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(2)))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun `监听器中断会停止当前事件分发且新的事件使用未中断的新工作线程`() {
        val received = CopyOnWriteArrayList<String>()
        val fixture = fixture { event -> received += event.messageId.toString() }
        val interrupting = fixture.eventBus.subscribe(MessageEvent::class.java, 10) {
            throw InterruptedException("listener interrupted")
        }

        fixture.adapter.host!!.publish(event("qq:m-interrupted"))
        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertTrue(received.isEmpty())

        interrupting.close()
        fixture.adapter.host!!.publish(event("qq:m-after-interrupt"))

        assertTrue(fixture.pipeline.awaitIdle(Duration.ofSeconds(5)))
        assertEquals(listOf("qq:m-after-interrupt"), received.toList())
    }

    @Test
    fun `调度器隔离普通异常并继续处理后续队列项`() {
        val received = CopyOnWriteArrayList<String>()
        val dispatcher = ConversationDispatcher<String>(
            maxQueueSize = 4,
            targetOf = { privateTarget },
            describe = { it },
            processor = { item ->
                if (item == "bad") {
                    throw IllegalStateException("processor failure")
                }
                received += item
            },
        )

        assertTrue(dispatcher.submit("bad"))
        assertTrue(dispatcher.submit("good"))
        assertTrue(dispatcher.awaitIdle(Duration.ofSeconds(5)))

        assertEquals(listOf("good"), received.toList())
    }

    private fun fixture(
        maxQueueSize: Int = 256,
        listener: (MessageEvent) -> Unit = {},
    ): Fixture {
        val clock = MutableClock()
        val eventBus = EventBusImpl()
        val registry = BotRegistry(eventBus, clock)
        val deduplicator = Deduplicator(clock = clock)
        val membership = ConversationMembership(clock = clock)
        val adapter = FakeBotAdapter()
        lateinit var pipeline: MessagePipeline
        val connection = registry.openConnection("adapter-qq", adapter) {
            pipeline.publish(it)
        }
        pipeline = MessagePipeline(
            eventBus = eventBus,
            botRegistry = registry,
            deduplicator = deduplicator,
            membership = membership,
            maxQueueSize = maxQueueSize,
        )
        eventBus.subscribe(MessageEvent::class.java) { listener(it) }
        connection.registerBot(firstBot, "Yuuka")
        adapter.start(connection)

        return Fixture(
            clock = clock,
            eventBus = eventBus,
            registry = registry,
            deduplicator = deduplicator,
            membership = membership,
            connection = connection,
            adapter = adapter,
            pipeline = pipeline,
        )
    }

    private fun event(
        messageId: String,
        target: MessageTarget = group,
        sourceBot: BotId = firstBot,
        message: Message = Message.text("hello"),
    ): MessageEvent = MessageEvent(
        sourceBotId = sourceBot,
        target = target,
        message = message,
        messageId = MessageId.parse(messageId),
        senderId = UserId.parse("qq:42"),
        senderName = "Alice",
        occurredAt = Instant.parse("2026-12-19T10:00:00Z"),
    )

    private fun captureWarnings(
        loggerClass: Class<*>,
        block: () -> Unit,
    ): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(loggerClass) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }

        return appender.list.toList()
    }

    private data class Fixture(
        val clock: MutableClock,
        val eventBus: EventBusImpl,
        val registry: BotRegistry,
        val deduplicator: Deduplicator,
        val membership: ConversationMembership,
        val connection: AdapterConnection,
        val adapter: FakeBotAdapter,
        val pipeline: MessagePipeline,
    )
}
