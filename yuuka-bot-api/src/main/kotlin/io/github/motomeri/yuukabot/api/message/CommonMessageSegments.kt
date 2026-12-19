package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * 通用文本消息段.
 *
 * @property text 原始文本, 可以为空字符串.
 */
data class TextSegment(val text: String) : MessageSegment() {

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.TEXT

    /** 返回仅含 `text` 字段的新对象. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().put("text", text)

    /** 返回原始文本. */
    override fun toPlainText(): String = text
}

/**
 * 提及用户的通用消息段.
 *
 * @property target 被提及用户的标识.
 * @property displayName 可选的平台显示名, 缺省时纯文本使用完整用户标识.
 */
data class AtSegment(
    val target: UserId,
    val displayName: String? = null,
) : MessageSegment() {

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.AT

    /** 返回目标与可选显示名. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode()
            .put("target", target.toString())
            .also { node ->
                if (displayName != null) {
                    node.put("displayName", displayName)
                }
            }

    /** 返回以 `@` 开头的显示名或完整目标标识. */
    override fun toPlainText(): String = "@" + (displayName ?: target.toString())
}

/**
 * 通用图片消息段.
 *
 * 至少提供一种资源引用; 若同时提供, 由适配器决定优先使用哪一种.
 *
 * @property resourceId 平台或资源服务分配的引用.
 * @property url 可直接访问的图片地址.
 * @property alt 替代文本, 同时作为纯文本贡献.
 * @throws IllegalArgumentException `resourceId` 与 `url` 同时为空时抛出.
 */
data class ImageSegment(
    val resourceId: String? = null,
    val url: String? = null,
    val alt: String? = null,
) : MessageSegment() {

    init {
        require(resourceId != null || url != null) {
            "Image segment requires resourceId or url"
        }
    }

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.IMAGE

    /** 返回非空的资源引用与替代文本字段. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { node ->
            resourceId?.let { node.put("resourceId", it) }
            url?.let { node.put("url", it) }
            alt?.let { node.put("alt", it) }
        }

    /** 返回替代文本, 未设置时为空字符串. */
    override fun toPlainText(): String = alt ?: ""
}

/**
 * 引用回复的消息段.
 *
 * @property messageId 被引用平台消息的标识.
 */
data class ReplySegment(val messageId: MessageId) : MessageSegment() {

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.REPLY

    /** 返回消息 ID 字段. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().put("messageId", messageId.toString())

    /** 引用关系不产生纯文本. */
    override fun toPlainText(): String = ""
}

/**
 * 平台表情消息段.
 *
 * @property id 平台定义的表情 ID, 宿主不解释其具体格式.
 */
data class FaceSegment(val id: String) : MessageSegment() {

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.FACE

    /** 返回表情 ID 字段. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().put("id", id)

    /** 表情没有通用文本语义. */
    override fun toPlainText(): String = ""
}

/**
 * 通用文件消息段.
 *
 * 至少提供一种资源引用. 文件名为纯文本贡献, 其余元数据供适配器转换使用.
 *
 * @property resourceId 平台或资源服务分配的引用.
 * @property url 可直接下载的地址.
 * @property name 文件名.
 * @property size 文件字节数, 非负值由提供方保证.
 * @property mime MIME 类型.
 * @throws IllegalArgumentException `resourceId` 与 `url` 同时为空时抛出.
 */
data class FileSegment(
    val resourceId: String? = null,
    val url: String? = null,
    val name: String? = null,
    val size: Long? = null,
    val mime: String? = null,
) : MessageSegment() {

    init {
        require(resourceId != null || url != null) {
            "File segment requires resourceId or url"
        }
    }

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.FILE

    /** 返回非空的资源引用与文件元数据字段. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { node ->
            resourceId?.let { node.put("resourceId", it) }
            url?.let { node.put("url", it) }
            name?.let { node.put("name", it) }
            size?.let { node.put("size", it) }
            mime?.let { node.put("mime", it) }
        }

    /** 返回文件名, 未设置时为空字符串. */
    override fun toPlainText(): String = name ?: ""
}

/**
 * 通用视频消息段.
 *
 * 至少提供一种资源引用; 标题作为纯文本贡献.
 *
 * @property resourceId 平台或资源服务分配的引用.
 * @property url 视频地址.
 * @property title 视频标题.
 * @property durationSeconds 视频时长, 单位为秒.
 * @throws IllegalArgumentException `resourceId` 与 `url` 同时为空时抛出.
 */
data class VideoSegment(
    val resourceId: String? = null,
    val url: String? = null,
    val title: String? = null,
    val durationSeconds: Int? = null,
) : MessageSegment() {

    init {
        require(resourceId != null || url != null) {
            "Video segment requires resourceId or url"
        }
    }

    override val typeId: NamespacedIdentifier get() = CommonSegmentTypes.VIDEO

    /** 返回非空的资源引用与视频元数据字段. */
    override fun payload(): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { node ->
            resourceId?.let { node.put("resourceId", it) }
            url?.let { node.put("url", it) }
            title?.let { node.put("title", it) }
            durationSeconds?.let { node.put("durationSeconds", it) }
        }

    /** 返回视频标题, 未设置时为空字符串. */
    override fun toPlainText(): String = title ?: ""
}
