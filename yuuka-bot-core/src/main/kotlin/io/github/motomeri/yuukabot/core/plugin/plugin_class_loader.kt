package io.github.motomeri.yuukabot.core.plugin

import org.pf4j.BasePluginLoader
import org.pf4j.PluginClassLoader
import org.pf4j.PluginClasspath
import org.pf4j.PluginDescriptor
import org.pf4j.PluginManager
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * YuukaBot 的插件类加载器.
 *
 * 先拒绝宿主内部实现包, 再让宿主共享白名单严格父优先; 白名单父加载失败时继续走 PF4J
 * 的依赖优先 (PDA) 链路. 这样既避免 Spring/Jackson/Kotlin 类身份分裂, 又让插件能加载自身
 * 和声明依赖的私有类.
 *
 * @param pluginManager 所属 PF4J 管理器.
 * @param pluginDescriptor 当前插件描述符.
 * @param parent 宿主应用类加载器.
 */
internal class YuukaPluginClassLoader(
    pluginManager: PluginManager,
    pluginDescriptor: PluginDescriptor,
    parent: ClassLoader,
) : PluginClassLoader(pluginManager, pluginDescriptor, parent) {

    override fun loadClass(name: String): Class<*> = loadYuukaClass(name, resolve = false)

    override fun loadClass(name: String, resolve: Boolean): Class<*> = loadYuukaClass(name, resolve)

    private fun loadYuukaClass(name: String, resolve: Boolean): Class<*> {
        synchronized(getClassLoadingLock(name)) {
            if (isDenied(name)) {
                throw ClassNotFoundException("Access to host-internal class is denied: $name")
            }
            if (isShared(name)) {
                try {
                    val shared = parent.loadClass(name)
                    if (resolve) resolveClass(shared)
                    return shared
                } catch (_: ClassNotFoundException) {
                    // 白名单类型可能由插件私有依赖提供; 父加载失败时继续 PF4J 链路.
                }
            }
            val loaded = super.loadClass(name)
            if (resolve) resolveClass(loaded)
            return loaded
        }
    }

    private fun isDenied(name: String): Boolean =
        DENIED_PREFIXES.any(name::startsWith)

    private fun isShared(name: String): Boolean =
        SHARED_PREFIXES.any(name::startsWith)

    private companion object {
        val DENIED_PREFIXES = listOf(
            "io.github.motomeri.yuukabot.core.",
            "io.github.motomeri.yuukabot.host.",
            "org.springframework.boot.",
        )
        val SHARED_PREFIXES = listOf(
            "java.",
            "javax.",
            "jakarta.",
            "kotlin.",
            "org.jetbrains.annotations.",
            "org.slf4j.",
            "org.springframework.",
            "org.pf4j.",
            "tools.jackson.",
            "com.fasterxml.jackson.annotation.",
            "io.github.motomeri.yuukabot.api.",
            "io.github.motomeri.yuukabot.sdk.",
        )
    }
}

/**
 * 为 PF4J 3.16.0 提供 [YuukaPluginClassLoader] 的自定义加载器.
 *
 * @param manager 创建当前插件的 PF4J 管理器.
 */
internal class YuukaPluginLoader(
    manager: PluginManager,
) : BasePluginLoader(manager, PluginClasspath()) {

    override fun createPluginClassLoader(
        pluginPath: Path,
        pluginDescriptor: PluginDescriptor,
    ): PluginClassLoader = YuukaPluginClassLoader(
        pluginManager = pluginManager,
        pluginDescriptor = pluginDescriptor,
        parent = javaClass.classLoader,
    )
}

/** 对插件 JAR 中重复打包宿主白名单包的情况记录警告; 不阻止可信插件运行. */
internal fun warnAboutBundledHostLibraries(
    pluginId: String,
    pluginPath: Path,
    onWarning: (String) -> Unit,
) {
    val violations = sortedSetOf<String>()
    try {
        JarFile(pluginPath.toFile()).use { jar ->
            for (entry in jar.entries()) {
                val name = entry.name
                if (!name.endsWith(".class")) continue
                val offending = BUNDLED_LIBRARY_PREFIXES.firstOrNull { prefix ->
                    when (prefix) {
                        "org/springframework/" -> !name.startsWith("org/springframework/boot/")
                        else -> name.startsWith(prefix)
                    }
                }
                if (offending != null) violations += offending
            }
        }
    } catch (_: Exception) {
        // 违规扫描只是诊断; JAR 解析错误会由后续加载阶段明确报告.
    }
    if (violations.isNotEmpty()) {
        onWarning(
            "Plugin $pluginId bundles host-provided packages (${violations.joinToString()}): " +
                "these copies are ignored by parent-first loading",
        )
    }
}

private val BUNDLED_LIBRARY_PREFIXES = listOf(
    "org/springframework/",
    "org/pf4j/",
    "kotlin/",
    "tools/jackson/",
    "org/slf4j/",
    "io/github/motomeri/yuukabot/api/",
    "io/github/motomeri/yuukabot/sdk/",
)
