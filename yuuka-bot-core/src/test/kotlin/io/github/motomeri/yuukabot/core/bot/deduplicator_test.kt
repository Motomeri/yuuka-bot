package io.github.motomeri.yuukabot.core.bot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.api.message.UnknownMessageSegment
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class DeduplicatorTest {

    private val clock = MutableClock()
    private val group = MessageTarget.Group(GroupId.parse("qq:100"))
    private val otherGroup = MessageTarget.Group(GroupId.parse("qq:200"))
    private val bot = BotId.parse("qq:10001")
    private val sender = UserId.parse("qq:42")
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `稳定消息 ID 在窗口内只首发一次`() {
        val deduplicator = deduplicator()
        val event = event(messageId = "qq:m-1")

        assertFalse(deduplicator.isDuplicate(event))
        assertTrue(deduplicator.isDuplicate(event))
        assertTrue(deduplicator.isDuplicate(event.copy(sourceBotId = BotId.parse("qq:10002"))))
        assertEquals(2, deduplicator.duplicateCount)
        assertEquals(1, deduplicator.trackedSize())
    }

    @Test
    fun `登记凭证可撤销并允许同一消息重新登记`() {
        val deduplicator = deduplicator()
        val event = event(messageId = "qq:m-retry")

        val firstClaim = assertNotNull(deduplicator.claim(event))
        assertNull(deduplicator.claim(event))
        assertTrue(deduplicator.release(firstClaim))
        assertFalse(deduplicator.release(firstClaim))

        val retryClaim = assertNotNull(deduplicator.claim(event))
        assertNull(deduplicator.claim(event))
        assertEquals(2, deduplicator.duplicateCount)
        assertTrue(deduplicator.release(retryClaim))
        assertEquals(0, deduplicator.trackedSize())
    }

    @Test
    fun `过期替换后旧凭证不能撤销新登记`() {
        val deduplicator = deduplicator(window = Duration.ofSeconds(30))
        val event = event(messageId = "qq:m-replaced")
        val oldClaim = assertNotNull(deduplicator.claim(event))
        clock.advance(Duration.ofSeconds(30))
        val newClaim = assertNotNull(deduplicator.claim(event))

        assertFalse(deduplicator.release(oldClaim))
        assertTrue(deduplicator.isDuplicate(event))
        assertEquals(1, deduplicator.duplicateCount)
        assertTrue(deduplicator.release(newClaim))
    }

    @Test
    fun `消息 ID 只在同一目标内比较`() {
        val deduplicator = deduplicator()

        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:m-1")))
        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:m-1", target = otherGroup)))
        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:m-2")))
        assertEquals(0, deduplicator.duplicateCount)
    }

    @Test
    fun `稳定消息 ID 相同即视为重复而不比较内容`() {
        val deduplicator = deduplicator()

        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:m-1", message = Message.text("one"))))
        assertTrue(deduplicator.isDuplicate(event(messageId = "qq:m-1", message = Message.text("two"))))
    }

    @Test
    fun `缺失消息 ID 时按规范内容哈希去重`() {
        val deduplicator = deduplicator()
        val type = NamespacedIdentifier("example", "payload")
        val first = unknownMessage(type, """{"a":1,"nested":{"z":true,"a":"value"}}""")
        val reordered = unknownMessage(type, """{"nested":{"a":"value","z":true},"a":1}""")
        val changed = unknownMessage(type, """{"a":2,"nested":{"z":true,"a":"value"}}""")

        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = first)))
        assertTrue(deduplicator.isDuplicate(event(messageId = null, message = reordered)))
        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = changed)))
        assertEquals(1, deduplicator.duplicateCount)
    }

    @Test
    fun `内容哈希区分数组顺序与消息段结构`() {
        val deduplicator = deduplicator()
        val type = NamespacedIdentifier("example", "payload")
        val arrayOne = unknownMessage(type, """{"list":[1,2]}""")
        val arrayTwo = unknownMessage(type, """{"list":[2,1]}""")
        val joined = Message.of(TextSegment("ab"))
        val split = Message.of(TextSegment("a"), TextSegment("b"))

        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = arrayOne)))
        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = arrayTwo)))
        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = joined)))
        assertFalse(deduplicator.isDuplicate(event(messageId = null, message = split)))
        assertEquals(0, deduplicator.duplicateCount)
    }

    @Test
    fun `窗口到期后同一键可重新进入且重复访问不顺延过期时间`() {
        val deduplicator = deduplicator(window = Duration.ofSeconds(30))
        val event = event(messageId = "qq:m-1")

        assertFalse(deduplicator.isDuplicate(event))
        clock.advance(Duration.ofSeconds(29))
        assertTrue(deduplicator.isDuplicate(event))
        clock.advance(Duration.ofSeconds(1))
        assertFalse(deduplicator.isDuplicate(event))
        assertEquals(1, deduplicator.duplicateCount)
    }

    @Test
    fun `超过容量时淘汰最久未访问的键`() {
        val deduplicator = deduplicator(capacity = 2, cleanupInterval = 100)
        val a = event(messageId = "qq:a")
        val b = event(messageId = "qq:b")
        val c = event(messageId = "qq:c")

        assertFalse(deduplicator.isDuplicate(a))
        assertFalse(deduplicator.isDuplicate(b))
        assertTrue(deduplicator.isDuplicate(a))
        assertFalse(deduplicator.isDuplicate(c))
        assertEquals(2, deduplicator.trackedSize())

        assertTrue(deduplicator.isDuplicate(a))
        assertFalse(deduplicator.isDuplicate(b))
        assertEquals(2, deduplicator.trackedSize())
    }

    @Test
    fun `主动清理只移除过期记录并返回数量`() {
        val deduplicator = deduplicator(window = Duration.ofSeconds(30), cleanupInterval = 100)
        val a = event(messageId = "qq:a")
        val b = event(messageId = "qq:b")
        assertFalse(deduplicator.isDuplicate(a))
        assertFalse(deduplicator.isDuplicate(b))

        clock.advance(Duration.ofSeconds(30))
        assertEquals(2, deduplicator.purgeExpired())
        assertEquals(0, deduplicator.trackedSize())
        assertFalse(deduplicator.isDuplicate(a))
        assertEquals(1, deduplicator.trackedSize())
    }

    @Test
    fun `到达清理间隔时自动清除过期项`() {
        val deduplicator = deduplicator(window = Duration.ofSeconds(30), cleanupInterval = 2)
        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:a")))
        clock.advance(Duration.ofSeconds(30))

        assertFalse(deduplicator.isDuplicate(event(messageId = "qq:b")))
        assertEquals(1, deduplicator.trackedSize())
    }

    @Test
    fun `并发检查同一消息只有一个首发者`() {
        val deduplicator = Deduplicator(
            window = Duration.ofSeconds(30),
            capacity = 100,
            clock = Clock.fixed(Instant.parse("2026-12-19T10:00:00Z"), java.time.ZoneOffset.UTC),
        )
        val event = event(messageId = "qq:same")
        val threadCount = 16
        val ready = CountDownLatch(threadCount)
        val start = CountDownLatch(1)
        val firstSeen = AtomicInteger()
        val pool = Executors.newFixedThreadPool(threadCount)

        repeat(threadCount) {
            pool.execute {
                ready.countDown()
                start.await()
                if (!deduplicator.isDuplicate(event)) {
                    firstSeen.incrementAndGet()
                }
            }
        }

        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, firstSeen.get())
        assertEquals(threadCount - 1L, deduplicator.duplicateCount)
        assertEquals(1, deduplicator.trackedSize())
    }

    @Test
    fun `去重丢弃记录 info 日志且不写入消息正文`() {
        val deduplicator = deduplicator()
        val events = captureInfo {
            val event = event(messageId = "qq:m-1", message = Message.text("secret-body"))
            deduplicator.isDuplicate(event)
            deduplicator.isDuplicate(event)
        }

        val log = events.single()
        assertEquals(Level.INFO, log.level)
        assertTrue(log.formattedMessage.contains("qq:m-1"))
        assertTrue(log.formattedMessage.contains("qq:100"))
        assertFalse(log.formattedMessage.contains("secret-body"))
    }

    @Test
    fun `非法去重参数被拒绝`() {
        assertFailsWith<IllegalArgumentException> { deduplicator(window = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { deduplicator(window = Duration.ofSeconds(-1)) }
        assertFailsWith<IllegalArgumentException> { deduplicator(capacity = 0) }
        assertFailsWith<IllegalArgumentException> { deduplicator(cleanupInterval = 0) }
    }

    private fun deduplicator(
        window: Duration = Duration.ofSeconds(30),
        capacity: Int = 10_000,
        cleanupInterval: Int = 256,
    ): Deduplicator = Deduplicator(
        window = window,
        capacity = capacity,
        clock = clock,
        cleanupInterval = cleanupInterval,
    )

    private fun event(
        messageId: String?,
        message: Message = Message.text("hello"),
        target: MessageTarget = group,
    ): MessageEvent = MessageEvent(
        sourceBotId = bot,
        target = target,
        message = message,
        messageId = messageId?.let(MessageId::parse),
        senderId = sender,
        senderName = "Alice",
        occurredAt = clock.instant(),
    )

    private fun unknownMessage(
        type: NamespacedIdentifier,
        rawPayload: String,
    ): Message = Message.of(
        UnknownMessageSegment(type, mapper.readTree(rawPayload) as ObjectNode),
    )

    private fun captureInfo(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(Deduplicator::class.java) as Logger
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
}
