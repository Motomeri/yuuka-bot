package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.bot.ChannelId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class MessageModelTest {

    private val mapper = JsonMapper.builder().build()
    private val alice = UserId.parse("qq:alice")
    private val bob = UserId.parse("qq:bob")

    @Test
    fun `内置消息段输出约定字段且省略空的可选字段`() {
        val unknownPayload = jsonObject("""{"custom":[1,true],"nested":{"name":"Yuuka"}}""")

        val payloads = mapOf(
            TextSegment("hello") to """{"text":"hello"}""",
            AtSegment(alice) to """{"target":"qq:alice"}""",
            AtSegment(alice, "Alice") to
                """{"target":"qq:alice","displayName":"Alice"}""",
            ImageSegment(resourceId = "img-1") to """{"resourceId":"img-1"}""",
            ImageSegment(url = "https://example.invalid/a.png", alt = "avatar") to
                """{"url":"https://example.invalid/a.png","alt":"avatar"}""",
            ReplySegment(MessageId.parse("qq:m-1")) to """{"messageId":"qq:m-1"}""",
            FaceSegment("face-1") to """{"id":"face-1"}""",
            FileSegment(resourceId = "file-1", name = "a.txt", size = 12, mime = "text/plain") to
                """{"resourceId":"file-1","name":"a.txt","size":12,"mime":"text/plain"}""",
            VideoSegment(url = "https://example.invalid/v.mp4", title = "Clip", durationSeconds = 8) to
                """{"url":"https://example.invalid/v.mp4","title":"Clip","durationSeconds":8}""",
            UnknownMessageSegment(NamespacedIdentifier("qq", "custom"), unknownPayload) to
                """{"custom":[1,true],"nested":{"name":"Yuuka"}}""",
        )

        payloads.forEach { (segment, expected) ->
            assertEquals(expected, mapper.writeValueAsString(segment.payload()))
        }
    }

    @Test
    fun `内置类型 ID 与纯文本贡献符合契约`() {
        assertEquals(CommonSegmentTypes.TEXT, TextSegment("x").typeId)
        assertEquals("hello", TextSegment("hello").toPlainText())
        assertEquals("@Alice", AtSegment(alice, "Alice").toPlainText())
        assertEquals("@qq:alice", AtSegment(alice).toPlainText())
        assertEquals("avatar", ImageSegment(url = "u", alt = "avatar").toPlainText())
        assertEquals("", ImageSegment(url = "u").toPlainText())
        assertEquals("", ReplySegment(MessageId.parse("qq:m")).toPlainText())
        assertEquals("", FaceSegment("1").toPlainText())
        assertEquals("a.txt", FileSegment(url = "u", name = "a.txt").toPlainText())
        assertEquals("", FileSegment(url = "u").toPlainText())
        assertEquals("Clip", VideoSegment(url = "u", title = "Clip").toPlainText())
        assertEquals("", VideoSegment(url = "u").toPlainText())
        assertEquals(
            "",
            UnknownMessageSegment(NamespacedIdentifier("qq", "poke"), jsonObject("{}"))
                .toPlainText(),
        )
    }

    @Test
    fun `媒体段必须提供至少一种资源引用`() {
        assertFailsWith<IllegalArgumentException> { ImageSegment() }
        assertFailsWith<IllegalArgumentException> { FileSegment() }
        assertFailsWith<IllegalArgumentException> { VideoSegment() }

        assertEquals(
            CommonSegmentTypes.IMAGE,
            ImageSegment(resourceId = "").typeId,
        )
    }

    @Test
    fun `payload 返回隔离可变数据`() {
        val text = TextSegment("original")
        val exported = text.payload()
        exported.put("text", "changed")

        assertEquals("original", text.payload().get("text").asString())

        val raw = jsonObject("""{"nested":{"value":"original"}}""")
        val unknown = UnknownMessageSegment(NamespacedIdentifier("qq", "custom"), raw)
        val unknownExport = unknown.payload()
        (unknownExport.get("nested") as ObjectNode).put("value", "changed")
        unknownExport.put("extra", true)

        assertEquals(
            """{"nested":{"value":"original"}}""",
            mapper.writeValueAsString(unknown.payload()),
        )
    }

    @Test
    fun `消息拼接纯文本并收集去重后的提及目标`() {
        val message = Message.of(
            TextSegment("Hello "),
            AtSegment(alice, "Alice"),
            TextSegment(" "),
            AtSegment(bob),
            AtSegment(alice, "Again"),
            ReplySegment(MessageId.parse("qq:m-1")),
            ImageSegment(url = "u", alt = "[image]"),
            FaceSegment("1"),
            FileSegment(url = "u", name = "a.txt"),
            VideoSegment(url = "u", title = "Clip"),
            UnknownMessageSegment(NamespacedIdentifier("qq", "poke"), jsonObject("{}")),
        )

        assertEquals("Hello @Alice @qq:bob@Again[image]a.txtClip", message.toPlainText())
        assertEquals(listOf(alice, bob), message.atTargets())
        assertEquals(3, message.segmentsOfType(CommonSegmentTypes.AT).size)
        assertTrue(message.segmentsOfType(NamespacedIdentifier("qq", "absent")).isEmpty())
    }

    @Test
    fun `消息非空并支持工厂构造`() {
        assertFailsWith<IllegalArgumentException> { Message(emptyList()) }
        assertFailsWith<IllegalArgumentException> { Message.of() }

        assertEquals(Message(listOf(TextSegment("hi"))), Message.text("hi"))
        assertEquals(listOf(TextSegment("hi")), Message.text("hi").segments)
        assertEquals(CommonSegmentTypes.TEXT, Message.text("").segments.single().typeId)
    }

    @Test
    fun `消息构造保存原列表的不可变快照`() {
        val source = mutableListOf<MessageSegment>(TextSegment("original"))

        val message = Message(source)
        source += TextSegment("appended later")

        assertEquals(listOf<MessageSegment>(TextSegment("original")), message.segments)
        assertEquals("original", message.toPlainText())
        assertFailsWith<UnsupportedOperationException> {
            @Suppress("UNCHECKED_CAST")
            (message.segments as MutableList<MessageSegment>).add(TextSegment("mutated"))
        }
        assertEquals(Message(listOf(TextSegment("original"))), message.copy())
        assertEquals(
            "Message(segments=[${TextSegment("original")}])",
            message.toString(),
        )
    }

    @Test
    fun `消息 JSON 使用段信封且与消息对象隔离`() {
        val message = Message.of(
            TextSegment("hi"),
            AtSegment(alice, "Alice"),
            UnknownMessageSegment(
                NamespacedIdentifier("qq", "poke"),
                jsonObject("""{"count":2}"""),
            ),
        )

        val json = message.toJson()
        assertEquals(
            """{"segments":[{"type":"common:text","payload":{"text":"hi"}},{"type":"common:at","payload":{"target":"qq:alice","displayName":"Alice"}},{"type":"qq:poke","payload":{"count":2}}]}""",
            mapper.writeValueAsString(json),
        )

        val firstPayload = json.get("segments").get(0).get("payload") as ObjectNode
        firstPayload.put("text", "changed")
        assertEquals("hi", (message.segments.first() as TextSegment).text)

        val unknownEnvelope = (message.segments.last() as UnknownMessageSegment).toJson()
        assertEquals("qq:poke", unknownEnvelope.get("type").asString())
        assertTrue(unknownEnvelope.get("payload").isObject)
        assertFalse(unknownEnvelope.has("messageId"))
    }

    @Test
    fun `ObjectNode 编码后的可变修改不会穿透回消息`() {
        val message = Message.text("stable")
        val encoded = message.toJson()
        (encoded.get("segments").get(0).get("payload") as ObjectNode).put("text", "changed")

        assertEquals("stable", mappedMessageText(message))
        assertEquals("""{"text":"stable"}""", mapper.writeValueAsString(message.toJson().get("segments").get(0).get("payload")))
    }

    @Test
    fun `消息段扩展函数委托给规范编码器`() {
        assertEquals(TextSegment("hello"), "hello".toTextSegment())
        assertEquals(AtSegment(alice, "Alice"), alice.toAtSegment("Alice"))
        assertEquals(AtSegment(alice), alice.toAtSegment())

        val segment: MessageSegment = TextSegment("hello")
        val encoded = segment.toJson()
        assertEquals("common:text", encoded.get("type").asString())
        assertEquals("hello", encoded.get("payload").get("text").asString())
    }

    @Test
    fun `会话目标的平台由强类型标识的命名空间派生`() {
        assertEquals("qq", MessageTarget.Private(alice).platform)
        assertEquals("qq", MessageTarget.Group(GroupId.parse("qq:123")).platform)
        assertEquals(
            "discord",
            MessageTarget.Channel(ChannelId.parse("discord:456")).platform,
        )
    }

    private fun mappedMessageText(message: Message): String =
        message.segments.single().payload().get("text").asString()

    private fun jsonObject(raw: String): ObjectNode =
        mapper.readTree(raw) as ObjectNode
}
