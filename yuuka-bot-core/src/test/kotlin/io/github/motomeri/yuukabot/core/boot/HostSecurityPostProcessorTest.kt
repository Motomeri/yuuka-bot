package io.github.motomeri.yuukabot.core.boot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import io.github.motomeri.yuukabot.core.web.HostSecuritySettings
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class HostSecurityPostProcessorTest {

    @Test
    fun `有效地址被外部覆盖为非回环且无显式密钥时拒绝启动`(@TempDir home: Path) {
        val error = withHome(home) {
            assertFailsWith<IllegalStateException> {
                runPostProcessor(home, mapOf("server.address" to "0.0.0.0"))
            }
        }
        assertTrue(error.message!!.contains("0.0.0.0"))
        assertTrue(error.message!!.contains("REVIEW_UNSET_TOKEN"))
    }

    @Test
    fun `有效非回环地址配合显式密钥允许启动并保留覆盖值`(@TempDir home: Path) {
        val environment = withHome(home) {
            runPostProcessor(
                home,
                mapOf(
                    "server.address" to "0.0.0.0",
                    "yuuka.auth.token" to "explicit-review-token",
                ),
            )
        }
        assertEquals("0.0.0.0", environment.getProperty("server.address"))
        assertEquals("explicit-review-token", environment.getProperty(HostRuntimeProperties.AUTH_TOKEN))
    }

    @Test
    fun `默认回环地址无密钥仍允许生成临时密钥`(@TempDir home: Path) {
        val environment = withHome(home) {
            runPostProcessor(home, emptyMap())
        }
        assertEquals("127.0.0.1", environment.getProperty("server.address"))
        assertEquals("false", environment.getProperty("yuuka.auth.cookie-secure", "false"))
    }

    @Test
    fun `空或非法布尔覆盖拒绝启动而合法非严格字面量生效`(@TempDir home: Path) {
        for ((name, raw) in listOf(
            "yuuka.console.enabled" to "",
            "yuuka.console.enabled" to "maybe",
            "yuuka.auth.cookie-secure" to " ",
            "yuuka.auth.cookie-secure" to "enabled",
        )) {
            withHome(home) {
                assertFailsWith<IllegalStateException>("$name='$raw'") {
                    runPostProcessor(home, mapOf(name to raw))
                }
            }
        }
        val environment = withHome(home) {
            runPostProcessor(
                home,
                mapOf("yuuka.console.enabled" to "off", "yuuka.auth.cookie-secure" to "FALSE"),
            )
        }
        val settings = HostSecuritySettings(environment)
        assertFalse(settings.consoleEnabled)
        assertFalse(settings.cookieSecure)
    }

    private fun <T> withHome(home: Path, block: () -> T): T {
        val previousHome = System.getProperty("yuuka.home")
        try {
            System.setProperty("yuuka.home", home.toString())
            return block()
        } finally {
            if (previousHome == null) System.clearProperty("yuuka.home") else System.setProperty("yuuka.home", previousHome)
        }
    }

    private fun runPostProcessor(
        home: Path,
        overrides: Map<String, Any>,
    ): StandardEnvironment {
        val configDirectory = home.resolve("config")
        Files.createDirectories(configDirectory)
        Files.writeString(
            configDirectory.resolve("yuuka-bot.json"),
            """{"schemaVersion":1,"server":{"address":"127.0.0.1","port":8080},"auth":{"tokenEnv":"REVIEW_UNSET_TOKEN","token":null}}""",
        )
        val environment = StandardEnvironment()
        if (overrides.isNotEmpty()) {
            environment.propertySources.addFirst(MapPropertySource("review-overrides", overrides))
        }
        HostPathEnvironmentPostProcessor().postProcessEnvironment(
            environment,
            SpringApplication(Anchor::class.java),
        )
        return environment
    }

    private class Anchor
}
