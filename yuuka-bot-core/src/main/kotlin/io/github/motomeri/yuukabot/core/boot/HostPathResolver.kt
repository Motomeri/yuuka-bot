package io.github.motomeri.yuukabot.core.boot

import java.nio.file.Path

/**
 * 宿主解析后的运行目录.
 *
 * @property home 解析后的绝对 YUUKA_HOME 目录.
 * @property logsDirectory 解析后的绝对日志目录.
 */
internal data class HostPaths(
    val home: Path,
    val logsDirectory: Path,
)

/**
 * 宿主目录解析器.
 *
 * YUUKA_HOME 按系统属性 `yuuka.home`, 环境变量 `YUUKA_HOME`, 进程工作目录的顺序命中.
 * 日志目录优先取系统属性 `yuuka.paths.logs`, 其次环境变量 `YUUKA_PATHS_LOGS`, 再其次
 * Spring Environment 中声明的 `yuuka.paths.logs`, 最后使用 `YUUKA_HOME/logs`. 相对路径
 * 始终相对 YUUKA_HOME 解析, 返回值均为规范化绝对路径.
 */
internal object HostPathResolver {

    private const val HOME_PROPERTY = "yuuka.home"
    private const val HOME_ENVIRONMENT = "YUUKA_HOME"
    private const val LOGS_PROPERTY = "yuuka.paths.logs"
    private const val LOGS_ENVIRONMENT = "YUUKA_PATHS_LOGS"

    /**
     * 解析宿主目录.
     *
     * @param systemProperties JVM 系统属性, 例如 `-Dyuuka.home=...`.
     * @param environmentVariables 进程环境变量.
     * @param workingDirectory 进程工作目录, 用于兜底 HOME 及解析相对 HOME.
     * @param declaredLogsDirectory Spring Environment 提供的日志目录覆盖值, 可为 null.
     * @return 规范化绝对 HOME 与日志目录.
     * @throws java.nio.file.InvalidPathException 路径文本包含当前平台非法字符时抛出.
     */
    fun resolve(
        systemProperties: Map<String, *>,
        environmentVariables: Map<String, *>,
        workingDirectory: Path,
        declaredLogsDirectory: String? = null,
    ): HostPaths {
        val workingBase = workingDirectory.toAbsolutePath().normalize()
        val configuredHome = firstNonBlank(
            systemProperties[HOME_PROPERTY] as? String,
            environmentVariables[HOME_ENVIRONMENT] as? String,
        )
        val home = if (configuredHome == null) {
            workingBase
        } else {
            resolveAgainst(workingBase, configuredHome)
        }

        val configuredLogs = firstNonBlank(
            systemProperties[LOGS_PROPERTY] as? String,
            environmentVariables[LOGS_ENVIRONMENT] as? String,
            declaredLogsDirectory,
        )
        val logsDirectory = if (configuredLogs == null) {
            home.resolve("logs").normalize()
        } else {
            resolveAgainst(home, configuredLogs)
        }

        return HostPaths(home = home, logsDirectory = logsDirectory)
    }

    private fun resolveAgainst(base: Path, rawPath: String): Path {
        val candidate = Path.of(rawPath)
        val resolved = if (candidate.isAbsolute) candidate else base.resolve(candidate)
        return resolved.normalize()
    }

    private fun firstNonBlank(vararg candidates: String?): String? =
        candidates.firstOrNull { !it.isNullOrBlank() }
}
