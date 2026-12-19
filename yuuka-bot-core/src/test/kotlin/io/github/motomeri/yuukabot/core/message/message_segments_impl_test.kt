package io.github.motomeri.yuukabot.core.message

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.AtSegment
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.FaceSegment
import io.github.motomeri.yuukabot.api.message.FileSegment
import io.github.motomeri.yuukabot.api.message.ImageSegment
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageSegment
import io.github.motomeri.yuukabot.api.message.MessageSegmentCodec
import io.github.motomeri.yuukabot.api.message.ReplySegment
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.api.message.UnknownMessageSegment
import io.github.motomeri.yuukabot.api.message.VideoSegment
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

class MessageSegmentsImplTest {

    private val mapper = JsonMapper.builder().build()
    private val service = MessageSegmentsImpl()
    private val customType = NamespacedIdentifier("example", "custom")

    @Test
    fun `所有内置消息段与未知段均可通过规范 JSON 往返`() {
        val raw = customType to objectNode("""{"nested":{"count":2},"flags":[true]}""")
        val original = Message(
            listOf(
                TextSegment("hello"),
                AtSegment(UserId.parse("qq:alice"), "Alice"),
                AtSegment(UserId.parse("qq:bob")),
                ImageSegment(resourceId = "image-1", url = "https://example.invalid/a.png", alt = "a"),
                ReplySegment(MessageId.parse("qq:message-1")),
                FaceSegment("face-1"),
                FileSegment(
                    resourceId = "file-1",
                    name = "report.pdf",
                    size = 4096,
                    mime = "application/pdf",
                ),
                VideoSegment(url = "https://example.invalid/v.mp4", title = "clip", durationSeconds = 12),
                UnknownMessageSegment(raw.first, raw.second),
            ),
        )

        val decoded = service.parseMessage(original.toJson())

        assertEquals(original, decoded)
        assertEquals(
            original.toPlainText(),
            decoded?.toPlainText(),
        )
        assertNotSame(original, decoded)
    }

    @Test
    fun `解析已知段不修改调用方 payload`() {
        val payload = objectNode("""{"text":"hello"}""")

        val parsed = service.parse(CommonSegmentTypes.TEXT, payload)

        assertEquals(TextSegment("hello"), parsed)
        assertEquals(objectNode("""{"text":"hello"}"""), payload)
    }

    @Test
    fun `附加 Codec 可解析自定义段并隔离可变 payload`() {
        val customService = MessageSegmentsImpl(listOf(CustomCodec))
        val source = objectNode("""{"value":"ok"}""")

        val parsed = customService.parse(customType, source)

        assertEquals(CustomSegment("ok"), parsed)
        assertEquals(objectNode("""{"value":"ok"}"""), source)
        assertEquals(
            CustomSegment("ok"),
            customService.parse(
                objectNode("""{"type":"example:custom","payload":{"value":"ok"}}"""),
            ),
        )
    }

    @Test
    fun `内置类型不能被附加 Codec 覆盖且重复类型被拒绝`() {
        val overrideText = object : MessageSegmentCodec<TextSegment> {
            override val typeId = CommonSegmentTypes.TEXT
            override fun parse(payload: ObjectNode): TextSegment = TextSegment("override")
        }

        assertFailsWith<IllegalArgumentException> {
            MessageSegmentsImpl(listOf(overrideText))
        }
        assertFailsWith<IllegalArgumentException> {
            MessageSegmentsImpl(listOf(CustomCodec, CustomCodec))
        }
    }

    @Test
    fun `Codec 抛出异常时回退未知段并记录告警`() {
        val throwingType = NamespacedIdentifier("example", "throwing")
        val throwingCodec = object : MessageSegmentCodec<MessageSegment> {
            override val typeId = throwingType
            override fun parse(payload: ObjectNode): MessageSegment {
                throw IllegalStateException("broken codec")
            }
        }
        val payload = objectNode("""{"nested":{"value":7}}""")
        val throwingService = MessageSegmentsImpl(listOf(throwingCodec))

        val parsed = throwingService.parse(throwingType, payload)

        assertIs<UnknownMessageSegment>(parsed)
        assertEquals(throwingType, parsed.typeId)
        assertEquals(payload, parsed.payload())
    }

    @Test
    fun `未知类型与缺失 Codec 保留类型及原始数据`() {
        val unknownType = NamespacedIdentifier("qq", "poke")
        val payload = objectNode("""{"target":{"id":"qq:1"},"count":3}""")

        val parsed = service.parse(unknownType, payload)

        assertIs<UnknownMessageSegment>(parsed)
        assertEquals(unknownType, parsed.typeId)
        assertEquals(payload, parsed.payload())
        assertNotSame(payload, parsed.payload())

        (payload.get("target") as ObjectNode).put("id", "qq:changed")
        assertEquals(
            """{"target":{"id":"qq:1"},"count":3}""",
            mapper.writeValueAsString(parsed.payload()),
        )
    }

