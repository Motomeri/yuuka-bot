package io.github.motomeri.yuukabot.core.plugin

import org.pf4j.CompoundPluginDescriptorFinder
import org.pf4j.PluginDependency
import org.pf4j.PluginDescriptor
import org.pf4j.PluginDescriptorFinder
import java.nio.file.Path

/**
 * PF4J 描述符与完整宿主元数据的组合.
 *
 * PF4J 只读取它理解的字段; `config`, `web`, `panels` 等由宿主通过 [metadata] 消费.
 *
 * @property metadata 已严格校验的完整元数据.
 */
internal class YuukaPluginDescriptor(
    val metadata: PluginMetadata,
) : PluginDescriptor {
    private val dependencies: List<PluginDependency> = metadata.dependencies.map { dependency ->
        val optionalMarker = if (dependency.optional) "?" else ""
        PluginDependency("${dependency.id}$optionalMarker@${dependency.version}")
    }

    override fun getPluginId(): String = metadata.id

    override fun getPluginDescription(): String? = metadata.description

    override fun getPluginClass(): String = metadata.entrypoint

    override fun getVersion(): String = metadata.version

    override fun getRequires(): String = metadata.requires

    override fun getProvider(): String? = metadata.provider

    override fun getLicense(): String? = metadata.license

    override fun getDependencies(): List<PluginDependency> = dependencies
}

/**
 * 从插件 JAR 根读取 `plugin.json` 的 PF4J 描述符查找器.
 *
 * 查找发生在类加载器创建之前, 因此只直接读取 ZIP 条目, 不依赖插件类路径.
 */
internal class YuukaPluginDescriptorFinder : PluginDescriptorFinder {
    override fun isApplicable(pluginPath: Path): Boolean =
        pluginPath.fileName.toString().endsWith(".jar", ignoreCase = true)

    override fun find(pluginPath: Path): PluginDescriptor =
        YuukaPluginDescriptor(PluginMetadataParser.readFromJar(pluginPath))
}

/** 创建仅含 Yuuka 描述符读取器的复合查找器. */
internal fun yuukaPluginDescriptorFinder(): PluginDescriptorFinder =
    CompoundPluginDescriptorFinder().add(YuukaPluginDescriptorFinder())
