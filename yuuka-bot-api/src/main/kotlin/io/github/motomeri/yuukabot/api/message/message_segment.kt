package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import tools.jackson.databind.node.ObjectNode

/**
 * 可扩展消息段的基类.
 *
 * 每个子类以命名空间类型 ID 标识自身, 并以 JSON 对象承载字段. 内置通用段与插件自定义段
 * 使用同一套模型, 未知类型由 [UnknownMessageSegment] 保留原始数据.
 */
abstract class MessageSegment {

    /** 消息段类型的全局标识, 通用段位于 `common` 命名空间. */
    abstract val typeId: NamespacedIdentifier

    /**
     * 返回消息段的 JSON 对象表示.
     *
     * 实现每次必须返回新对象或深拷贝, 保证调用方修改返回值不会影响消息段自身.
     *
     * @return 只属于调用方的 payload JSON 对象.
     */
    abstract fun payload(): ObjectNode

    /**
     * 返回适合拼接为纯文本的内容.
     *
     * 未知类型或没有文本语义的段返回空字符串, 实现不得抛出异常.
     *
     * @return 该段的纯文本贡献, 可能为空.
     */
    abstract fun toPlainText(): String
}

/**
 * 宿主与 API 预置通用消息段的类型 ID.
 *
 * 这些类型由宿主编解码器识别, 平台特定类型应使用平台命名空间另行定义.
 */
object CommonSegmentTypes {
    val TEXT: NamespacedIdentifier = NamespacedIdentifier("common", "text")
    val AT: NamespacedIdentifier = NamespacedIdentifier("common", "at")
    val IMAGE: NamespacedIdentifier = NamespacedIdentifier("common", "image")
    val REPLY: NamespacedIdentifier = NamespacedIdentifier("common", "reply")
    val FACE: NamespacedIdentifier = NamespacedIdentifier("common", "face")
    val FILE: NamespacedIdentifier = NamespacedIdentifier("common", "file")
    val VIDEO: NamespacedIdentifier = NamespacedIdentifier("common", "video")
}

/**
 * 通用类型 ID 到具体消息段的解析器.
 *
 * 宿主内置通用 Codec, 插件可为自定义类型注册实现. 解析失败时调用方必须回退到
 * [UnknownMessageSegment], 不能把底层解析异常直接抛给业务插件.
 *
 * @param T 该 Codec 产出的具体消息段类型.
 */
interface MessageSegmentCodec<T : MessageSegment> {

    /** Codec 能处理的唯一消息段类型 ID. */
    val typeId: NamespacedIdentifier

    /**
     * 把单个 payload 解析为具体消息段.
     *
     * @param payload 已确认是 JSON 对象的 payload 副本.
     * @return 解析出的具体消息段.
     * @throws RuntimeException payload 缺少必需字段或类型不匹配时抛出.
     */
    fun parse(payload: ObjectNode): T
}

/**
 * 无法解析或未注册 Codec 的消息段.
 *
 * 保留原始类型 ID 与 payload, 使数据可以转发回认识该类型的适配器. 纯文本贡献为空字符串.
 *
 * @property typeId 原始消息段类型 ID.
 * @property rawPayload 原始 JSON 对象, 通过 [payload] 返回其深拷贝.
 */
data class UnknownMessageSegment(
    override val typeId: NamespacedIdentifier,
    private val rawPayload: ObjectNode,
) : MessageSegment() {

    /** 返回原始 payload 的深拷贝. */
    override fun payload(): ObjectNode = rawPayload.deepCopy()

    /** 未知段不贡献纯文本. */
    override fun toPlainText(): String = ""
}
