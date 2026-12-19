package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.config.ConfigChangedEvent
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 测试专用纯数据配置. */
data class SamplePluginConfig(
    val greeting: String = "hello",
    val items: List<String> = emptyList(),
    val nested: Map<String, List<Int>> = emptyMap(),
)

/** 含可写字段的配置类型必须被拒绝. */
data class MutableFieldConfig(var threshold: Int = 0)

/** 已知不可变 JDK 值类型应被透明保留. */
data class JdkImmutableConfig(
    val file: java.io.File = java.io.File("settings.json"),
    val charset: java.nio.charset.Charset = Charsets.UTF_8,
)

@JvmRecord
data class LeafRecord(val value: String)

@JvmRecord
data class SharedRecord(val first: LeafRecord, val second: LeafRecord)

@JvmRecord
data class CyclicRecord(val items: List<Any?>)

class PluginConfigManagerTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `JSON Pointer 差异覆盖新增移除与数组元素变化`() {
        val before = mapper.readTree("""{"a/b":1,"gone":true,"arr":[1,2],"~key":"old"}""")
        val after = mapper.readTree("""{"a/b":2,"arr":[1,3,4],"new":null,"~key":"old"}""")

        val diff = diffJson(before, after)

        assertEquals(setOf("/new", "/arr/2"), diff.added)
        assertEquals(setOf("/gone"), diff.removed)
        assertEquals(setOf("/a~1b", "/arr/1"), diff.changed)
        assertFalse(diff.isEmpty)
    }

    @Test
    fun `缺少配置文件时类型化配置使用数据类默认值`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val metadata = metadata("sample-config", SamplePluginConfig::class.java.name)

        val prepared = manager.prepare(metadata, SamplePluginConfig::class.java.classLoader)

        val config = prepared.typed!!.current() as SamplePluginConfig
        assertEquals(SamplePluginConfig(), config)
        assertEquals(0, manager.currentRevision())
        assertEquals(emptyMap(), prepared.rawView!!.asMap())
    }

    @Test
    fun `重载整体替换快照并深冻结集合映射`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val metadata = metadata("sample-config", SamplePluginConfig::class.java.name)
        val prepared = manager.prepare(metadata, SamplePluginConfig::class.java.classLoader)
        val holder = prepared.typed!!
        val old = holder.current()
        val file = manager.pluginConfigDirectory.resolve("sample-config.json")
        Files.writeString(
            file,
            """{"greeting":"hi","items":["a"],"nested":{"group":[1,2]}}""",
        )

        val report = manager.reloadAll()

        assertEquals(1, report.revision)
        assertEquals(listOf("sample-config"), report.changedPlugins)
        assertEquals("hi", (holder.current() as SamplePluginConfig).greeting)
        assertEquals(1, holder.revision)
        assertNotSame(old, holder.current())
        @Suppress("UNCHECKED_CAST")
        val frozenItems = (holder.current() as SamplePluginConfig).items as MutableList<String>
        assertFailsWith<UnsupportedOperationException> { frozenItems.add("mutated") }
        @Suppress("UNCHECKED_CAST")
        assertFailsWith<UnsupportedOperationException> {
            ((holder.current() as SamplePluginConfig).nested["group"] as MutableList<Int>).add(3)
        }
        assertEquals(
            mapOf(
                "greeting" to "hi",
                "items" to listOf("a"),
                "nested" to mapOf("group" to listOf(1L, 2L)),
            ),
            prepared.rawView!!.asMap(),
        )
        assertEquals(listOf("a"), prepared.rawView!!.get("/items"))
        assertEquals("hi", prepared.rawView!!.get("/greeting"))
        assertNull(prepared.rawView!!.get("/missing"))

        val second = manager.reloadAll()
        assertEquals(2, second.revision)
        assertEquals(listOf("sample-config"), second.unchangedPlugins)
        assertTrue(second.changedPlugins.isEmpty())
        assertEquals(old, SamplePluginConfig())
    }

    @Test
    fun `任一插件绑定失败时全量重载不替换任何快照`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val classLoader = SamplePluginConfig::class.java.classLoader
        val first = manager.prepare(metadata("first", SamplePluginConfig::class.java.name), classLoader)
        val second = manager.prepare(metadata("second", SamplePluginConfig::class.java.name), classLoader)
        Files.writeString(manager.pluginConfigDirectory.resolve("first.json"), """{"greeting":"first-v1"}""")
        Files.writeString(manager.pluginConfigDirectory.resolve("second.json"), """{"greeting":"second-v1"}""")
        manager.reloadAll()
        val oldFirst = first.typed!!.current()
        val oldSecond = second.typed!!.current()

        Files.writeString(manager.pluginConfigDirectory.resolve("first.json"), """{"greeting":"first-v2"}""")
        Files.writeString(manager.pluginConfigDirectory.resolve("second.json"), """{"unknown":1}""")

        val error = assertFailsWith<ConfigReloadException> { manager.reloadAll() }

        assertEquals("CONFIG_INVALID", error.code)
        assertTrue("second" in error.errors)
        assertEquals(1, manager.currentRevision())
        assertEquals(oldFirst, first.typed!!.current())
        assertEquals(oldSecond, second.typed!!.current())
        assertEquals("first-v1", (first.typed!!.current() as SamplePluginConfig).greeting)
    }

    @Test
    fun `配置写入校验未知字段并提供 JSON 路径`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val metadata = metadata("sample-config", SamplePluginConfig::class.java.name)
        val root = mapper.readTree("""{"greeting":"new","unknownField":1}""") as ObjectNode

        val error = assertFailsWith<ConfigBindingException> {
            manager.writeValidated(
                metadata,
                dir.resolve("unused.jar"),
                SamplePluginConfig::class.java.classLoader,
                root,
            )
        }

        assertTrue(error.errors.any { it.path.contains("unknownField") })
        assertFalse(Files.exists(manager.pluginConfigDirectory.resolve("sample-config.json")))
    }

    @Test
    fun `写入成功可读取但不改变活动快照且非法 JSON 带根路径`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val metadata = metadata("sample-config", SamplePluginConfig::class.java.name)
        val prepared = manager.prepare(metadata, SamplePluginConfig::class.java.classLoader)
        val root = manager.parseConfigText("""{"greeting":"written"}""")

        manager.writeValidated(
            metadata,
            dir.resolve("unused.jar"),
            SamplePluginConfig::class.java.classLoader,
            root,
        )

        assertEquals("hello", (prepared.typed!!.current() as SamplePluginConfig).greeting)
        assertTrue(Files.readString(manager.pluginConfigDirectory.resolve("sample-config.json")).contains("written"))
        val invalid = assertFailsWith<ConfigWriteValidationException> {
            manager.parseConfigText("{not-json")
        }
        assertEquals("$", invalid.errors.single().path)
        val notObject = assertFailsWith<ConfigWriteValidationException> {
            manager.parseConfigText("[]")
        }
        assertEquals("$", notObject.errors.single().path)
    }

    @Test
    fun `未声明类型化配置时仍提供只读原始 JSON 视图`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        Files.createDirectories(manager.pluginConfigDirectory)
        Files.writeString(
            manager.pluginConfigDirectory.resolve("raw.json"),
            """{"message":"hello","nested":{"value":3},"list":[true,null]}""",
        )
        val metadata = metadata("raw", null)

        val prepared = manager.prepare(metadata, javaClass.classLoader)

        assertNull(prepared.typed)
        assertEquals("hello", prepared.rawView!!.get("/message"))
        assertEquals(3L, prepared.rawView!!.get("/nested/value"))
        assertEquals(listOf(true, null), prepared.rawView!!.get("/list"))
    }

    @Test
    fun `原始配置空启动后首次写入经重载生效并只广播一次`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val registry = PluginExtensionRegistry(EventBusImpl(), PluginWebRegistry())
        val scope = registry.open("raw-live", "/", emptyList(), javaClass.classLoader)
        manager.installScopeResolver { scope }
        try {
            val metadata = metadata("raw-live", null)
            val prepared = manager.prepare(metadata, javaClass.classLoader)
            assertNull(prepared.typed)
            assertTrue(prepared.rawView.asMap().isEmpty(), "无配置文件时也应提供空只读视图")
            val events = mutableListOf<ConfigChangedEvent>()
            scope.eventBus.subscribe(ConfigChangedEvent::class.java) { events += it }

            val root = manager.parseConfigText("""{"message":"live"}""")
            manager.writeValidated(metadata, dir.resolve("unused.jar"), null, root)
            assertTrue(prepared.rawView.asMap().isEmpty(), "PUT 不自动生效")

            val report = manager.reloadAll()

            assertEquals(listOf("raw-live"), report.changedPlugins)
            assertEquals("live", prepared.rawView.get("/message"))
            assertEquals(1, events.size)
            assertEquals("live", (events.single().config.current() as Map<*, *>)["message"])
            manager.reloadAll()
            assertEquals(1, events.size, "无变化重载不得重复广播")
        } finally {
            registry.close()
        }
    }

    @Test
    fun `配置深冻结拒绝可变数组与原子数值并递归冻结 Pair`() {
        val frozen = PluginConfigManager.ConfigFreezer.freeze(
            Pair(listOf("a"), mutableListOf("b")),
        ) as Pair<*, *>
        @Suppress("UNCHECKED_CAST")
        assertFailsWith<UnsupportedOperationException> {
            (frozen.first as MutableList<Any?>).add("x")
        }
        @Suppress("UNCHECKED_CAST")
        assertFailsWith<UnsupportedOperationException> {
            (frozen.second as MutableList<Any?>).add("x")
        }
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(intArrayOf(1, 2))
        }
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(Array(1) { mutableListOf("x") })
        }
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(AtomicInteger(1))
        }
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(java.util.Date())
        }
    }

    @Test
    fun `配置值与 revision 从同一不可变快照一次发布`() {
        val holder = MutablePluginConfig<String>("snapshot", 0)
        holder.initialize("v0", 0)
        val writer = Thread.ofPlatform().name("config-writer").start {
            for (index in 1..20_000) holder.replace("v$index", index.toLong())
        }
        repeat(20_000) {
            val snapshot = holder.snapshot()
            val value = snapshot.value
            val revision = snapshot.revision
            val valueRevision = value.removePrefix("v").toLong()
            assertEquals(valueRevision, revision, "快照中的 value 与 revision 必须配对: $value/$revision")
        }
        writer.join(5_000)
        assertEquals("v20000", holder.current())
        assertEquals(20_000, holder.revision)
    }

    @Test
    fun `拒绝可变字段并允许 File 与 Charset 等已知不可变值`(@TempDir dir: Path) {
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(MutableFieldConfig(1))
        }
        val frozen = PluginConfigManager.ConfigFreezer.freeze(JdkImmutableConfig()) as JdkImmutableConfig
        assertEquals(java.io.File("settings.json"), frozen.file)
        assertEquals(Charsets.UTF_8, frozen.charset)

        val manager = PluginConfigManager(dir.resolve("config"))
        val prepared = manager.prepare(
            metadata("jdk-config", JdkImmutableConfig::class.java.name),
            JdkImmutableConfig::class.java.classLoader,
        )
        assertEquals(JdkImmutableConfig(), (prepared.typed!!.current() as JdkImmutableConfig))
    }

    @Test
    fun `可变字段配置写入校验拒绝且文件不落盘`(@TempDir dir: Path) {
        val manager = PluginConfigManager(dir.resolve("config"))
        val meta = metadata("mutable-config", MutableFieldConfig::class.java.name)
        val root = tools.jackson.databind.json.JsonMapper.builder().build()
            .createObjectNode().put("threshold", 7)
        assertFailsWith<ConfigBindingException> {
            manager.writeValidated(meta, dir.resolve("unused.jar"), MutableFieldConfig::class.java.classLoader, root)
        }
        assertFalse(java.nio.file.Files.exists(dir.resolve("config/mutable-config.json")))
    }

    @Test
    fun `共享 record DAG 允许冻结而 record 与集合回边被拒绝`() {
        val leaf = LeafRecord("x")
        val frozen = PluginConfigManager.ConfigFreezer.freeze(SharedRecord(leaf, leaf)) as SharedRecord
        assertEquals("x", frozen.first.value)
        assertEquals("x", frozen.second.value)
        val list = mutableListOf<Any?>()
        val cyclic = CyclicRecord(list)
        list += cyclic
        assertFailsWith<ConfigBindingException> {
            PluginConfigManager.ConfigFreezer.freeze(cyclic)
        }
    }

    private fun metadata(id: String, configClass: String?): PluginMetadata {
        val config = if (configClass == null) "" else ""","config":{"class":"$configClass"}"""
        return PluginMetadataParser.parse(
            mapper.readTree(
                """{"schemaVersion":1,"id":"$id","name":"$id","version":"1.0.0","unloadable":true,"entrypoint":"com.example.Entry"$config}""",
            ),
        )
    }
}
