package io.github.motomeri.yuukabot.core.boot

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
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

        val configDirectory = resolveOverride(
            environment,
            paths.home,
            propertyName = "yuuka.paths.config",
            environmentName = "YUUKA_PATHS_CONFIG",
            default = "config",
        )
        val hostConfig = readHostConfig(configDirectory.resolve(HOST_CONFIG_FILE))
        val pluginsDirectory = resolveOverride(
            environment,
            paths.home,
            propertyName = "yuuka.paths.plugins",
            environmentName = "YUUKA_PATHS_PLUGINS",
            default = hostConfig.pluginsDirectory,
        )
        val dataDirectory = resolveOverride(
            environment,
            paths.home,
            propertyName = "yuuka.paths.data",
            environmentName = "YUUKA_PATHS_DATA",
            default = "data",
        )
        val tokenEnv = hostConfig.tokenEnv
        val tokenFromEnvironment = environment.getProperty(tokenEnv)?.takeIf { it.isNotBlank() }
        val configuredToken = hostConfig.token?.takeIf { it.isNotBlank() }
        val explicitToken = tokenFromEnvironment
            ?: environment.getProperty(HostRuntimeProperties.AUTH_TOKEN)?.takeIf { it.isNotBlank() }
            ?: configuredToken
        val effectiveAddress = environment.getProperty("server.address")?.takeIf { it.isNotBlank() }
            ?: hostConfig.address
        if (!isLoopback(effectiveAddress) && explicitToken == null) {
            throw IllegalStateException(
                "Refusing to bind non-loopback effective address $effectiveAddress without an explicit " +
                    "management token; set $tokenEnv or auth.token in config/yuuka-bot.json",
            )
        }

        try {
            Files.createDirectories(configDirectory)
            Files.createDirectories(configDirectory.resolve("plugins"))
            Files.createDirectories(pluginsDirectory)
            Files.createDirectories(dataDirectory)
        } catch (error: IOException) {
            throw IllegalStateException("Failed to create YuukaBot runtime directories", error)
        }

        val properties = mutableMapOf<String, Any>(
            HostRuntimeProperties.HOME to paths.home.toString(),
            HostRuntimeProperties.LOGS_DIRECTORY to paths.logsDirectory.toString(),
            HostRuntimeProperties.CONFIG_DIRECTORY to configDirectory.toString(),
            HostRuntimeProperties.PLUGINS_DIRECTORY to pluginsDirectory.toString(),
            HostRuntimeProperties.DATA_DIRECTORY to dataDirectory.toString(),
            HostRuntimeProperties.AUTH_TOKEN_ENV to tokenEnv,
            "logging.file.name" to paths.logsDirectory.resolve(LOG_FILE_NAME).toString(),
        )
        val consoleOverride = environment.getProperty(HostRuntimeProperties.CONSOLE_ENABLED)
        if (consoleOverride != null) {
            HostBooleanSetting.parse(consoleOverride, HostRuntimeProperties.CONSOLE_ENABLED, true)
        } else {
            properties[HostRuntimeProperties.CONSOLE_ENABLED] = hostConfig.consoleEnabled.toString()
        }
        if (configuredToken != null) {
            properties[HostRuntimeProperties.AUTH_TOKEN] = configuredToken
        }
        val cookieSecureOverride = environment.getProperty(HostRuntimeProperties.AUTH_COOKIE_SECURE)
        if (cookieSecureOverride != null) {
            HostBooleanSetting.parse(cookieSecureOverride, HostRuntimeProperties.AUTH_COOKIE_SECURE, false)
        } else {
            properties[HostRuntimeProperties.AUTH_COOKIE_SECURE] = hostConfig.cookieSecure.toString()
        }
        if (environment.getProperty("server.port") == null) {
            properties["server.port"] = hostConfig.port.toString()
        }
        if (environment.getProperty("server.address") == null) {
            properties["server.address"] = hostConfig.address
        }
        if (environment.getProperty("logging.level.root") == null) {
            properties["logging.level.root"] = hostConfig.logLevel
        }
        environment.propertySources.addFirst(
            MapPropertySource(PROPERTY_SOURCE_NAME, properties),
        )
    }

    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    private fun resolveOverride(
        environment: ConfigurableEnvironment,
        home: Path,
        propertyName: String,
        environmentName: String,
        default: String,
    ): Path {
        val raw = listOf(environment.getProperty(propertyName), environment.getProperty(environmentName))
            .firstOrNull { !it.isNullOrBlank() }
            ?: default
        val candidate = Path.of(raw)
        val resolved = if (candidate.isAbsolute) candidate else home.resolve(candidate)
        return resolved.toAbsolutePath().normalize()
    }

    private fun readHostConfig(path: Path): HostConfig {
        if (!Files.isRegularFile(path)) return HostConfig()
        val root = try {
            mapper.readTree(Files.readString(path))
        } catch (error: Exception) {
            throw IllegalStateException("Invalid host configuration at $path: ${error.message}", error)
        }
        if (!root.isObject) throw IllegalStateException("Host configuration must be a JSON object: $path")
        val obj = root as ObjectNode
        val server = optionalObject(obj, "server", path)
        val auth = optionalObject(obj, "auth", path)
        val plugins = optionalObject(obj, "plugins", path)
        val console = optionalObject(obj, "console", path)
        val logging = optionalObject(obj, "logging", path)
        val address = server?.let { optionalText(it, "address", path) } ?: "127.0.0.1"
        val port = server?.let { optionalInt(it, "port", path) } ?: 8080
        if (port !in 1..65535) throw IllegalStateException("server.port must be in 1..65535")
        val tokenEnv = auth?.let { optionalText(it, "tokenEnv", path) } ?: "YUUKA_AUTH_TOKEN"
        if (tokenEnv.isBlank()) throw IllegalStateException("auth.tokenEnv must not be blank")
        val token = auth?.let { optionalText(it, "token", path) }
        val cookieSecure = auth?.let { optionalBoolean(it, "cookieSecure", path) } ?: false
        val pluginsDirectory = plugins?.let { optionalText(it, "directory", path) } ?: "plugins"
        if (pluginsDirectory.isBlank() || Path.of(pluginsDirectory).isAbsolute) {
            throw IllegalStateException("plugins.directory must be a non-blank relative path")
        }
        val consoleEnabled = console?.let { optionalBoolean(it, "enabled", path) } ?: true
        val logLevel = logging?.let { optionalText(it, "level", path) } ?: "INFO"
        return HostConfig(
            address,
            port,
            tokenEnv,
            token,
            cookieSecure,
            pluginsDirectory,
            consoleEnabled,
            logLevel,
        )
    }

    private fun optionalObject(root: ObjectNode, field: String, path: Path): ObjectNode? {
        val value = root.get(field) ?: return null
        if (!value.isObject) throw IllegalStateException("$field must be an object in $path")
        return value as ObjectNode
    }

    private fun optionalText(root: ObjectNode, field: String, path: Path): String? {
        val value = root.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isString) throw IllegalStateException("$field must be a string in $path")
        return value.asString()
    }

    private fun optionalInt(root: ObjectNode, field: String, path: Path): Int? {
        val value = root.get(field) ?: return null
        if (!value.isInt) throw IllegalStateException("$field must be an integer in $path")
        return value.intValue()
    }

    private fun optionalBoolean(root: ObjectNode, field: String, path: Path): Boolean? {
        val value = root.get(field) ?: return null
        if (!value.isBoolean) throw IllegalStateException("$field must be a boolean in $path")
        return value.booleanValue()
    }

    private fun isLoopback(address: String): Boolean {
        val normalized = address.removePrefix("[").removeSuffix("]")
        return normalized == "127.0.0.1" || normalized == "::1" ||
            normalized.equals("localhost", ignoreCase = true)
    }

    private data class HostConfig(
        val address: String = "127.0.0.1",
        val port: Int = 8080,
        val tokenEnv: String = "YUUKA_AUTH_TOKEN",
        val token: String? = null,
        val cookieSecure: Boolean = false,
        val pluginsDirectory: String = "plugins",
        val consoleEnabled: Boolean = true,
        val logLevel: String = "INFO",
    )

    private companion object {
        private const val PROPERTY_SOURCE_NAME = "yuukaHostPaths"
        private const val LOG_FILE_NAME = "yuuka-bot.log"
        private const val HOST_CONFIG_FILE = "yuuka-bot.json"
        private val mapper = JsonMapper.builder().build()
    }
}
