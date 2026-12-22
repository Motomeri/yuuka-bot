package io.github.motomeri.yuukabot.core.message

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.api.message.UnknownMessageSegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class MessageFingerprintTest {

    private val mapper = JsonMapper.builder().build()
    private val customType = NamespacedIdentifier("example", "payload")

    @Test
    fun `指纹为 64 位小写十六进制且对同一消息稳定`() {
        val message = Message.of(TextSegment("hello"), TextSegment(" world"))

        val first = MessageFingerprint.sha256(message)
        val second = MessageFingerprint.sha256(Message.text("hello").segments.first().let {
            Message.of(it, TextSegment(" world"))
        })

        assertTrue(Regex("^[0-9a-f]{64}$").matches(first))
        assertEquals(first, second)
    }

    @Test
    fun `对象字段书写顺序不影响指纹`() {
        val first = customMessage("""{"a":1,"nested":{"z":true,"a":"value"}}""")
        val second = customMessage("""{"nested":{"a":"value","z":true},"a":1}""")

        assertEquals(MessageFingerprint.sha256(first), MessageFingerprint.sha256(second))
    }

    @Test
    fun `数组顺序与消息段顺序都会影响指纹`() {
        val arrayOne = customMessage("""{"list":[1,2]}""")
        val arrayTwo = customMessage("""{"list":[2,1]}""")
        val textOne = Message.of(TextSegment("a"), TextSegment("b"))
        val textTwo = Message.of(TextSegment("b"), TextSegment("a"))

        assertNotEquals(MessageFingerprint.sha256(arrayOne), MessageFingerprint.sha256(arrayTwo))
        assertNotEquals(MessageFingerprint.sha256(textOne), MessageFingerprint.sha256(textTwo))
    }

    @Test
    fun `类型或内容变化会产生不同指纹`() {
        val text = Message.text("same")
        val unknown = Message.of(
            UnknownMessageSegment(
                NamespacedIdentifier("example", "text"),
                objectNode("""{"text":"same"}"""),
            ),
        )
        val otherType = Message.of(
            UnknownMessageSegment(
                NamespacedIdentifier("example", "other"),
                objectNode("""{"text":"same"}"""),
            ),
        )
        val differentText = Message.text("different")

        assertNotEquals(MessageFingerprint.sha256(text), MessageFingerprint.sha256(otherType))
        assertNotEquals(MessageFingerprint.sha256(unknown), MessageFingerprint.sha256(otherType))
        assertNotEquals(MessageFingerprint.sha256(text), MessageFingerprint.sha256(differentText))
    }

    private fun customMessage(rawPayload: String): Message =
        Message.of(UnknownMessageSegment(customType, objectNode(rawPayload)))

    private fun objectNode(raw: String): ObjectNode =
        mapper.readTree(raw) as ObjectNode
}
