package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/**
 * 平台 Bot 实例的稳定标识.
 *
 * 命名空间即平台 ID; 同一 Bot 在重连前后保持同一个 BotId.
 *
 * @property value 完整的命名空间标识.
 */
@JvmInline
value class BotId(val value: NamespacedIdentifier) {

    /** 返回 `platform:account` 形式的稳定文本. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * 从规范文本解析 BotId.
         *
         * @param raw `platform:account` 形式的文本.
         * @return 对应的 BotId.
         * @throws IllegalArgumentException 文本不是合法命名空间标识时抛出.
         */
        fun parse(raw: String): BotId = BotId(NamespacedIdentifier.parse(raw))
    }
}

/**
 * 用户的命名空间标识.
 *
 * @property value 完整的命名空间标识, 其命名空间为平台 ID.
 */
@JvmInline
value class UserId(val value: NamespacedIdentifier) {

    /** 返回 `platform:user` 形式的规范文本. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * 从规范文本解析 UserId.
         *
         * @param raw `platform:user` 形式的文本.
         * @return 对应的 UserId.
         * @throws IllegalArgumentException 文本不是合法命名空间标识时抛出.
         */
        fun parse(raw: String): UserId = UserId(NamespacedIdentifier.parse(raw))
    }
}

/**
 * 群聊会话的命名空间标识.
 *
 * @property value 完整的命名空间标识, 其命名空间为平台 ID.
 */
@JvmInline
value class GroupId(val value: NamespacedIdentifier) {

    /** 返回 `platform:group` 形式的规范文本. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * 从规范文本解析 GroupId.
         *
         * @param raw `platform:group` 形式的文本.
         * @return 对应的 GroupId.
         * @throws IllegalArgumentException 文本不是合法命名空间标识时抛出.
         */
        fun parse(raw: String): GroupId = GroupId(NamespacedIdentifier.parse(raw))
    }
}

/**
 * 频道会话的命名空间标识.
 *
 * @property value 完整的命名空间标识, 其命名空间为平台 ID.
 */
@JvmInline
value class ChannelId(val value: NamespacedIdentifier) {

    /** 返回 `platform:channel` 形式的规范文本. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * 从规范文本解析 ChannelId.
         *
         * @param raw `platform:channel` 形式的文本.
         * @return 对应的 ChannelId.
         * @throws IllegalArgumentException 文本不是合法命名空间标识时抛出.
         */
        fun parse(raw: String): ChannelId = ChannelId(NamespacedIdentifier.parse(raw))
    }
}
