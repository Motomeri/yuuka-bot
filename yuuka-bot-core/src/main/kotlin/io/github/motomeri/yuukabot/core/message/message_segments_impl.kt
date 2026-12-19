package io.github.motomeri.yuukabot.core.message

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageSegment
import io.github.motomeri.yuukabot.api.message.MessageSegmentCodec
import io.github.motomeri.yuukabot.api.message.MessageSegments
import io.github.motomeri.yuukabot.api.message.UnknownMessageSegment
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主消息段解析服务实现.
 *
 * 内置通用 Codec 始终存在且不可被附加 Codec 覆盖. 附加 Codec 只用于未来的插件系统或
 * 宿主扩展注册自定义类型; 任何类型的查找失败, payload 结构非法或 Codec 异常都回退为
 * [UnknownMessageSegment], 同时保留类型与安全拷贝的原始 payload.
 *
 * @param additionalCodecs 在内置 Codec 之外额外注册的自定义解析器, 类型 ID 不得重复.
 * @throws IllegalArgumentException 任意两个 Codec 的类型 ID 重复时抛出.
 */
class MessageSegmentsImpl(
    additionalCodecs: Iterable<MessageSegmentCodec<*>> = emptyList(),
) : MessageSegments {

    private val codecsByType = ConcurrentHashMap<NamespacedIdentifier, CodecRegistration>()

    init {
        for (codec in BuiltInMessageSegmentCodecs.all) {
            registerAdditional("host-built-in", codec)
        }
        for (codec in additionalCodecs) {
            registerAdditional("host-additional", codec)
        }
    }

    /**
     * 动态挂载一个插件贡献的 Codec.
     *
     * @param ownerId 贡献者 ID, 同时用于诊断日志.
     * @param codec 要注册的解析器.
     * @return 关闭后仅移除本次注册的幂等句柄.
     * @throws IllegalArgumentException 类型 ID 已被内置或其它贡献占用时抛出.
     */
    fun registerAdditional(ownerId: String, codec: MessageSegmentCodec<*>): AutoCloseable {
        val registration = CodecRegistration(ownerId, codec)
        val previous = codecsByType.putIfAbsent(codec.typeId, registration)
        require(previous == null) { "Duplicate message segment codec for ${codec.typeId}" }
        return AutoCloseable {
            codecsByType.remove(codec.typeId, registration)
        }
    }

    override fun parse(
        typeId: NamespacedIdentifier,
        payload: ObjectNode,
    ): MessageSegment {
        // Codec 只能看到私有副本, 不能借解析过程改写调用方的事件 payload.
        val safePayload = payload.deepCopy()
        val codec = codecsByType[typeId]?.codec
        if (codec == null) {
            logger.warn("Message segment codec not found, typeId={}", typeId)
            return UnknownMessageSegment(typeId, safePayload)
        }

        return try {
            codec.parse(safePayload)
        } catch (error: Exception) {
            logger.warn(
                "Failed to parse message segment, typeId={}, reason={}",
                typeId,
                error.message ?: error.javaClass.simpleName,
                error,
            )
            UnknownMessageSegment(typeId, safePayload)
        }
    }

    override fun parse(envelope: ObjectNode): MessageSegment? {
        val typeNode = envelope.get("type")
        if (typeNode == null || !typeNode.isString) {
            logger.warn("Message segment envelope has no string type field")
            return null
        }

        val typeId = try {
            NamespacedIdentifier.parse(typeNode.asString())
        } catch (error: IllegalArgumentException) {
            logger.warn(
                "Message segment envelope has invalid type ID, reason={}",
                error.message,
            )
            return null
        }

        val payloadNode = envelope.get("payload")
        if (payloadNode == null || !payloadNode.isObject) {
            logger.warn("Message segment envelope has no object payload, typeId={}", typeId)
            return null
        }

        return parse(typeId, payloadNode as ObjectNode)
    }

    override fun parseMessage(json: ObjectNode): Message? {
        val segmentsNode = json.get("segments")
        if (segmentsNode == null || !segmentsNode.isArray) {
            logger.warn("Message JSON has no segments array")
            return null
        }

        val parsedSegments = mutableListOf<MessageSegment>()
        for (element in segmentsNode) {
            if (!element.isObject) {
                logger.warn("Skipping message segment that is not a JSON object")
                continue
            }

            val segment = parse(element as ObjectNode) ?: continue
            parsedSegments += segment
        }

        if (parsedSegments.isEmpty()) {
            logger.warn("Message JSON contains no valid segments")
            return null
        }

        return Message(parsedSegments.toList())
    }

    private class CodecRegistration(
        val ownerId: String,
        val codec: MessageSegmentCodec<*>,
    )

    private companion object {
        private val logger = LoggerFactory.getLogger(MessageSegmentsImpl::class.java)
    }
}
