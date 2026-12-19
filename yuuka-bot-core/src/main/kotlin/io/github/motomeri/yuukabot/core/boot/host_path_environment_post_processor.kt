package io.github.motomeri.yuukabot.core.boot

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * 在 Spring 容器与日志系统初始化前注入宿主目录.
 *
 * 解析结果写入 `yuuka.runtime.home`, `yuuka.runtime.logsDirectory` 与 Spring 标准
 * `logging.file.name`, 确保 Logback 打开文件前目录已经存在. 本处理器只处理路径与日志
 * 文件位置, 不读取 `config/yuuka-bot.json`.
 */
class HostPathEnvironmentPostProcessor : EnvironmentPostProcessor, Ordered {

    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        val workingDirectory = Path.of(System.getProperty("user.dir") ?: ".").toAbsolutePath()
        val paths = HostPathResolver.resolve(
            systemProperties = environment.systemProperties,
            environmentVariables = environment.systemEnvironment,
            workingDirectory = workingDirectory,
            declaredLogsDirectory = environment.getProperty("yuuka.paths.logs"),
        )

        try {
            Files.createDirectories(paths.logsDirectory)
        } catch (error: IOException) {
            throw IllegalStateException(
                "Failed to create YuukaBot log directory: ${paths.logsDirectory}",
                error,
            )
        }

        val properties = mapOf(
            HostRuntimeProperties.HOME to paths.home.toString(),
            HostRuntimeProperties.LOGS_DIRECTORY to paths.logsDirectory.toString(),
            "logging.file.name" to paths.logsDirectory.resolve(LOG_FILE_NAME).toString(),
        )
        environment.propertySources.addFirst(
            MapPropertySource(PROPERTY_SOURCE_NAME, properties),
        )
    }

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    private companion object {
        private const val PROPERTY_SOURCE_NAME = "yuukaHostPaths"
        private const val LOG_FILE_NAME = "yuuka-bot.log"
    }
}
