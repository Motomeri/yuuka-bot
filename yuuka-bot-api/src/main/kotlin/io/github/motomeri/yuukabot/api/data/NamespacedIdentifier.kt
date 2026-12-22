package io.github.motomeri.yuukabot.api.data

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonValue

private val NAMESPACE_PATTERN = Regex("^[a-z][a-z0-9._-]{0,63}$")
private val IDENTIFIER_PATTERN = Regex("^[A-Za-z0-9._-]{1,127}$")

/**
 * 全局唯一的命名空间标识符 (NID).
 *
 * 命名空间标识平台, 适配器或插件等大板块, id 标识该板块内的对象.
 * 文本与 JSON 表示均为 `namespace:id`; 解析时会校验两侧的字符集与长度.
 *
 * @property namespace 小写命名空间, 例如 `qq` 或 `common`.
 * @property id 命名空间内大小写敏感的标识, 例如 `12345678`.
 * @throws IllegalArgumentException 命名空间或标识不符合语法时抛出.
 */
data class NamespacedIdentifier(val namespace: String, val id: String) :
    Comparable<NamespacedIdentifier> {

    init {
        require(NAMESPACE_PATTERN.matches(namespace)) {
            "Invalid namespace: $namespace"
        }
        require(IDENTIFIER_PATTERN.matches(id)) {
            "Invalid identifier: $id"
        }
    }

    /**
     * 返回规范的 `namespace:id` 文本.
     *
     * 该值同时作为 JSON 的字符串表示, 不包含额外的引号或转义.
     */
    @JsonValue
    override fun toString(): String = "$namespace:$id"

    /**
     * 按规范文本的字典序比较两个标识.
     *
     * @param other 另一个命名空间标识.
     * @return 负值, 零或正值分别表示当前标识排在 other 之前, 相同或之后.
     */
    override fun compareTo(other: NamespacedIdentifier): Int =
        toString().compareTo(other.toString())

    companion object {
        /**
         * 解析规范文本并构造标识.
         *
         * 文本必须恰好包含一个冒号, 且冒号两侧均不能为空.
         *
         * @param raw 待解析的 `namespace:id` 文本.
         * @return 校验通过的命名空间标识.
         * @throws IllegalArgumentException 文本缺失冒号, 包含多个冒号或不符合语法时抛出.
         */
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun parse(raw: String): NamespacedIdentifier {
            val separator = raw.indexOf(':')
            require(
                separator > 0 &&
                    separator < raw.lastIndex &&
                    separator == raw.lastIndexOf(':')
            ) {
                "Invalid namespaced identifier: $raw"
            }

            return NamespacedIdentifier(
                namespace = raw.substring(0, separator),
                id = raw.substring(separator + 1),
            )
        }
    }
}
