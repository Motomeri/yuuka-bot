package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.bot.ChannelId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import tools.jackson.databind.node.ObjectNode
import java.util.Collections

/**
 * 由至少一个消息段组成的平台无关消息.
 *
 * 消息对象不绑定平台, 发送时由适配器转换为自己支持的格式. 构造时会对消息段列表做
 * 独立拷贝并包装为运行时不可修改列表, 调用方之后修改原列表不会改变已经创建的消息.
 *
 * @property segments 按发送顺序排列的非空消息段列表.
 * @throws IllegalArgumentException 消息段列表为空时抛出.
 */
class Message(segments: List<MessageSegment>) {

    /** 按发送顺序保存的不可变消息段快照. */
    val segments: List<MessageSegment> =
        Collections.unmodifiableList(ArrayList(segments))

    init {
        require(this.segments.isNotEmpty()) {
            "Message requires at least one segment"
        }
    }

    /** 返回消息段列表, 支持与数据类一致的解构写法. */
    operator fun component1(): List<MessageSegment> = segments

    /**
     * 复制消息并可选替换消息段列表.
     *
     * @param segments 新消息的消息段列表, 缺省沿用当前快照.
     * @return 使用新快照构造的消息.
     */
    fun copy(segments: List<MessageSegment> = this.segments): Message = Message(segments)

    override fun equals(other: Any?): Boolean =
        this === other || other is Message && segments == other.segments

    override fun hashCode(): Int = segments.hashCode()

    override fun toString(): String = "Message(segments=$segments)"

    /**
     * 逐段拼接纯文本.
     *
     * 未知段和无文本语义的段贡献空字符串, 任何内置段都不会抛出异常.
     *
     * @return 拼接后的纯文本, 可以为空字符串.
     */
    fun toPlainText(): String = segments.joinToString(separator = "") { it.toPlainText() }

    /**
     * 收集消息中所有提及段的目标用户.
     *
     * 结果按首次出现顺序去重; 仅统计已解析为 [AtSegment] 的通用提及段.
     *
     * @return 去重且保持顺序的用户标识列表.
     */
    fun atTargets(): List<UserId> =
        segments.filterIsInstance<AtSegment>().map { it.target }.distinct()

    /**
     * 按类型筛选消息段.
     *
     * @param typeId 消息段类型 ID.
     * @return 保持原顺序的匹配段列表, 没有匹配时为空.
     */
    fun segmentsOfType(typeId: NamespacedIdentifier): List<MessageSegment> =
        segments.filter { it.typeId == typeId }

    /**
     * 编码为规范消息 JSON.
     *
     * @return 与消息不共享可变节点的新对象.
     */
    fun toJson(): ObjectNode = MessageJson.encode(this)

    companion object {
        /**
         * 用单个文本段构造消息.
         *
         * @param text 文本内容, 可以为空字符串.
         * @return 仅包含一个 [TextSegment] 的消息.
         */
        fun text(text: String): Message = Message(listOf(TextSegment(text)))

        /**
         * 用给定消息段构造消息.
         *
         * @param segments 按顺序排列的消息段.
         * @return 包含这些消息段的新消息.
         * @throws IllegalArgumentException 未提供任何消息段时抛出.
         */
        fun of(vararg segments: MessageSegment): Message = Message(segments.toList())
    }
}

/**
 * 平台无关的会话目标.
 *
 * 目标平台由内部强类型 ID 的命名空间派生, 不额外存储平台字段.
 */
sealed interface MessageTarget {

    /** 目标所属的平台 ID, 与其内部标识的命名空间一致. */
    val platform: String

    /**
     * 私聊目标.
     *
     * @property userId 接收私聊消息的用户标识.
     */
    data class Private(val userId: UserId) : MessageTarget {
        override val platform: String get() = userId.value.namespace
    }

    /**
     * 群聊目标.
     *
     * @property groupId 群聊的标识.
     */
    data class Group(val groupId: GroupId) : MessageTarget {
        override val platform: String get() = groupId.value.namespace
    }

    /**
     * 频道目标.
     *
     * @property channelId 频道的标识.
     */
    data class Channel(val channelId: ChannelId) : MessageTarget {
        override val platform: String get() = channelId.value.namespace
    }
}
