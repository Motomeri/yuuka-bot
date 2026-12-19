package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.management.PluginState
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginCatalogTest {

    @Test
    fun `菱形依赖形成拓扑顺序并保持共享父节点`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa", unloadable = false))
        writeJar(plugins, "b.jar", metadata("bb", deps = """{"id":"aa"}"""))
        writeJar(plugins, "c.jar", metadata("cc", deps = """{"id":"aa"}"""))
        writeJar(plugins, "d.jar", metadata("dd", deps = """{"id":"bb"},{"id":"cc"}"""))
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertEquals(setOf("aa", "bb", "cc", "dd"), report.discovered.toSet())
        assertTrue(report.errors.isEmpty())
        val order = catalog.order
        assertTrue(order.indexOf("aa") < order.indexOf("bb"))
        assertTrue(order.indexOf("aa") < order.indexOf("cc"))
        assertTrue(order.indexOf("bb") < order.indexOf("dd"))
        assertTrue(order.indexOf("cc") < order.indexOf("dd"))
        assertEquals(listOf("bb", "cc"), catalog.dependents("aa").sorted())
        assertEquals(setOf("aa", "bb", "cc", "dd"), catalog.requiredClosure("dd"))
        assertEquals(PluginState.DISCOVERED, catalog.record("dd")!!.state)
    }

    @Test
    fun `缺失的必需依赖会沿依赖方递归拒绝`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "b.jar", metadata("bb", deps = """{"id":"missing"}"""))
        writeJar(plugins, "d.jar", metadata("dd", deps = """{"id":"bb"}"""))
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertEquals(PluginState.REJECTED, catalog.record("bb")!!.state)
        assertTrue(catalog.record("bb")!!.failureReason!!.contains("missing"))
        assertEquals(PluginState.REJECTED, catalog.record("dd")!!.state)
        assertTrue(catalog.record("dd")!!.failureReason!!.contains("not loadable"))
        assertTrue("bb" in report.errors && "dd" in report.errors)
    }

    @Test
    fun `可选依赖缺失不阻塞且存在时排在依赖方之前`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa"))
        writeJar(
            plugins,
            "b.jar",
            metadata("bb", deps = """{"id":"missing","optional":true},{"id":"aa","optional":true}"""),
        )
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertTrue(report.errors.isEmpty())
        assertEquals(PluginState.DISCOVERED, catalog.record("bb")!!.state)
        assertEquals(listOf("aa"), catalog.optionalDependencies("bb"))
        assertTrue(catalog.order.indexOf("aa") < catalog.order.indexOf("bb"))
    }

    @Test
    fun `可选依赖版本不满足时按不可用处理而非拒绝`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa", version = "1.0.0"))
        writeJar(
            plugins,
            "b.jar",
            metadata("bb", deps = """{"id":"aa","version":">=2.0.0","optional":true}"""),
        )
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertTrue(report.errors.isEmpty())
        assertEquals(PluginState.DISCOVERED, catalog.record("bb")!!.state)
        assertTrue(catalog.optionalDependencies("bb").isEmpty())
    }

    @Test
    fun `必需依赖版本不满足与宿主版本不满足均被拒绝`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa", version = "1.0.0"))
        writeJar(
            plugins,
            "b.jar",
            metadata("bb", deps = """{"id":"aa","version":">=2.0.0"}"""),
        )
        writeJar(plugins, "c.jar", metadata("cc", requires = ">=9.0.0"))
        val catalog = PluginCatalog(plugins)

        catalog.scan()

        assertEquals(PluginState.REJECTED, catalog.record("bb")!!.state)
        assertTrue(catalog.record("bb")!!.failureReason!!.contains("version"))
        assertEquals(PluginState.REJECTED, catalog.record("cc")!!.state)
        assertTrue(catalog.record("cc")!!.failureReason!!.contains("host version"))
    }

    @Test
    fun `循环依赖中的所有环节点被拒绝`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa", deps = """{"id":"bb"}"""))
        writeJar(plugins, "b.jar", metadata("bb", deps = """{"id":"aa"}"""))
        writeJar(plugins, "c.jar", metadata("cc"))
        val catalog = PluginCatalog(plugins)

        catalog.scan()

        assertEquals(PluginState.REJECTED, catalog.record("aa")!!.state)
        assertEquals(PluginState.REJECTED, catalog.record("bb")!!.state)
        assertEquals(PluginState.DISCOVERED, catalog.record("cc")!!.state)
        assertTrue(catalog.record("aa")!!.failureReason!!.contains("cycle"))
    }

    @Test
    fun `同 ID 的多个 JAR 全部拒绝并报告重复`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "first.jar", metadata("same"))
        writeJar(plugins, "second.jar", metadata("same"))
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertEquals(PluginState.REJECTED, catalog.record("same")!!.state)
        assertTrue(catalog.record("same")!!.failureReason!!.contains("duplicate plugin id"))
        assertTrue(report.errors["same"]!!.contains("first.jar"))
    }

    @Test
    fun `无法解析元数据的 JAR 记录文件名错误且不阻止其它插件`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "broken.jar", """{"schemaVersion":1,"id":"Broken"}""")
        writeJar(plugins, "good.jar", metadata("good"))
        val catalog = PluginCatalog(plugins)

        val report = catalog.scan()

        assertEquals(PluginState.DISCOVERED, catalog.record("good")!!.state)
        assertTrue(report.errors.keys.any { it == "broken.jar" })
    }

    @Test
    fun `重扫保留已加载运行事实并报告待重载或缺失`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "a.jar", metadata("aa"))
        writeJar(plugins, "b.jar", metadata("bb"))
        val catalog = PluginCatalog(plugins)
        catalog.scan()
        catalog.record("aa")!!.apply {
            runtimeLoaded = true
            state = PluginState.STARTED
        }
        catalog.record("bb")!!.apply {
            runtimeLoaded = true
            state = PluginState.STARTED
        }
        writeJar(plugins, "a.jar", metadata("aa").replace("\"name\":\"aa\"", "\"name\":\"aa changed\""))
        Files.delete(plugins.resolve("b.jar"))

        val report = catalog.scan()

        assertEquals(listOf("aa"), report.pendingReload)
        assertEquals(PluginState.STARTED, catalog.record("aa")!!.state)
        assertEquals("aa", catalog.record("aa")!!.metadata.name)
        assertEquals(PluginState.STARTED, catalog.record("bb")!!.state)
        assertTrue(report.errors["bb"]!!.contains("missing"))
        assertTrue(catalog.acceptedPaths().any { it.fileName.toString() == "a.jar" })
    }

    @Test
    fun `未加载 JAR 删除后在重扫中移除`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "gone.jar", metadata("gone"))
        val catalog = PluginCatalog(plugins)
        catalog.scan()
        Files.delete(plugins.resolve("gone.jar"))

        val report = catalog.scan()

        assertEquals(listOf("gone"), report.removed)
        assertNull(catalog.record("gone"))
    }

    @Test
    fun `运行中插件目录出现同 ID 新 JAR 时重扫显式报错且不改运行事实`(@TempDir dir: Path) {
        val plugins = dir.resolve("plugins")
        writeJar(plugins, "aa.jar", metadata("aa"))
        val catalog = PluginCatalog(plugins)
        catalog.scan()
        catalog.record("aa")!!.apply {
            runtimeLoaded = true
            state = PluginState.STARTED
        }
        writeJar(plugins, "aa-copy.jar", metadata("aa"))

        val report = catalog.scan()

        assertEquals(PluginState.STARTED, catalog.record("aa")!!.state)
        assertTrue(report.errors["aa"]!!.contains("duplicate plugin id"))
        assertTrue(report.pendingReload.isNotEmpty())
    }

    private fun metadata(
        id: String,
        version: String = "1.0.0",
        requires: String = ">=0.1.0",
        unloadable: Boolean = true,
        deps: String = "",
    ): String =
        """{"schemaVersion":1,"id":"$id","name":"$id","version":"$version","requires":"$requires","unloadable":$unloadable,"entrypoint":"com.example.$id.Entry","dependencies":[$deps]}"""

    private fun writeJar(directory: Path, fileName: String, metadata: String) {
        Files.createDirectories(directory)
        JarOutputStream(Files.newOutputStream(directory.resolve(fileName))).use { jar ->
            jar.putNextEntry(JarEntry("plugin.json"))
            jar.write(metadata.toByteArray(StandardCharsets.UTF_8))
            jar.closeEntry()
        }
    }
}
