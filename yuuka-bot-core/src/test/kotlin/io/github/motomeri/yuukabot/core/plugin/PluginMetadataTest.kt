package io.github.motomeri.yuukabot.core.plugin

import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginMetadataTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `完整元数据按规范映射并保留面板声明`() {
        val metadata = PluginMetadataParser.parse(mapper.readTree(fullJson()))

        assertEquals("sample-plugin", metadata.id)
        assertEquals("示例插件", metadata.name)
        assertEquals("1.2.3", metadata.version)
        assertEquals(">=0.1.0", metadata.requires)
        assertEquals(false, metadata.unloadable)
        assertEquals(listOf("com.example"), metadata.basePackages)
        assertEquals(listOf(PluginDependencyMetadata("database", ">=1.0.0")), metadata.dependencies)
        assertEquals("com.example.SampleConfig", metadata.configClass)
        assertEquals("/api", metadata.webBasePath)
        assertEquals(listOf("/health"), metadata.publicPaths)
        assertEquals("classpath:db/migration", metadata.migrationLocation)
        assertTrue(metadata.panels!!.isArray)
    }

    @Test
    fun `缺省可选字段使用规范默认值`() {
        val metadata = PluginMetadataParser.parse(mapper.readTree(minimalJson("sample-plugin")))

        assertEquals("*", metadata.requires)
        assertNull(metadata.description)
        assertNull(metadata.configClass)
        assertEquals("/", metadata.webBasePath)
        assertTrue(metadata.dependencies.isEmpty())
        assertEquals(listOf("com.example.sample"), metadata.basePackages)
    }

    @Test
    fun `拒绝未知字段和错误的结构版本`() {
        assertRejected(modified { put("unknown", true) })
        assertRejected(modified { put("schemaVersion", 2) })
        assertRejected(modified { putObject("spring").put("mystery", 1) })
        assertRejected(modified { remove("unloadable") })
        assertRejected(modified { put("unloadable", "yes") })
    }

    @Test
    fun `顶层 x 前缀扩展字段允许保留`() {
        val metadata = PluginMetadataParser.parse(
            mapper.readTree(modifiedJson { put("x-tooling", "kept") }),
        )
        assertEquals("sample-plugin", metadata.id)
    }

    @Test
    fun `插件 ID 和保留名称受到严格校验`() {
        assertRejected(modifiedJson { put("id", "Bad_ID") })
        assertRejected(modifiedJson { put("id", "a") })
        assertRejected(modifiedJson { put("id", "host") })
        assertRejected(modifiedJson { put("id", "core") })
        assertRejected(modifiedJson { put("id", "console") })
    }

    @Test
    fun `拒绝非语义版本、非法入口与非法宿主约束`() {
        assertRejected(modifiedJson { put("version", "1.0") })
        assertRejected(modifiedJson { put("entrypoint", "not a class") })
        assertRejected(modifiedJson { put("requires", ">>invalid") })
        assertRejected(modifiedJson { put("version", "1.0.0-01") })
        assertEquals(
            "1.0.0-rc.1+build.7",
            PluginMetadataParser.parse(mapper.readTree(modifiedJson { put("version", "1.0.0-rc.1+build.7") })).version,
        )
    }

    @Test
    fun `依赖必须唯一且不能自依赖`() {
        assertRejected(
            modifiedJson {
                putArray("dependencies").addObject().put("id", "sample-plugin")
            },
        )
        assertRejected(
            modifiedJson {
                val dependencies = putArray("dependencies")
                dependencies.addObject().put("id", "database")
                dependencies.addObject().put("id", "database")
            },
        )
    }

    @Test
    fun `Web 前缀规范化并拒绝目录穿越`() {
        val metadata = PluginMetadataParser.parse(
            mapper.readTree(
                modifiedJson {
                    putObject("web").put("basePath", "/api/v2/").putArray("publicPaths").add("/hook")
                },
            ),
        )
        assertEquals("/api/v2", metadata.webBasePath)
        assertEquals(listOf("/hook"), metadata.publicPaths)
        assertRejected(
            modifiedJson {
                putObject("web").put("basePath", "/api/../secret").putArray("publicPaths")
            },
        )
        assertRejected(
            modifiedJson {
                putObject("web").put("basePath", "/api").putArray("publicPaths").add("/../x")
            },
        )
    }

    @Test
    fun `面板声明拒绝非法类型和可执行动作`() {
        assertRejected(panelsJson("""[{"id":"sample:panel","title":"x","type":"html"}]"""))
        assertRejected(
            panelsJson(
                """[{"id":"sample:panel","title":"x","type":"declarative","data":{"method":"GET","path":"/x"},"items":[{"type":"button","label":"go","action":{"method":"GET","path":"/x"}}]}]""",
            ),
        )
        assertRejected(
            panelsJson(
                """[{"id":"sample:panel","title":"x","type":"declarative","data":{"method":"GET","path":"/x"},"items":[{"type":"button","label":"go","action":{"method":"POST","path":"../escape"}}]}]""",
            ),
        )
    }

    private fun assertRejected(json: String) {
        assertFailsWith<PluginMetadataException> { PluginMetadataParser.parse(mapper.readTree(json)) }
    }

    private fun modified(change: ObjectNode.() -> Unit): String = modifiedJson(change)

    private fun modifiedJson(change: ObjectNode.() -> Unit): String {
        val root = mapper.readTree(minimalJson("sample-plugin")) as ObjectNode
        root.change()
        return mapper.writeValueAsString(root)
    }

    private fun panelsJson(panels: String): String =
        modifiedJson {
            set("panels", mapper.readTree(panels))
        }

    private fun minimalJson(id: String): String =
        """{"schemaVersion":1,"id":"$id","name":"示例插件","version":"1.0.0","unloadable":true,"entrypoint":"com.example.sample.SamplePlugin"}"""

    private fun fullJson(): String =
        """
        {
          "schemaVersion": 1,
          "id": "sample-plugin",
          "name": "示例插件",
          "version": "1.2.3",
          "description": "desc",
          "provider": "Motomeri",
          "license": "MIT",
          "requires": ">=0.1.0",
          "unloadable": false,
          "entrypoint": "com.example.SamplePlugin",
          "spring": { "basePackages": ["com.example"] },
          "dependencies": [{ "id": "database", "version": ">=1.0.0", "optional": false }],
          "config": { "class": "com.example.SampleConfig" },
          "database": { "migrationLocation": "classpath:db/migration" },
          "web": { "basePath": "/api/", "publicPaths": ["/health"] },
          "panels": [{
            "id": "sample:overview", "title": "概览", "type": "declarative",
            "data": { "method": "GET", "path": "/overview" },
            "items": [
              { "type": "text", "text": "ok" },
              { "type": "button", "label": "save", "action": { "method": "POST", "path": "/save" } }
            ]
          }]
        }
        """.trimIndent()
}
