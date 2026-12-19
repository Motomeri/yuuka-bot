package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/**
 * 平台消息的稳定标识.
 *
 * 命名空间为平台 ID; 适配器无法提供稳定消息 ID 时, 事件中的消息 ID 为 null.
 *
 * @property value 完整的命名空间标识.
 */
@JvmInline
value class MessageId(val value: NamespacedIdentifier) {

    /** 返回 `platform:message` 形式的规范文本. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * 从规范文本解析 MessageId.
         *
         * @param raw `platform:message` 形式的文本.
         * @return 对应的 MessageId.
         * @throws IllegalArgumentException 文本不是合法命名空间标识时抛出.
         */
        fun parse(raw: String): MessageId = MessageId(NamespacedIdentifier.parse(raw))
    }
}
