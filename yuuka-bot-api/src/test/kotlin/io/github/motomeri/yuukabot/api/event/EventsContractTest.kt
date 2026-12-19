package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EventsContractTest {

    private val occurredAt = Instant.parse("2026-12-19T10:00:00Z")
    private val botId = BotId.parse("qq:10000")
    private val user = UserId.parse("qq:42")
    private val target = MessageTarget.Private(user)

    @Test
    fun `预置事件类型均位于 common 命名空间`() {
        assertEquals("common:message.received", CommonEventTypes.MESSAGE_RECEIVED.toString())
        assertEquals("common:message.recalled", CommonEventTypes.MESSAGE_RECALLED.toString())
        assertEquals("common:bot.online", CommonEventTypes.BOT_ONLINE.toString())
        assertEquals("common:bot.offline", CommonEventTypes.BOT_OFFLINE.toString())
        assertEquals("common:host.ready", CommonEventTypes.HOST_READY.toString())
        assertEquals("common:config.changed", CommonEventTypes.CONFIG_CHANGED.toString())
    }

    @Test
    fun `消息事件保留内容元数据并由目标派生平台`() {
        val event = MessageEvent(
            sourceBotId = botId,
            target = target,
            message = Message.text("hello"),
            messageId = MessageId.parse("qq:m-1"),
            senderId = user,
            senderName = "Alice",
            attributes = mapOf("trace" to "abc"),
            occurredAt = occurredAt,
        )

        assertEquals(CommonEventTypes.MESSAGE_RECEIVED, event.typeId)
        assertEquals("qq", event.platform)
        assertEquals(occurredAt, event.occurredAt)
        assertEquals(mapOf("trace" to "abc"), event.attributes)
        assertEquals("hello", event.message.toPlainText())
    }

    @Test
    fun `消息事件允许缺失消息 ID 与发送者名并填充默认时间`() {
        val event = MessageEvent(
            sourceBotId = botId,
            target = target,
            message = Message.text("hello"),
            messageId = null,
            senderId = user,
            senderName = null,
        )

        assertNull(event.messageId)
        assertNull(event.senderName)
        assertEquals(emptyMap(), event.attributes)
        assertEquals(CommonEventTypes.MESSAGE_RECEIVED, event.typeId)
    }

    @Test
    fun `撤回事件允许未知操作者`() {
        val event = MessageRecalledEvent(
            sourceBotId = botId,
            target = target,
            messageId = MessageId.parse("qq:m-1"),
            occurredAt = occurredAt,
        )

        assertNull(event.operatorId)
        assertEquals(CommonEventTypes.MESSAGE_RECALLED, event.typeId)
        assertEquals(occurredAt, event.occurredAt)
    }

    @Test
    fun `生命周期事件携带对应 Bot 标识与原因`() {
        val ready = HostReadyEvent(occurredAt)
        val online = BotOnlineEvent(botId, occurredAt)
        val offline = BotOfflineEvent(botId, reason = "connection closed", occurredAt = occurredAt)

        assertEquals(CommonEventTypes.HOST_READY, ready.typeId)
        assertEquals(CommonEventTypes.BOT_ONLINE, online.typeId)
        assertEquals(botId, online.botId)
        assertEquals(CommonEventTypes.BOT_OFFLINE, offline.typeId)
        assertEquals("connection closed", offline.reason)
    }

    @Test
    fun `自定义事件可直接实现接口并声明自己的类型 ID`() {
        val event = PokeEvent(botId, target, user, occurredAt)

        assertEquals("qq:poke", event.typeId.toString())
        assertEquals(occurredAt, event.occurredAt)
    }

    private data class PokeEvent(
        val sourceBotId: BotId,
        val target: MessageTarget,
        val senderId: UserId,
        override val occurredAt: Instant,
    ) : BotEvent {
        override val typeId: NamespacedIdentifier =
            NamespacedIdentifier("qq", "poke")
    }
}
