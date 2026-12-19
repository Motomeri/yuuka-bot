package io.github.motomeri.yuukabot.host

import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 不经过 Spring TestContext 缓存, 真实启动并关闭上下文, 验证 onStop Error 不阻断整机关闭.
 */
class CatastrophicPluginShutdownTest {

    @Test
    fun `onStop 抛 AssertionError 时插件与宿主上下文仍完成关闭`() {
        val home = Path.of(System.getProperty("java.io.tmpdir"))
            .resolve("catastrophic-home-${System.nanoTime()}")
            .toAbsolutePath().normalize()
        TestPluginBundles.buildBadPlugins(home.resolve("plugins"))
        val previousHome = System.getProperty("yuuka.home")
        val originalLog = Path.of(previousHome).resolve("logs").resolve("yuuka-bot.log")
        val beforeStopErrors = if (Files.exists(originalLog)) {
            Files.readAllLines(originalLog).count { it.contains("Plugin onStop hook failed: id=it-bad-stop") }
        } else {
            0
        }
        try {
            System.setProperty("yuuka.home", home.toString())
            val context = SpringApplicationBuilder(YuukaBotApplication::class.java)
                .web(WebApplicationType.SERVLET)
                .properties(
                    "server.port=0",
                    "yuuka.auth.token=catastrophic-token",
                    "logging.level.root=INFO",
                )
                .registerShutdownHook(false)
                .run()
            assertTrue(context.isActive)

            context.close()

            assertFalse(context.isActive)
            val log = Files.readString(originalLog)
            val stopErrors = log.lines().count { it.contains("Plugin onStop hook failed: id=it-bad-stop") }
            assertTrue(stopErrors > beforeStopErrors, log.takeLast(4_000))
            assertTrue(log.contains("Plugin system stopped"), log.takeLast(4_000))
        } finally {
            if (previousHome == null) System.clearProperty("yuuka.home")
            else System.setProperty("yuuka.home", previousHome)
            if (Files.exists(home)) {
                Files.walk(home).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
                }
            }
        }
    }
}
