package io.github.motomeri.yuukabot.api.adapter

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotInfo
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendFailure
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdapterContractTest {

    private val capabilities = AdapterCapabilities(
        supportedSegments = setOf(CommonSegmentTypes.TEXT),
        stableMessageId = false,
        maxTextLength = 200,
        supportsRecall = true,
    )

    @Test
    fun `能力快照保留默认值与显式声明`() {
        val defaults = AdapterCapabilities(setOf(CommonSegmentTypes.TEXT))

        assertTrue(defaults.stableMessageId)
        assertNull(defaults.maxTextLength)
        assertFalse(defaults.supportsRecall)
        assertEquals(setOf(CommonSegmentTypes.TEXT), capabilities.supportedSegments)
        assertFalse(capabilities.stableMessageId)
        assertEquals(200, capabilities.maxTextLength)
        assertTrue(capabilities.supportsRecall)
    }

    @Test
    fun `适配器提供者可创建并启动适配器且关闭幂等`() {
        val adapter = FakeAdapter(capabilities)
        val provider = AdapterProvider { adapter }
        val created = provider.create()

        created.start(object : AdapterHost {
            override val connectionId: String = "connection-1"
            override fun registerBot(botId: BotId, displayName: String) = Unit
            override fun unregisterBot(botId: BotId) = Unit
            override fun publish(event: MessageEvent) = Unit
        })
        created.close()
        created.close()

        assertEquals("qq", created.platform)
        assertEquals(2, adapter.closeCount)
        assertEquals(SendCheck.Allowed, created.checkSend(BotId.parse("qq:1"), target))
    }

    @Test
    fun `发送结果可表达成功, 部分成功与带原因的失败`() {
        val text = Message.text("hello").segments.single()
        val sent = SendResult.Sent(null)
        val partial = SendResult.PartiallySent(
            sent = listOf(text),
            failed = emptyList(),
            reason = SendFailure.TOO_LONG,
        )
        val cause = IllegalStateException("platform down")
        val failed = SendResult.Failed(
            reason = SendFailure.PLATFORM_ERROR,
            message = "unavailable",
            cause = cause,
        )

        assertNull(sent.messageId)
        assertEquals(listOf(text), partial.sent)
        assertEquals(SendFailure.TOO_LONG, partial.reason)
        assertEquals(SendFailure.PLATFORM_ERROR, failed.reason)
        assertEquals(cause, failed.cause)
        assertEquals(
            setOf(
                SendFailure.UNSUPPORTED_SEGMENT,
                SendFailure.TOO_LONG,
                SendFailure.BOT_OFFLINE,
                SendFailure.NOT_SENDABLE,
                SendFailure.RATE_LIMITED,
                SendFailure.PLATFORM_ERROR,
                SendFailure.TIMEOUT,
                SendFailure.INVALID_TARGET,
            ),
            SendFailure.entries.toSet(),
        )
    }

    @Test
    fun `拒绝预检携带原因与可选说明`() {
        val denied = SendCheck.Denied(SendFailure.NOT_SENDABLE, "muted")

        assertEquals(SendFailure.NOT_SENDABLE, denied.reason)
        assertEquals("muted", denied.message)
        assertNull(SendCheck.Denied(SendFailure.INVALID_TARGET).message)
    }

    @Test
    fun `Bot 信息由 BotId 派生平台且保留连接身份`() {
        val connectedAt = Instant.parse("2026-12-19T10:00:00Z")
        val info = BotInfo(
            botId = BotId.parse("qq:10000"),
            displayName = "Yuuka",
            online = true,
            adapterPluginId = "adapter-qq",
            connectionId = "connection-1",
            capabilities = capabilities,
            connectedAt = connectedAt,
        )

        assertEquals("qq", info.platform)
        assertEquals("qq:10000", info.botId.toString())
        assertEquals("adapter-qq", info.adapterPluginId)
        assertEquals("connection-1", info.connectionId)
        assertEquals(connectedAt, info.connectedAt)
        assertTrue(info.online)
    }

    private val target = MessageTarget.Private(UserId.parse("qq:42"))

    private class FakeAdapter(
        override val capabilities: AdapterCapabilities,
    ) : BotAdapter {
        override val platform: String = "qq"
        var closeCount: Int = 0

        override fun start(host: AdapterHost) = Unit

        override fun checkSend(botId: BotId, target: MessageTarget): SendCheck =
            SendCheck.Allowed

        override fun send(
            botId: BotId,
            target: MessageTarget,
            message: Message,
        ): SendResult = SendResult.Sent(null)

        override fun close() {
            closeCount += 1
        }
    }
}