    @Test
    fun `内置 Codec 拒绝结构损坏的 payload`() {
        val invalidPayloads = listOf(
            CommonSegmentTypes.TEXT to """{}""",
            CommonSegmentTypes.TEXT to """{"text":1}""",
            CommonSegmentTypes.AT to """{"target":"not-a-namespace"}""",
            CommonSegmentTypes.AT to """{"target":"qq:1","displayName":false}""",
            CommonSegmentTypes.IMAGE to """{"alt":"missing resource"}""",
            CommonSegmentTypes.REPLY to """{"messageId":12}""",
            CommonSegmentTypes.FACE to """{}""",
            CommonSegmentTypes.FILE to """{"url":"https://example.invalid/a","size":1.5}""",
            CommonSegmentTypes.FILE to """{"url":"https://example.invalid/a","size":9223372036854775808}""",
            CommonSegmentTypes.VIDEO to """{"url":"https://example.invalid/v","durationSeconds":2147483648}""",
        )

        invalidPayloads.forEach { (typeId, rawPayload) ->
            val payload = objectNode(rawPayload)

            val parsed = service.parse(typeId, payload)

            assertIs<UnknownMessageSegment>(parsed)
            assertEquals(typeId, parsed.typeId)
            assertEquals(payload, parsed.payload())
        }
    }

    @Test
    fun `可选字段显式写为 null 等价于省略`() {
        assertEquals(
            AtSegment(UserId.parse("qq:1")),
            service.parse(
                CommonSegmentTypes.AT,
                objectNode("""{"target":"qq:1","displayName":null}"""),
            ),
        )
        assertEquals(
            ImageSegment(url = "https://example.invalid/a.png"),
            service.parse(
                CommonSegmentTypes.IMAGE,
                objectNode("""{"resourceId":null,"url":"https://example.invalid/a.png","alt":null}"""),
            ),
        )
    }

    @Test
    fun `非法信封返回 null 而合法未知信封回退未知段`() {
        val invalidEnvelopes = listOf(
            "{}",
            """{"type":1,"payload":{}}""",
            """{"type":"INVALID","payload":{}}""",
            """{"type":"qq:bad id","payload":{}}""",
            """{"type":"common:text"}""",
            """{"type":"common:text","payload":null}""",
            """{"type":"common:text","payload":[]}""",
            """{"type":"common:text","payload":"text"}""",
        )

        invalidEnvelopes.forEach { raw ->
            assertNull(service.parse(objectNode(raw)), "应拒绝非法信封: $raw")
        }

        val unknown = service.parse(
            objectNode("""{"type":"qq:poke","payload":{"count":1}}"""),
        )
        assertIs<UnknownMessageSegment>(unknown)
        assertEquals(NamespacedIdentifier("qq", "poke"), unknown.typeId)
        assertEquals(objectNode("""{"count":1}"""), unknown.payload())
    }

    @Test
    fun `消息解析跳过损坏信封并保留有效及未知段`() {
        val json = objectNode(
            """
            {
              "segments": [
                "not-an-object",
                {"type":"common:text","payload":{"text":"hello"}},
                {"type":"common:text"},
                {"type":"common:text","payload":{}},
                {"type":"qq:poke","payload":{"count":2}},
                {"type":"common:face","payload":{"id":"face-1"}}
              ]
            }
            """.trimIndent(),
        )

        val message = service.parseMessage(json)

        val segments = message?.segments.orEmpty()
        assertEquals(4, segments.size)
        assertEquals(TextSegment("hello"), segments[0])
        assertIs<UnknownMessageSegment>(segments[1])
        assertEquals(CommonSegmentTypes.TEXT, segments[1].typeId)
        assertIs<UnknownMessageSegment>(segments[2])
        assertEquals(NamespacedIdentifier("qq", "poke"), segments[2].typeId)
        assertEquals(FaceSegment("face-1"), segments[3])
    }

    @Test
    fun `空消息, 非数组与全部损坏时返回 null`() {
        listOf(
            "{}",
            """{"segments":null}""",
            """{"segments":{}}""",
            """{"segments":[]}""",
            """{"segments":["bad",1,true,null,{}]}""",
            """{"segments":[{"type":"bad"},{"payload":{}}]}""",
        ).forEach { raw ->
            assertNull(service.parseMessage(objectNode(raw)), "应返回 null: $raw")
        }
    }

    @Test
    fun `未知类型与损坏负载均记录 warn 日志`() {
        val events = captureWarnings {
            service.parse(NamespacedIdentifier("test", "missing"), objectNode("{}"))
            service.parse(CommonSegmentTypes.TEXT, objectNode("{}"))
            service.parseMessage(objectNode("{}"))
        }

        assertEquals(3, events.size)
        assertTrue(events.all { it.level == Level.WARN })
        assertTrue(events[0].formattedMessage.contains("test:missing"))
        assertTrue(events[1].formattedMessage.contains("common:text"))
        assertTrue(events[2].formattedMessage.contains("segments"))
    }

    private fun objectNode(raw: String): ObjectNode =
        mapper.readTree(raw) as ObjectNode

    private data class CustomSegment(val value: String) : MessageSegment() {
        override val typeId: NamespacedIdentifier = NamespacedIdentifier("example", "custom")

        override fun payload(): ObjectNode =
            JsonNodeFactory.instance.objectNode().put("value", value)

        override fun toPlainText(): String = value
    }

    private object CustomCodec : MessageSegmentCodec<CustomSegment> {
        override val typeId: NamespacedIdentifier =
            NamespacedIdentifier("example", "custom")

        override fun parse(payload: ObjectNode): CustomSegment {
            val value = payload.requiredString("value")
            payload.put("value", "mutated")
            return CustomSegment(value)
        }
    }

    private fun captureWarnings(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(MessageSegmentsImpl::class.java) as Logger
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
