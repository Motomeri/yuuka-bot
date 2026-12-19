package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BotIdentifiersTest {

    @Test
    fun `BotId 可解析并保持稳定文本`() {
        val botId = BotId.parse("qq:12345678")

        assertEquals(BotId(NamespacedIdentifier("qq", "12345678")), botId)
        assertEquals("qq:12345678", botId.toString())
        assertEquals("qq", botId.value.namespace)
    }

    @Test
    fun `用户, 群与频道标识均从命名空间文本派生`() {
        assertEquals("qq:user-1", UserId.parse("qq:user-1").toString())
        assertEquals("qq:group-1", GroupId.parse("qq:group-1").toString())
        assertEquals("discord:channel-1", ChannelId.parse("discord:channel-1").toString())
        assertEquals("qq:message-1", MessageId.parse("qq:message-1").toString())
    }

    @Test
    fun `所有强类型标识均拒绝非法文本`() {
        assertFailsWith<IllegalArgumentException> { BotId.parse("qq") }
        assertFailsWith<IllegalArgumentException> { UserId.parse("QQ:1") }
        assertFailsWith<IllegalArgumentException> { GroupId.parse("qq:") }
        assertFailsWith<IllegalArgumentException> { ChannelId.parse("qq:1:2") }
        assertFailsWith<IllegalArgumentException> { MessageId.parse("qq:bad id") }
    }
}
