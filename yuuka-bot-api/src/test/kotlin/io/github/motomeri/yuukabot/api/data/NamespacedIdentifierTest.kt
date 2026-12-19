package io.github.motomeri.yuukabot.api.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import tools.jackson.databind.json.JsonMapper

class NamespacedIdentifierTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `合法命名空间与 id 可构造并输出规范文本`() {
        val identifier = NamespacedIdentifier("qq", "Group_123.test-value")

        assertEquals("qq:Group_123.test-value", identifier.toString())
        assertEquals("qq", identifier.namespace)
        assertEquals("Group_123.test-value", identifier.id)
    }

    @Test
    fun `解析支持边界长度并保留 id 大小写`() {
        val longest = NamespacedIdentifier.parse("${"a".repeat(64)}:${"Z".repeat(127)}")

        assertEquals("a".repeat(64), longest.namespace)
        assertEquals("Z".repeat(127), longest.id)
        assertEquals(longest, NamespacedIdentifier.parse(longest.toString()))
    }

    @Test
    fun `非法命名空间被拒绝`() {
        listOf(
            "",
            "Qq",
            "1qq",
            "_qq",
            "qq platform",
            "a".repeat(65),
            "qq:language",
        ).forEach { namespace ->
            assertFailsWith<IllegalArgumentException> {
                NamespacedIdentifier(namespace, "valid")
            }
        }
    }

    @Test
    fun `非法 id 被拒绝`() {
        listOf(
            "",
            "with space",
            "slash/inside",
            "colon:inside",
            "a".repeat(128),
            "中文",
        ).forEach { id ->
            assertFailsWith<IllegalArgumentException> {
                NamespacedIdentifier("common", id)
            }
        }
    }

    @Test
    fun `解析拒绝缺失边界与重复冒号`() {
        listOf("", "qq", ":123", "qq:", "qq:1:2", "qq::123", " qq:123").forEach { raw ->
            assertFailsWith<IllegalArgumentException>("应拒绝: $raw") {
                NamespacedIdentifier.parse(raw)
            }
        }
    }

    @Test
    fun `比较按规范文本的字典序进行`() {
        val first = NamespacedIdentifier("common", "at")
        val second = NamespacedIdentifier("qq", "at")

        assertTrue(first < second)
        assertEquals(0, first.compareTo(NamespacedIdentifier.parse("common:at")))
    }

    @Test
    fun `JSON 以规范字符串读写`() {
        val identifier = NamespacedIdentifier("common", "message.received")

        val json = mapper.writeValueAsString(identifier)
        val restored = mapper.readValue(json, NamespacedIdentifier::class.java)

        assertEquals("\"common:message.received\"", json)
        assertEquals(identifier, restored)
    }
}
