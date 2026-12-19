package io.github.motomeri.yuukabot.core.message

import io.github.motomeri.yuukabot.api.message.Message
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest

/**
 * 无稳定消息 ID 时使用的内容指纹.
 *
 * 指纹对规范消息 JSON 做对象字段递归排序后计算 SHA-256, 因此字段书写顺序不同但语义
 * 相同的 payload 得到同一指纹, 数组元素顺序或消息段顺序不同则得到不同指纹.
 * 结果是不含原始正文的 64 位小写十六进制文本.
 */
internal object MessageFingerprint {

    private val mapper = JsonMapper.builder().build()
    private val hexDigits = "0123456789abcdef".toCharArray()

    /**
     * 计算一条消息的 SHA-256 内容指纹.
     *
     * @param message 已解析为平台无关模型的消息.
     * @return 64 个十六进制字符组成的小写摘要.
     */
    fun sha256(message: Message): String {
        val canonicalMessage = canonicalize(message.toJson())
        val encoded = mapper.writeValueAsBytes(canonicalMessage)
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded)

        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(hexDigits[value ushr 4])
                append(hexDigits[value and 0x0f])
            }
        }
    }

    private fun canonicalize(node: JsonNode): JsonNode = when {
        node.isObject -> sortObjectFields(node as ObjectNode)
        node.isArray -> copyArray(node as ArrayNode)
        else -> node
    }

    private fun sortObjectFields(node: ObjectNode): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { sorted ->
            node.properties()
                .sortedBy { it.key }
                .forEach { (name, value) ->
                    sorted.set(name, canonicalize(value))
                }
        }

    private fun copyArray(node: ArrayNode): ArrayNode =
        JsonNodeFactory.instance.arrayNode().also { copied ->
            node.forEach { element ->
                copied.add(canonicalize(element))
            }
        }
}
