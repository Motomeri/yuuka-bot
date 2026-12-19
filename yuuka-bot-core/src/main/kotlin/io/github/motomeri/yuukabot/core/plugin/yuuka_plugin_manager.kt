package io.github.motomeri.yuukabot.core.plugin

import org.pf4j.AbstractPluginManager
import org.pf4j.DefaultPluginManager
import org.pf4j.PluginDescriptorFinder
import org.pf4j.PluginLoader
import org.pf4j.PluginRepository
import org.pf4j.PluginState
import org.pf4j.PluginStatusProvider
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * YuukaBot 对 PF4J 管理器的唯一集成点.
 *
 * 所有可变生命周期调用由 `PluginLifecycleCoordinator` 在锁内串行触发, 本类只替换描述符、
 * 加载器、仓库与状态提供者, 不自行引入并发.
 *
 * @param pluginDirectory 唯一的插件 JAR 目录.
 */
internal class YuukaPluginManager(
    pluginDirectory: Path,
) : DefaultPluginManager(pluginDirectory) {

    private val acceptedPaths = AtomicReference<Set<Path>>(emptySet())

    init {
        setSystemVersion(HOST_VERSION)
        setResolveRecoveryStrategy(
            AbstractPluginManager.ResolveRecoveryStrategy.IGNORE_PLUGIN_AND_CONTINUE,
        )
    }

    /** 更新允许 PF4J 发现的 JAR 集合; loadPlugin(Path) 仍由协调器显式调用. */
    fun accept(paths: Collection<Path>) {
        acceptedPaths.set(paths.map { it.toAbsolutePath().normalize() }.toSet())
    }

    override fun createPluginDescriptorFinder(): PluginDescriptorFinder =
        yuukaPluginDescriptorFinder()

    override fun createPluginLoader(): PluginLoader = YuukaPluginLoader(this)

    override fun createPluginRepository(): PluginRepository = object : PluginRepository {
        override fun getPluginPaths(): List<Path> =
            acceptedPaths.get().filter { it.fileName.toString().endsWith(".jar") && it.toFile().isFile }
                .sortedBy { it.fileName.toString() }

        override fun deletePluginPath(pluginPath: Path): Boolean = false
    }

    override fun createPluginStatusProvider(): PluginStatusProvider = object : PluginStatusProvider {
        override fun isPluginDisabled(pluginId: String): Boolean = false

        override fun disablePlugin(pluginId: String) = Unit

        override fun enablePlugin(pluginId: String) = Unit
    }

    /** 仅停止指定插件, 不让 PF4J 隐式递归停止依赖方; 顺序由协调器决定. */
    fun stopPluginOnly(pluginId: String): PluginState = stopPlugin(pluginId, false)

    /** 仅卸载指定插件, 不让 PF4J 隐式递归卸载依赖方. */
    fun unloadPluginOnly(pluginId: String): Boolean = unloadPlugin(pluginId, false)
}
