package io.github.motomeri.yuukabot.core.bot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.ChannelId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendFailure
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.message.AtSegment
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageSegment
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.testsupport.CheckRequest
import io.github.motomeri.yuukabot.core.testsupport.FakeBotAdapter
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import io.github.motomeri.yuukabot.core.testsupport.SendRequest
import org.slf4j.LoggerFactory
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SendRouterTest {

    private val privateTarget = MessageTarget.Private(UserId.parse("qq:42"))
    private val group = MessageTarget.Group(GroupId.parse("qq:100"))
    private val channel = MessageTarget.Channel(ChannelId.parse("discord:300"))

    @Test
    fun `私聊没有同平台在线 Bot 时返回 BOT_OFFLINE`() {
        val fixture = Fixture()
        val result = fixture.botBus.send(privateTarget, Message.text("hello"))

        assertEquals(SendFailure.BOT_OFFLINE, assertIs<SendResult.Failed>(result).reason)

        val discord = fixture.addBot("discord:20001")
        val again = fixture.botBus.send(privateTarget, Message.text("hello"))

        assertEquals(SendFailure.BOT_OFFLINE, assertIs<SendResult.Failed>(again).reason)
        assertTrue(discord.adapter.checkRequests.isEmpty())
        assertTrue(discord.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `私聊过滤预检拒绝的 Bot 并只向允许的 Bot 发送`() {
        val fixture = Fixture()
        val denied = fixture.addBot("qq:10001")
        denied.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.NOT_SENDABLE, "muted")
        }
        val allowed = fixture.addBot("qq:10002")
        val expectedId = MessageId.parse("qq:sent-1")
        allowed.adapter.sendHandler = { _, _, _ -> SendResult.Sent(expectedId) }
        val message = Message.text("hello")

        val result = fixture.botBus.send(privateTarget, message)

        assertEquals(SendResult.Sent(expectedId), result)
        assertTrue(denied.adapter.sendRequests.isEmpty())
        assertEquals(
            listOf(CheckRequest(denied.botId, privateTarget)),
            denied.adapter.checkRequests.toList(),
        )
        assertEquals(
            listOf(CheckRequest(allowed.botId, privateTarget)),
            allowed.adapter.checkRequests.toList(),
        )
        assertEquals(
            listOf(SendRequest(allowed.botId, privateTarget, message)),
            allowed.adapter.sendRequests.toList(),
        )
    }

    @Test
    fun `所有在线 Bot 明确拒绝时保留首个具体原因且不发送`() {
        val fixture = Fixture()
        val first = fixture.addBot("qq:10001")
        first.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.RATE_LIMITED, "muted first")
        }
        val second = fixture.addBot("qq:10002")
        second.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.NOT_SENDABLE, "muted second")
        }

        val result = fixture.botBus.send(privateTarget, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.RATE_LIMITED, failed.reason)
        assertEquals("muted first", failed.message)
        assertTrue(first.adapter.sendRequests.isEmpty())
        assertTrue(second.adapter.sendRequests.isEmpty())
        assertEquals(1, first.adapter.checkRequests.size)
        assertEquals(1, second.adapter.checkRequests.size)
    }

    @Test
    fun `私聊在全部允许且支持消息的候选间随机选择`() {
        val fixture = Fixture(random = Random(1234))
        val first = fixture.addBot("qq:10001")
        val second = fixture.addBot("qq:10002")
        val discord = fixture.addBot("discord:20001")
        val denied = fixture.addBot("qq:10003")
        denied.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.NOT_SENDABLE)
        }

        repeat(80) {
            assertIs<SendResult.Sent>(
                fixture.botBus.send(privateTarget, Message.text("hello")),
            )
        }

        val firstCount = first.adapter.sendRequests.size
        val secondCount = second.adapter.sendRequests.size
        assertEquals(80, firstCount + secondCount)
        assertTrue(firstCount > 0)
        assertTrue(secondCount > 0)
        assertTrue(discord.adapter.sendRequests.isEmpty())
        assertTrue(denied.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `候选不支持全部消息段时返回 UNSUPPORTED_SEGMENT 且不发送`() {
        val fixture = Fixture()
        val bot = fixture.addBot(
            "qq:10001",
            AdapterCapabilities(setOf(CommonSegmentTypes.TEXT)),
        )
        val message = Message.of(
            TextSegment("hello"),
            AtSegment(UserId.parse("qq:42")),
        )

        val result = fixture.botBus.send(privateTarget, message)

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.UNSUPPORTED_SEGMENT, failed.reason)
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `混合能力候选中只选择支持全部消息段的 Bot`() {
        val fixture = Fixture()
        val textOnly = fixture.addBot(
            "qq:10001",
            AdapterCapabilities(setOf(CommonSegmentTypes.TEXT)),
        )
        val rich = fixture.addBot(
            "qq:10002",
            AdapterCapabilities(setOf(CommonSegmentTypes.TEXT, CommonSegmentTypes.AT)),
        )
        val message = Message.of(
            TextSegment("hello "),
            AtSegment(UserId.parse("qq:42")),
        )

        val result = fixture.botBus.send(privateTarget, message)

        assertIs<SendResult.Sent>(result)
        assertTrue(textOnly.adapter.sendRequests.isEmpty())
        assertEquals(
            listOf(SendRequest(rich.botId, privateTarget, message)),
            rich.adapter.sendRequests.toList(),
        )
    }

    @Test
    fun `群聊没有观察记录时返回 INVALID_TARGET`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")

        val result = fixture.botBus.send(group, Message.text("hello"))

        assertEquals(SendFailure.INVALID_TARGET, assertIs<SendResult.Failed>(result).reason)
        assertTrue(bot.adapter.checkRequests.isEmpty())
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `群聊成员观察到期后返回 INVALID_TARGET`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")
        fixture.membership.observe(group, bot.botId)
        fixture.clock.advance(Duration.ofMinutes(10))

        val result = fixture.botBus.send(group, Message.text("hello"))

        assertEquals(SendFailure.INVALID_TARGET, assertIs<SendResult.Failed>(result).reason)
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `群聊只从被观察且在线且预检允许的 Bot 中发送`() {
        val fixture = Fixture()
        val observedAllowed = fixture.addBot("qq:10001")
        val onlineUnobserved = fixture.addBot("qq:10002")
        val observedOffline = fixture.addBot("qq:10003")
        val observedDenied = fixture.addBot("qq:10004")
        fixture.membership.observe(group, observedAllowed.botId)
        fixture.membership.observe(group, observedOffline.botId)
        fixture.membership.observe(group, observedDenied.botId)
        observedOffline.connection.unregisterBot(observedOffline.botId)
        observedDenied.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.NOT_SENDABLE)
        }
        val message = Message.text("hello")

        val result = fixture.botBus.send(group, message)

        assertIs<SendResult.Sent>(result)
        assertEquals(
            listOf(SendRequest(observedAllowed.botId, group, message)),
            observedAllowed.adapter.sendRequests.toList(),
        )
        assertTrue(onlineUnobserved.adapter.checkRequests.isEmpty())
        assertTrue(onlineUnobserved.adapter.sendRequests.isEmpty())
        assertTrue(observedOffline.adapter.checkRequests.isEmpty())
        assertTrue(observedOffline.adapter.sendRequests.isEmpty())
        assertEquals(1, observedDenied.adapter.checkRequests.size)
        assertTrue(observedDenied.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `群聊观察到但全部离线时返回 NOT_SENDABLE`() {
        val fixture = Fixture()
        val offline = fixture.addBot("qq:10001")
        fixture.membership.observe(group, offline.botId)
        offline.connection.unregisterBot(offline.botId)

        val result = fixture.botBus.send(group, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.NOT_SENDABLE, failed.reason)
        assertEquals("Observed Bots are offline or no longer registered", failed.message)
        assertTrue(offline.adapter.checkRequests.isEmpty())
        assertTrue(offline.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `群聊观察到在线 Bot 但全部预检拒绝时返回 NOT_SENDABLE`() {
        val fixture = Fixture()
        val denied = fixture.addBot("qq:10001")
        fixture.membership.observe(group, denied.botId)
        denied.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.NOT_SENDABLE, "no permission")
        }

        val result = fixture.botBus.send(group, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.NOT_SENDABLE, failed.reason)
        assertEquals("no permission", failed.message)
        assertEquals(1, denied.adapter.checkRequests.size)
        assertTrue(denied.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `频道使用与群聊相同的成员观察路由`() {
        val fixture = Fixture()
        val bot = fixture.addBot("discord:30001")
        fixture.membership.observe(channel, bot.botId)
        val message = Message.text("hello")

        val result = fixture.botBus.send(channel, message)

        assertIs<SendResult.Sent>(result)
        assertEquals(
            listOf(SendRequest(bot.botId, channel, message)),
            bot.adapter.sendRequests.toList(),
        )
    }

    @Test
    fun `sendVia 对未知或离线 Bot 返回 BOT_OFFLINE`() {
        val fixture = Fixture()
        val unknown = fixture.botBus.sendVia(
            BotId.parse("qq:404"),
            privateTarget,
            Message.text("hello"),
        )
        assertEquals(SendFailure.BOT_OFFLINE, assertIs<SendResult.Failed>(unknown).reason)

        val offline = fixture.addBot("qq:10001")
        offline.connection.unregisterBot(offline.botId)
        val result = fixture.botBus.sendVia(
            offline.botId,
            privateTarget,
            Message.text("hello"),
        )

        assertEquals(SendFailure.BOT_OFFLINE, assertIs<SendResult.Failed>(result).reason)
        assertTrue(offline.adapter.checkRequests.isEmpty())
        assertTrue(offline.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `sendVia 对跨平台目标返回 INVALID_TARGET`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")

        val result = fixture.botBus.sendVia(bot.botId, channel, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.INVALID_TARGET, failed.reason)
        assertTrue(failed.message!!.contains("discord"))
        assertTrue(bot.adapter.checkRequests.isEmpty())
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `sendVia 在预检前拒绝不支持的段`() {
        val fixture = Fixture()
        val bot = fixture.addBot(
            "qq:10001",
            AdapterCapabilities(setOf(CommonSegmentTypes.TEXT)),
        )
        val message = Message.of(AtSegment(UserId.parse("qq:42")))

        val result = fixture.botBus.sendVia(bot.botId, privateTarget, message)

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.UNSUPPORTED_SEGMENT, failed.reason)
        assertEquals("common:at", failed.message)
        assertTrue(bot.adapter.checkRequests.isEmpty())
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `sendVia 预检拒绝保留其具体原因与适配器说明`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")
        bot.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.RATE_LIMITED, "rate limited by platform")
        }

        val result = fixture.botBus.sendVia(bot.botId, privateTarget, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.RATE_LIMITED, failed.reason)
        assertEquals("rate limited by platform", failed.message)
        assertEquals(1, bot.adapter.checkRequests.size)
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `sendVia 绕过随机并原样返回成功, 部分成功与失败`() {
        val fixture = Fixture(random = Random(0))
        val chosen = fixture.addBot("qq:10001")
        val other = fixture.addBot("qq:10002")
        var nextResult: SendResult = SendResult.Sent(MessageId.parse("qq:sent-1"))
        chosen.adapter.sendHandler = { _, _, _ -> nextResult }
        val message = Message.text("hello")

        val sent = fixture.botBus.sendVia(chosen.botId, privateTarget, message)
        assertEquals(SendResult.Sent(MessageId.parse("qq:sent-1")), sent)

        val sentSegments = listOf<MessageSegment>(
            TextSegment("hello"),
        )
        val failedSegments = listOf<MessageSegment>(
            TextSegment("world"),
        )
        nextResult = SendResult.PartiallySent(
            sent = sentSegments,
            failed = failedSegments,
            reason = SendFailure.TOO_LONG,
        )
        val partial = fixture.botBus.sendVia(chosen.botId, privateTarget, message)
        assertEquals(nextResult, partial)

        val cause = IllegalStateException("platform down")
        nextResult = SendResult.Failed(
            reason = SendFailure.PLATFORM_ERROR,
            message = "unavailable",
            cause = cause,
        )
        val failed = assertIs<SendResult.Failed>(
            fixture.botBus.sendVia(chosen.botId, privateTarget, message),
        )
        assertEquals(SendFailure.PLATFORM_ERROR, failed.reason)
        assertEquals("unavailable", failed.message)
        assertSame(cause, failed.cause)

        assertEquals(3, chosen.adapter.sendRequests.size)
        assertTrue(other.adapter.checkRequests.isEmpty())
        assertTrue(other.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `随机路由发送失败后不重试也不回退其它 Bot`() {
        val fixture = Fixture()
        val first = fixture.addBot("qq:10001")
        val second = fixture.addBot("qq:10002")
        val failedHandler: (BotId, MessageTarget, Message) -> SendResult = { _, _, _ ->
            SendResult.Failed(SendFailure.PLATFORM_ERROR, "platform down")
        }
        first.adapter.sendHandler = failedHandler
        second.adapter.sendHandler = failedHandler

        val warnings = captureWarnings {
            val result = fixture.botBus.send(privateTarget, Message.text("hello"))
            val failed = assertIs<SendResult.Failed>(result)
            assertEquals(SendFailure.PLATFORM_ERROR, failed.reason)
        }

        assertEquals(1, first.adapter.sendRequests.size + second.adapter.sendRequests.size)
        assertEquals(1, first.adapter.checkRequests.size)
        assertEquals(1, second.adapter.checkRequests.size)
        val warning = warnings.single { it.formattedMessage.contains("Bot send failed") }
        assertEquals(Level.WARN, warning.level)
        assertTrue(warning.formattedMessage.contains("PLATFORM_ERROR"))
    }

    @Test
    fun `适配器预检与发送抛出异常均被隔离并保留 PLATFORM_ERROR 原因`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")
        val precheckCause = IllegalStateException("precheck boom")
        bot.adapter.checkSendHandler = { _, _ -> throw precheckCause }

        val rejected = fixture.botBus.send(privateTarget, Message.text("hello"))

        val precheckFailed = assertIs<SendResult.Failed>(rejected)
        assertEquals(SendFailure.PLATFORM_ERROR, precheckFailed.reason)
        assertEquals("precheck boom", precheckFailed.message)
        assertSame(precheckCause, precheckFailed.cause)
        assertTrue(bot.adapter.sendRequests.isEmpty())

        bot.adapter.checkSendHandler = { _, _ -> SendCheck.Allowed }
        val sendCause = IllegalArgumentException("send boom")
        bot.adapter.sendHandler = { _, _, _ -> throw sendCause }

        val sendFailed = assertIs<SendResult.Failed>(
            fixture.botBus.send(privateTarget, Message.text("hello")),
        )

        assertEquals(SendFailure.PLATFORM_ERROR, sendFailed.reason)
        assertEquals("send boom", sendFailed.message)
        assertSame(sendCause, sendFailed.cause)
        assertEquals(1, bot.adapter.sendRequests.size)
        assertEquals(2, bot.adapter.checkRequests.size)
    }

    @Test
    fun `sendVia 预检抛出异常返回 PLATFORM_ERROR 并携带原因`() {
        val fixture = Fixture()
        val bot = fixture.addBot("qq:10001")
        val cause = IllegalStateException("precheck unavailable")
        bot.adapter.checkSendHandler = { _, _ -> throw cause }

        val result = fixture.botBus.sendVia(bot.botId, privateTarget, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.PLATFORM_ERROR, failed.reason)
        assertEquals("precheck unavailable", failed.message)
        assertSame(cause, failed.cause)
        assertEquals(1, bot.adapter.checkRequests.size)
        assertTrue(bot.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `随机路由忽略预检故障候选并在健康候选中发送`() {
        val fixture = Fixture()
        val broken = fixture.addBot("qq:10001")
        broken.adapter.checkSendHandler = { _, _ ->
            throw IllegalStateException("precheck unavailable")
        }
        val healthy = fixture.addBot("qq:10002")
        val expectedMessageId = MessageId.parse("qq:healthy-out")
        healthy.adapter.sendHandler = { _, _, _ -> SendResult.Sent(expectedMessageId) }
        val message = Message.text("hello")

        val result = fixture.botBus.send(privateTarget, message)

        assertEquals(SendResult.Sent(expectedMessageId), result)
        assertEquals(1, broken.adapter.checkRequests.size)
        assertTrue(broken.adapter.sendRequests.isEmpty())
        assertEquals(1, healthy.adapter.checkRequests.size)
        assertEquals(
            listOf(SendRequest(healthy.botId, privateTarget, message)),
            healthy.adapter.sendRequests.toList(),
        )
    }

    @Test
    fun `随机路由的候选均预检失败且同时存在拒绝时优先报告 PLATFORM_ERROR`() {
        val fixture = Fixture()
        val denied = fixture.addBot("qq:10001")
        denied.adapter.checkSendHandler = { _, _ ->
            SendCheck.Denied(SendFailure.RATE_LIMITED, "slow down")
        }
        val broken = fixture.addBot("qq:10002")
        val cause = IllegalStateException("precheck unavailable")
        broken.adapter.checkSendHandler = { _, _ -> throw cause }

        val result = fixture.botBus.send(privateTarget, Message.text("hello"))

        val failed = assertIs<SendResult.Failed>(result)
        assertEquals(SendFailure.PLATFORM_ERROR, failed.reason)
        assertEquals("precheck unavailable", failed.message)
        assertSame(cause, failed.cause)
        assertTrue(denied.adapter.sendRequests.isEmpty())
        assertTrue(broken.adapter.sendRequests.isEmpty())
    }

    @Test
    fun `BotBus 只暴露在线 Bot 的元数据与能力`() {
        val fixture = Fixture()
        val qq = fixture.addBot("qq:10001")
        val discord = fixture.addBot("discord:20001")
        val expectedQq = fixture.registry.binding(qq.botId)!!.info
        val expectedDiscord = fixture.registry.binding(discord.botId)!!.info

        assertEquals(listOf(expectedQq, expectedDiscord), fixture.botBus.bots())
        assertEquals(expectedQq, fixture.botBus.bot(qq.botId))
        assertEquals(qq.adapter.capabilities, fixture.botBus.capabilities(qq.botId))

        qq.connection.unregisterBot(qq.botId)

        assertNull(fixture.botBus.bot(qq.botId))
        assertNull(fixture.botBus.capabilities(qq.botId))
        assertEquals(listOf(expectedDiscord), fixture.botBus.bots())
    }

    private fun captureWarnings(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(SendRouter::class.java) as Logger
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

    private class Fixture(
        random: Random = Random(0),
    ) {
        val clock = MutableClock()
        val registry = BotRegistry(EventBusImpl(), clock)
        val membership = ConversationMembership(clock = clock)
        val router = SendRouter(registry, membership, random)
        val botBus = BotBusImpl(registry, router)
        private var botCounter = 1

        fun addBot(rawId: String, capabilities: AdapterCapabilities? = null): RegisteredBot {
            val botId = BotId.parse(rawId)
            val adapter = FakeBotAdapter(platform = botId.value.namespace).also {
                if (capabilities != null) {
                    it.capabilities = capabilities
                }
            }
            val connection = registry.openConnection("adapter-${botId.value.namespace}", adapter) {}
            adapter.start(connection)
            connection.registerBot(botId, "Bot ${botCounter++}")
            return RegisteredBot(botId, adapter, connection)
        }
    }

    private data class RegisteredBot(
        val botId: BotId,
        val adapter: FakeBotAdapter,
        val connection: AdapterConnection,
    )
}
