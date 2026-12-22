package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.adapter.PlatformAdapterProvider
import io.github.motomeri.yuukabot.api.bot.BotCatalog
import io.github.motomeri.yuukabot.api.bot.BotOperations
import io.github.motomeri.yuukabot.api.bot.BotRouting
import io.github.motomeri.yuukabot.api.bot.BotViewQuery
import io.github.motomeri.yuukabot.api.message.MessageSegmentCodec
import io.github.motomeri.yuukabot.core.bot.AdapterSupervisor
import io.github.motomeri.yuukabot.core.bot.BotSystem
import io.github.motomeri.yuukabot.core.message.MessageSegmentsImpl
import io.github.motomeri.yuukabot.sdk.plugin.AbstractYuukaPlugin
import io.github.motomeri.yuukabot.sdk.plugin.PluginBridge
import io.github.motomeri.yuukabot.sdk.plugin.PluginRuntimeContext
import io.github.motomeri.yuukabot.sdk.plugin.PluginScheduler
import io.github.motomeri.yuukabot.sdk.web.PluginWebRoutes
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 插件实例与隔离 Spring 子容器之间的桥接实现.
 *
 * 每个实例创建独立 `AnnotationConfigApplicationContext`, 其 parent 为多 parent 只读门面.
 * 启动时先注册插件作用域对象, 再扫描 refresh 并收集 SPI；任一步失败都会关闭子容器并把
 * 异常交回 PF4J 标记 FAILED, 不留下半初始化实例.
 *
 * @param hostContext 宿主根 Spring 上下文.
 * @param botSystem 宿主 Bot v2 运行时.
 * @param messageSegments 宿主消息段服务, 用于动态挂载插件 Codec.
 * @param extensions 插件贡献注册表.
 * @param adapterSupervisor 受信适配器监督者.
 */
