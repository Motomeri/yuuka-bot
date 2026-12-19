package io.github.motomeri.yuukabot.core.message

import io.github.motomeri.yuukabot.api.message.AtSegment
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.FaceSegment
import io.github.motomeri.yuukabot.api.message.FileSegment
import io.github.motomeri.yuukabot.api.message.ImageSegment
import io.github.motomeri.yuukabot.api.message.MessageSegmentCodec
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.ReplySegment
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.api.message.VideoSegment
import io.github.motomeri.yuukabot.api.bot.UserId
import tools.jackson.databind.node.ObjectNode

/**
 * 宿主内置的通用消息段解析器集合.
 *
 * 每个 Codec 只负责把已确认是 JSON 对象的 payload 转成具体段; 字段缺失或类型错误通过
 * [IllegalArgumentException] 报告, 由消息段服务统一回退为未知段.
 */
internal object BuiltInMessageSegmentCodecs {

    val all: List<MessageSegmentCodec<*>> = listOf(
        TextCodec,
        AtCodec,
        ImageCodec,
        ReplyCodec,
        FaceCodec,
        FileCodec,
        VideoCodec,
    )
}

private object TextCodec : MessageSegmentCodec<TextSegment> {
    override val typeId = CommonSegmentTypes.TEXT

    override fun parse(payload: ObjectNode): TextSegment =
        TextSegment(payload.requiredString("text"))
}

private object AtCodec : MessageSegmentCodec<AtSegment> {
    override val typeId = CommonSegmentTypes.AT

    override fun parse(payload: ObjectNode): AtSegment =
        AtSegment(
            target = UserId.parse(payload.requiredString("target")),
            displayName = payload.optionalString("displayName"),
        )
}

private object ImageCodec : MessageSegmentCodec<ImageSegment> {
    override val typeId = CommonSegmentTypes.IMAGE

    override fun parse(payload: ObjectNode): ImageSegment {
        val resourceId = payload.optionalString("resourceId")
        val url = payload.optionalString("url")
        val alt = payload.optionalString("alt")
        require(resourceId != null || url != null) {
            "Image payload requires resourceId or url"
        }

        return ImageSegment(resourceId = resourceId, url = url, alt = alt)
    }
}

private object ReplyCodec : MessageSegmentCodec<ReplySegment> {
    override val typeId = CommonSegmentTypes.REPLY

    override fun parse(payload: ObjectNode): ReplySegment =
        ReplySegment(
            messageId = MessageId.parse(payload.requiredString("messageId")),
        )
}

private object FaceCodec : MessageSegmentCodec<FaceSegment> {
    override val typeId = CommonSegmentTypes.FACE

    override fun parse(payload: ObjectNode): FaceSegment =
        FaceSegment(payload.requiredString("id"))
}

private object FileCodec : MessageSegmentCodec<FileSegment> {
    override val typeId = CommonSegmentTypes.FILE

    override fun parse(payload: ObjectNode): FileSegment {
        val resourceId = payload.optionalString("resourceId")
        val url = payload.optionalString("url")
        require(resourceId != null || url != null) {
            "File payload requires resourceId or url"
        }

        return FileSegment(
            resourceId = resourceId,
            url = url,
            name = payload.optionalString("name"),
            size = payload.optionalLong("size"),
            mime = payload.optionalString("mime"),
        )
    }
}

private object VideoCodec : MessageSegmentCodec<VideoSegment> {
    override val typeId = CommonSegmentTypes.VIDEO

    override fun parse(payload: ObjectNode): VideoSegment {
        val resourceId = payload.optionalString("resourceId")
        val url = payload.optionalString("url")
        require(resourceId != null || url != null) {
            "Video payload requires resourceId or url"
        }

        return VideoSegment(
            resourceId = resourceId,
            url = url,
            title = payload.optionalString("title"),
            durationSeconds = payload.optionalInt("durationSeconds"),
        )
    }
}
