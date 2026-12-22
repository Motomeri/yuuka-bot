package io.github.motomeri.yuukabot.core.boot

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class HostPathResolverTest {

    private val workingDirectory: Path = Path.of("").toAbsolutePath().normalize()

    @Test
    fun `没有配置时使用工作目录与默认 logs 子目录`() {
        val paths = resolve()

        assertEquals(workingDirectory, paths.home)
        assertEquals(workingDirectory.resolve("logs"), paths.logsDirectory)
    }

    @Test
    fun `系统属性优先于环境变量与工作目录`() {
        val paths = resolve(
            systemProperties = mapOf("yuuka.home" to "from-system"),
            environmentVariables = mapOf("YUUKA_HOME" to "from-environment"),
        )

        assertEquals(workingDirectory.resolve("from-system"), paths.home)
        assertEquals(workingDirectory.resolve("from-system").resolve("logs"), paths.logsDirectory)
    }

    @Test
    fun `没有系统属性时使用环境变量`() {
        val paths = resolve(
            environmentVariables = mapOf("YUUKA_HOME" to "from-environment"),
        )

        assertEquals(workingDirectory.resolve("from-environment"), paths.home)
        assertEquals(
            workingDirectory.resolve("from-environment").resolve("logs"),
            paths.logsDirectory,
        )
    }

    @Test
    fun `空白配置被忽略并继续回退`() {
        val paths = resolve(
            systemProperties = mapOf("yuuka.home" to "  "),
            environmentVariables = mapOf("YUUKA_HOME" to "from-environment"),
            declaredLogsDirectory = "  ",
        )

        assertEquals(workingDirectory.resolve("from-environment"), paths.home)
        assertEquals(
            workingDirectory.resolve("from-environment").resolve("logs"),
            paths.logsDirectory,
        )
    }

    @Test
    fun `绝对 HOME 被规范化且日志相对 HOME 而非工作目录解析`() {
        val absoluteHome = workingDirectory.resolve("absolute/./runtime-home").normalize()

        val paths = resolve(
            systemProperties = mapOf(
                "yuuka.home" to absoluteHome.toString(),
                "yuuka.paths.logs" to "custom/./logs",
            ),
        )

        assertEquals(absoluteHome, paths.home)
        assertEquals(absoluteHome.resolve("custom/logs"), paths.logsDirectory)
    }

    @Test
    fun `日志目录绝对覆盖不受 HOME 影响`() {
        val absoluteLogs = workingDirectory.resolve("other/logs/../audit").normalize()

        val paths = resolve(
            systemProperties = mapOf(
                "yuuka.home" to "runtime",
                "yuuka.paths.logs" to absoluteLogs.toString(),
            ),
        )

        assertEquals(workingDirectory.resolve("runtime"), paths.home)
        assertEquals(workingDirectory.resolve("other/audit"), paths.logsDirectory)
    }

    @Test
    fun `日志覆盖按系统属性, 环境变量, 声明值的顺序生效`() {
        val fromSystem = resolve(
            systemProperties = mapOf("yuuka.paths.logs" to "system-logs"),
            environmentVariables = mapOf("YUUKA_PATHS_LOGS" to "environment-logs"),
            declaredLogsDirectory = "declared-logs",
        )
        val fromEnvironment = resolve(
            environmentVariables = mapOf("YUUKA_PATHS_LOGS" to "environment-logs"),
            declaredLogsDirectory = "declared-logs",
        )
        val fromDeclared = resolve(declaredLogsDirectory = "declared-logs")

        assertEquals(workingDirectory.resolve("system-logs"), fromSystem.logsDirectory)
        assertEquals(workingDirectory.resolve("environment-logs"), fromEnvironment.logsDirectory)
        assertEquals(workingDirectory.resolve("declared-logs"), fromDeclared.logsDirectory)
    }

    private fun resolve(
        systemProperties: Map<String, *> = emptyMap<String, String>(),
        environmentVariables: Map<String, *> = emptyMap<String, String>(),
        declaredLogsDirectory: String? = null,
    ): HostPaths = HostPathResolver.resolve(
        systemProperties = systemProperties,
        environmentVariables = environmentVariables,
        workingDirectory = workingDirectory,
        declaredLogsDirectory = declaredLogsDirectory,
    )
}