internal class PluginSpringBridge(
    private val hostContext: ApplicationContext,
    private val botSystem: BotSystem,
    private val messageSegments: MessageSegmentsImpl,
    private val extensions: PluginExtensionRegistry,
    private val adapterSupervisor: AdapterSupervisor,
) : PluginBridge {

    private data class AttachedInstance(
        val runtime: PluginRuntimeContext,
        var context: AnnotationConfigApplicationContext? = null,
        var codecRegistrations: List<AutoCloseable> = emptyList(),
    )

    private val attached = IdentityHashMap<AbstractYuukaPlugin, AttachedInstance>()
    private val metadataByPlugin = ConcurrentHashMap<String, PluginMetadata>()
    private val activeContexts = ConcurrentHashMap<String, AnnotationConfigApplicationContext>()
    private val healthContributions = ConcurrentHashMap<String, Map<String, io.github.motomeri.yuukabot.api.plugin.HealthContributor>>()
    private val contextSequence = AtomicLong()

    /** 协调器在 attach 前登记本次加载的元数据, 供扫描包与卸载约束使用. */
    fun registerMetadata(metadata: PluginMetadata) {
        metadataByPlugin[metadata.id] = metadata
    }

    /** 返回当前仍打开的插件子容器, 供依赖边构建与诊断查询. */
    fun contextOf(pluginId: String): AnnotationConfigApplicationContext? = activeContexts[pluginId]

    /** 返回某插件收集到的健康贡献快照. */
    fun healthOf(pluginId: String): Map<String, io.github.motomeri.yuukabot.api.plugin.HealthContributor> =
        healthContributions[pluginId].orEmpty()

    @Synchronized
    override fun attach(plugin: AbstractYuukaPlugin, runtime: PluginRuntimeContext) {
        check(!attached.containsKey(plugin)) { "plugin instance is already attached: ${runtime.pluginId}" }
        plugin.attach(this, runtime)
        attached[plugin] = AttachedInstance(runtime)
    }

    override fun start(plugin: AbstractYuukaPlugin) {
        val state = synchronized(this) { attached[plugin] }
            ?: throw IllegalStateException("plugin has not been attached to the host bridge")
        val runtime = state.runtime
        val metadata = metadataByPlugin[runtime.pluginId]
            ?: throw IllegalStateException("plugin metadata is not registered: ${runtime.pluginId}")
        val scope = extensions.scope(runtime.pluginId)
            ?: throw IllegalStateException("plugin scope is not open: ${runtime.pluginId}")
        var context: AnnotationConfigApplicationContext? = null
        var startHookInvoked = false
        withPluginMdc(runtime.pluginId) {
            try {
                val created = buildContext(plugin, runtime, metadata, scope)
                context = created
                state.context = created
                activeContexts[runtime.pluginId] = created
                val registrations = collectExtensions(runtime.pluginId, metadata, created, scope)
                state.codecRegistrations = registrations
                startHookInvoked = true
                plugin.invokeOnStartForHost(runtime)
                val adapterProviders = context.getBeansOfType(PlatformAdapterProvider::class.java)
                adapterSupervisor.start(runtime.pluginId, adapterProviders)
                logger.info("Plugin started: id={}, version={}", runtime.pluginId, runtime.pluginVersion)
            } catch (error: Throwable) {
                var rollbackFatal: VirtualMachineError? = null
                fun captureRollback(step: String, failure: Throwable?) {
                    if (failure == null) return
                    logger.error("Plugin rollback cleanup failed: id={}, step={}", runtime.pluginId, step, failure)
                    val vm = failure.findVirtualMachineError() ?: return
                    val existing = rollbackFatal
                    if (existing == null) rollbackFatal = vm
                    else if (existing !== vm) existing.addSuppressed(vm)
                }
                try {
                    adapterSupervisor.stop(runtime.pluginId)
                } catch (failure: Throwable) {
                    captureRollback("adapter-stop", failure)
                }
                if (!adapterSupervisor.awaitEventDelivery(java.time.Duration.ofSeconds(5))) {
                    logger.warn("Bot event delivery did not drain before rollback revoke: id={}", runtime.pluginId)
                }
                if (startHookInvoked) {
                    try {
                        plugin.invokeOnStopForHost()
                    } catch (rollbackError: Throwable) {
                        logger.error("Plugin onStop rollback failed: id={}", runtime.pluginId, rollbackError)
                        rollbackFatal = rollbackError.findVirtualMachineError()
                    }
                }
                try {
                    extensions.revoke(runtime.pluginId)
                } catch (failure: Throwable) {
                    captureRollback("extensions-revoke", failure)
                }
                state.codecRegistrations.forEach { registration ->
                    try {
                        registration.close()
                    } catch (failure: Throwable) {
                        captureRollback("codec-close", failure)
                    }
                }
                state.codecRegistrations = emptyList()
                activeContexts.remove(runtime.pluginId)
                healthContributions.remove(runtime.pluginId)
                state.context = null
                val created = context
                if (created != null) {
                    try {
                        created.close()
                    } catch (failure: Throwable) {
                        captureRollback("context-close", failure)
                    }
                }
                logger.error(
                    "Plugin start transaction failed: id={}, reason={}",
                    runtime.pluginId,
                    error.message ?: error.javaClass.simpleName,
                    error,
                )
                val primaryFatal = error.findVirtualMachineError()
                if (primaryFatal != null) {
                    rollbackFatal?.takeIf { it !== primaryFatal }?.let(primaryFatal::addSuppressed)
                    throw primaryFatal
                }
                rollbackFatal?.let { fatal ->
                    fatal.addSuppressed(error)
                    throw fatal
                }
                throw IllegalStateException(
                    "Plugin start failed at bridge stage (${runtime.pluginId}): ${error.message}",
                    error,
                )
            }
        }
    }

    override fun stop(plugin: AbstractYuukaPlugin) {
        val state = synchronized(this) { attached[plugin] } ?: return
        val runtime = state.runtime
        val context = state.context ?: return
        withPluginMdc(runtime.pluginId) {
            state.context = null
            activeContexts.remove(runtime.pluginId)
            healthContributions.remove(runtime.pluginId)
            var fatalError: VirtualMachineError? = null
            fun captureStop(step: String, failure: Throwable?) {
                if (failure == null) return
                if (step == "on-stop") {
                    logger.error("Plugin onStop hook failed: id={}", runtime.pluginId, failure)
                } else {
                    logger.error("Plugin stop cleanup failed: id={}, step={}", runtime.pluginId, step, failure)
                }
                val vm = failure.findVirtualMachineError() ?: return
                val existing = fatalError
                if (existing == null) fatalError = vm
                else if (existing !== vm) existing.addSuppressed(vm)
            }
            try {
                adapterSupervisor.stop(runtime.pluginId)
            } catch (failure: Throwable) {
                captureStop("adapter-stop", failure)
            }
            if (!adapterSupervisor.awaitEventDelivery(java.time.Duration.ofSeconds(5))) {
                logger.warn("Bot event delivery did not drain before plugin revoke: id={}", runtime.pluginId)
            }
            // 先撤销宿主可追踪副作用, 再执行插件自有资源清理, 最后关闭子容器.
            try {
                extensions.revoke(runtime.pluginId)
            } catch (failure: Throwable) {
                captureStop("extensions-revoke", failure)
            }
            state.codecRegistrations.forEach { registration ->
                try {
                    registration.close()
                } catch (failure: Throwable) {
                    captureStop("codec-close", failure)
                }
            }
            state.codecRegistrations = emptyList()
            try {
                plugin.invokeOnStopForHost()
            } catch (error: Throwable) {
                captureStop("on-stop", error)
            } finally {
                try {
                    context.close()
                } catch (failure: Throwable) {
                    captureStop("context-close", failure)
                }
                synchronized(this) { attached.remove(plugin) }
                logger.info("Plugin stopped: id={}", runtime.pluginId)
            }
            fatalError?.let { throw it }
        }
    }

    /** 启动失败后由协调器撤销桥接状态, 防止后续再次使用同一实例. */
    fun discard(plugin: AbstractYuukaPlugin) {
        synchronized(this) { attached.remove(plugin) }
    }

    /** 仅按插件 ID 清理桥接状态, 不访问 PF4J 的延迟实例化字段. */
    fun discardByPluginId(pluginId: String) {
        synchronized(this) {
            attached.entries.removeIf { it.value.runtime.pluginId == pluginId }
        }
    }

    private fun buildContext(
        plugin: AbstractYuukaPlugin,
        runtime: PluginRuntimeContext,
        metadata: PluginMetadata,
        scope: PluginScope,
    ): AnnotationConfigApplicationContext {
        val parents = mutableListOf<ApplicationContext>()
        for (dependency in metadata.dependencies) {
            val dependencyContext = activeContexts[dependency.id] ?: continue
            parents += dependencyContext
        }
        parents += hostContext

        val context = AnnotationConfigApplicationContext()
        context.id = "yuuka-plugin-${metadata.id}-${contextSequence.incrementAndGet()}"
        context.displayName = "Yuuka plugin context: ${metadata.id}"
        context.classLoader = plugin.javaClass.classLoader
        context.setParent(MultiParentApplicationContext(parents.toList()))

        val factory = context.beanFactory
        factory.registerSingleton("yuukaPluginRuntimeContext", runtime)
        factory.registerSingleton("yuukaPluginEventBus", scope.eventBus)
        factory.registerSingleton("yuukaPluginScheduler", scope.scheduler)
        factory.registerSingleton("yuukaPluginWebRoutes", scope.web)
        runtime.config?.let { factory.registerSingleton("yuukaPluginConfig", it) }
        runtime.rawConfig?.let { factory.registerSingleton("yuukaPluginRawConfig", it) }
        // 注入宿主单例可避免同一接口被父链重复解析; 实例与宿主全局 Bean 相同.
        factory.registerSingleton("yuukaPluginBotCatalog", botSystem)
        factory.registerSingleton("yuukaPluginBotViewQuery", botSystem)
        factory.registerSingleton("yuukaPluginBotOperations", botSystem)
        factory.registerSingleton("yuukaPluginBotRouting", botSystem)

        if (metadata.basePackages.isNotEmpty()) {
            context.scan(*metadata.basePackages.toTypedArray())
        }
        context.refresh()
        return context
    }

    private fun collectExtensions(
        pluginId: String,
        metadata: PluginMetadata,
        context: AnnotationConfigApplicationContext,
        scope: PluginScope,
    ): List<AutoCloseable> {
        val adapterProviders = context.getBeansOfType(
            PlatformAdapterProvider::class.java,
        )
        if (adapterProviders.isNotEmpty() && metadata.unloadable) {
            throw IllegalStateException("adapter plugin must not be unloadable")
        }
        healthContributions[pluginId] = context.getBeansOfType(
            io.github.motomeri.yuukabot.api.plugin.HealthContributor::class.java,
        )
        val codecs = context.getBeansOfType(MessageSegmentCodec::class.java)
        val registrations = mutableListOf<AutoCloseable>()
        try {
            for ((beanName, codec) in codecs) {
                registrations += try {
                    messageSegments.registerAdditional(pluginId, codec)
                } catch (error: IllegalArgumentException) {
                    throw IllegalStateException(
                        "duplicate segment type: ${codec.typeId} (bean $beanName)",
                        error,
                    )
                }
            }
        } catch (error: Exception) {
            registrations.forEach { runCatching { it.close() } }
            throw error
        }
        return registrations
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginSpringBridge::class.java)
    }
}
