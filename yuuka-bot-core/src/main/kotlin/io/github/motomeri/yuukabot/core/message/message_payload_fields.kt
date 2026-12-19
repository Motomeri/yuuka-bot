package io.github.motomeri.yuukabot.core.message

import tools.jackson.databind.node.ObjectNode

/**
 * 读取必填的字符串字段.
 *
 * @param field JSON 字段名.
 * @return 字段的字符串值.
 * @throws IllegalArgumentException 字段缺失, 为 null 或不是字符串时抛出.
 */
internal fun ObjectNode.requiredString(field: String): String {
    val node = get(field)
        ?: throw IllegalArgumentException("Missing required field '$field'")
    if (!node.isString) {
        throw IllegalArgumentException("Field '$field' must be a string")
    }

    return node.asString()
}

/**
 * 读取可选的字符串字段.
 *
 * 字段缺失或显式写为 null 时返回 null; 其它非字符串类型视为结构错误.
 *
 * @param field JSON 字段名.
 * @return 字符串值或 null.
 * @throws IllegalArgumentException 字段存在且既不是字符串也不是 null 时抛出.
 */
internal fun ObjectNode.optionalString(field: String): String? {
    val node = get(field) ?: return null
    if (node.isNull) {
        return null
    }
    if (!node.isString) {
        throw IllegalArgumentException("Field '$field' must be a string")
    }

    return node.asString()
}

/**
 * 读取可选的 64 位整数字段.
 *
 * @param field JSON 字段名.
 * @return 整数值或 null.
 * @throws IllegalArgumentException 字段既不是 null 也不能无损转换为 Long 时抛出.
 */
internal fun ObjectNode.optionalLong(field: String): Long? {
    val node = get(field) ?: return null
    if (node.isNull) {
        return null
    }
    if (!node.isIntegralNumber || !node.canConvertToLong()) {
        throw IllegalArgumentException("Field '$field' must be a 64-bit integer")
    }

    return node.longValue()
}

/**
 * 读取可选的 32 位整数字段.
 *
 * @param field JSON 字段名.
 * @return 整数值或 null.
 * @throws IllegalArgumentException 字段既不是 null 也不能无损转换为 Int 时抛出.
 */
internal fun ObjectNode.optionalInt(field: String): Int? {
    val node = get(field) ?: return null
    if (node.isNull) {
        return null
    }
    if (!node.isIntegralNumber || !node.canConvertToInt()) {
        throw IllegalArgumentException("Field '$field' must be a 32-bit integer")
    }

    return node.intValue()
}
