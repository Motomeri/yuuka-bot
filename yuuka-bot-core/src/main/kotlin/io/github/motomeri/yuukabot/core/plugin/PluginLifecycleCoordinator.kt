package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.management.PluginOperationReport
import io.github.motomeri.yuukabot.api.management.PluginRescanReport
import io.github.motomeri.yuukabot.api.management.PluginState
import io.github.motomeri.yuukabot.api.management.PluginView
import io.github.motomeri.yuukabot.api.management.ConfigReloadReport
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.bot.AdapterSupervisor
import io.github.motomeri.yuukabot.core.bot.BotSystem
import io.github.motomeri.yuukabot.core.message.MessageSegmentsImpl
import io.github.motomeri.yuukabot.sdk.plugin.AbstractYuukaPlugin
import io.github.motomeri.yuukabot.sdk.plugin.PluginRuntimeContext
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerResponse
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 生命周期相关业务错误, 由 Web 层映射为 RFC 9457 ProblemDetail.
 *
 * @property code 稳定错误码.
 * @property message 面向管理员的说明, 不包含密钥或堆栈.
 * @property pluginId 相关插件 ID.
 * @property errors 逐字段校验错误.
 * @property retryAfter 是否应返回 Retry-After 响应头.
 */
internal class PluginOperationException(
    val code: String,
    override val message: String,
    val pluginId: String? = null,
    val errors: List<ConfigFieldError> = emptyList(),
    val retryAfter: Boolean = false,
) : RuntimeException(message)

/**
 * 协调器启动/停止及资源等待时间参数.
 *
 * @property quiesceTimeout 等待在途任务与 HTTP 请求的上限.
 * @property taskAwaitTimeout 停止插件调度器时等待任务结束的上限.
 * @property leakDelays 卸载后的泄漏检测延迟.
 * @property hintGc 泄漏检测前是否提示性触发 GC.
 */
internal data class PluginLifecycleSettings(
    val quiesceTimeout: Duration = Duration.ofSeconds(5),
    val taskAwaitTimeout: Duration = Duration.ofSeconds(5),
    val leakDelays: List<Duration> = listOf(Duration.ofSeconds(5), Duration.ofSeconds(30)),
    val hintGc: Boolean = true,
)

/**
 * 插件系统的唯一单写者生命周期协调器.
 *
 * 全部可变状态, PF4J 生命周期调用, Spring 桥接, 作用域贡献与配置重载都在同一把不可重入锁内
 * 串行执行. 网络查询读取 volatile 快照, 不接触可变记录. 每个公共写操作使用 `tryLock`,
 * 忙时立即返回 PLUGIN_BUSY 而不排队.
 *
 * @param pluginsDirectory 运行目录的插件 JAR 目录.
 * @param hostHome 运行目录 YUUKA_HOME.
 * @param hostContext 宿主根 Spring 上下文.
 * @param botSystem 宿主 Bot v2 运行时.
 * @param messageSegments 宿主消息段服务.
 * @param globalEventBus 宿主全局事件总线.
 * @param configManager 插件配置管理器.
 * @param clock 状态时间时钟.
 * @param settings 超时与泄漏检测参数.
 */
internal class PluginLifecycleCoordinator(
    private val pluginsDirectory: Path,
    private val hostHome: Path,
    hostContext: ApplicationContext,
    private val botSystem: BotSystem,
    messageSegments: MessageSegmentsImpl,
    globalEventBus: EventBusImpl,
    private val configManager: PluginConfigManager,
    private val adapterSupervisor: AdapterSupervisor,
    private val clock: Clock = Clock.systemUTC(),
    private val settings: PluginLifecycleSettings = PluginLifecycleSettings(),
) : SmartLifecycle, AutoCloseable {

    private val lock = ReentrantLock()
    private val draining = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val catalog = PluginCatalog(pluginsDirectory, clock)
    private val webRegistry = PluginWebRegistry()
    private val extensions = PluginExtensionRegistry(globalEventBus, webRegistry)
    private val manager = YuukaPluginManager(pluginsDirectory)
    private val bridge = PluginSpringBridge(
        hostContext,
        botSystem,
        messageSegments,
        extensions,
        adapterSupervisor,
    )
    private val leakDetector = PluginLeakDetector(
        clock = clock,
        checkDelays = settings.leakDelays,
        grepHint = settings.hintGc,
        onWarning = ::recordLeakWarning,
    )

    @Volatile
    private var publishedViews: List<PluginView> = emptyList()

    init {
        configManager.installScopeResolver { extensions.scope(it) }
    }

    /** 供 HTTP 查询的只读插件视图快照. */
    fun views(): List<PluginView> = publishedViews

    /** 查询单个插件视图快照. */
    fun view(id: String): PluginView? = publishedViews.firstOrNull { it.id == id }

    /** 宿主唯一的稳定插件路由函数, 动态委托给路由注册表. */
    fun compositeRouter(): RouterFunction<ServerResponse> = webRegistry.compositeRouter()

    /** 判断路径是否在指定插件的匿名 Web 白名单内. */
    fun isPublicPluginPath(pluginId: String, requestPath: String): Boolean =
        webRegistry.isPublic(pluginId, requestPath)

    /** 调度器当前是否处于关闭受理的 draining 状态. */
    fun isDraining(): Boolean = draining.get()

    /** 供只读诊断使用的提交记录快照, 不暴露可变内部对象. */
    fun rescanReportSnapshot(): PluginRescanReport = PluginRescanReport(
        discovered = emptyList(),
        revalidated = emptyList(),
        removed = emptyList(),
        pendingReload = emptyList(),
        errors = catalog.rejectedJars,
    )

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        lock.withLock {
            try {
                initialLoad()
            } catch (error: Exception) {
                logger.error("Plugin system initial load failed unexpectedly", error)
                publishViews()
            }
        }
    }

    override fun stop() {
        shutdownAll()
    }

    override fun isRunning(): Boolean = running.get()

    override fun isAutoStartup(): Boolean = true

    /** 比 BotRuntime 更早启动、更晚停止, 使插件在就绪事件前可用且先于核心服务拆除. */
    override fun getPhase(): Int = 0

    override fun close() {
        shutdownAll()
    }

    /** 重新扫描目录并更新快照; 不自动加载新插件. */
    fun rescan(): PluginRescanReport = withOperation("rescan") {
        val report = rescanCatalog()
        publishViews()
        report
    }

    /**
     * 加载并启动指定插件及其必需依赖闭包.
     *
     * @param id 目标插件 ID.
     * @return 操作报告.
     */
    fun load(id: String): PluginOperationReport = withOperation("load", id) {
        rescanCatalog(includeLoadedChanges = false)
        requireRecord(id)
        val started = linkedSetOf<String>()
        val report = ReportBuilder("load", listOf(id))
        val record = requireRecord(id)
        if (record.state == PluginState.STARTED) {
            report.skipped[id] = "already started"
        } else {
            val loaded = loadRecursive(id, started, report)
            report.succeeded += started
            if (!loaded) {
                report.failed[id] = record.failureReason ?: "plugin failed to start"
            }
        }
        publishViews()
        report.build()
    }

    /**
     * 卸载指定插件及其已加载的必需/可选依赖方子树.
     *
     * @param id 目标插件 ID.
     * @return 操作报告.
     */
    fun unload(id: String): PluginOperationReport = withOperation("unload", id) {
        val report = ReportBuilder("unload", listOf(id))
        unloadSubtree(id, report)
        publishViews()
        report.build()
    }

    /**
     * 热重载指定插件子树: 逆拓扑卸载, 重读磁盘元数据, 再按拓扑重新启动.
     *
     * @param id 目标插件 ID.
     * @return 操作报告.
     */
    fun reload(id: String): PluginOperationReport = withOperation("reload", id) {
        val report = ReportBuilder("reload", listOf(id))
        reloadSubtree(id, report)
        publishViews()
        report.build()
    }

    /** 卸载全部可卸载且已加载的插件; 受不可卸载依赖方阻塞的条目跳过并说明原因. */
    fun unloadAll(): PluginOperationReport = withOperation("unloadAll") {
        val report = ReportBuilder("unloadAll", catalog.records.keys.toList())
        val candidates = catalog.order.reversed().mapNotNull { catalog.record(it) }
            .filter { it.runtimeLoaded }
        for (record in candidates) {
            val id = record.metadata.id
            if (!record.metadata.unloadable) {
                report.skipped[id] = "plugin is not unloadable"
                continue
            }
            val blockers = catalog.loadedSubtree(id).mapNotNull { catalog.record(it) }
                .filter { !it.metadata.unloadable }.map { it.metadata.id }
            if (blockers.isNotEmpty()) {
                report.skipped[id] = "blocked by non-unloadable dependent: ${blockers.joinToString()}"
                continue
            }
            stopAndUnload(record, report, scheduleLeakCheck = true)
        }
        publishViews()
        report.build()
    }

    /** 卸载并重新启动全部可卸载且已加载的插件, 单个失败不阻断其它插件. */
    fun reloadAll(): PluginOperationReport = withOperation("reloadAll") {
        val report = ReportBuilder("reloadAll", catalog.records.keys.toList())
        val loadedCandidates = catalog.order.reversed().mapNotNull { catalog.record(it) }
            .filter { it.runtimeLoaded }
        val toRestart = linkedSetOf<String>()
        for (record in loadedCandidates) {
            val id = record.metadata.id
            if (!record.metadata.unloadable) {
                report.skipped[id] = "plugin is not unloadable"
                continue
            }
            val blockers = catalog.loadedSubtree(id).mapNotNull { catalog.record(it) }
                .filter { !it.metadata.unloadable }.map { it.metadata.id }
            if (blockers.isNotEmpty()) {
                report.skipped[id] = "blocked by non-unloadable dependent: ${blockers.joinToString()}"
                continue
            }
            toRestart += id
            stopAndUnload(record, report, scheduleLeakCheck = true)
        }
        rescanCatalog(includeLoadedChanges = false)
        for (id in catalog.inStartupOrder(toRestart)) {
            val record = catalog.record(id) ?: continue
            if (record.state == PluginState.REJECTED) {
                report.failed[id] = record.failureReason ?: "invalid after reload"
                continue
            }
            val started = linkedSetOf<String>()
            try {
                if (loadRecursive(id, started, report)) {
                    report.succeeded += started
                    report.reloaded += started
                } else {
                    report.failed[id] = record.failureReason ?: "plugin failed to start"
                }
            } catch (error: PluginOperationException) {
                report.failed[id] = error.message
            }
        }
        publishViews()
        report.build()
    }

    /**
     * 全量重载所有活动插件配置; 绑定失败时不替换任何快照.
     *
     * @return 成功报告.
     */
    fun reloadConfigs(): ConfigReloadReport = withOperation("configReload") {
        val report = try {
            configManager.reloadAll()
        } catch (error: ConfigReloadException) {
            throw PluginOperationException(
                code = error.code,
                message = error.message ?: "configuration reload failed",
                errors = error.errors.map { (id, reason) -> ConfigFieldError(id, reason) },
            )
        }
        for (record in catalog.records.values) {
            if (record.runtimeLoaded) {
                record.configState = when {
                    record.metadata.configClass != null -> "BOUND"
                    record.configState == "RAW" -> "RAW"
                    else -> record.configState
                }
            }
        }
        publishViews()
        report
    }

    /**
     * 校验并原子写入单个插件配置, 不替换活动快照.
     *
     * @param id 插件 ID.
     * @param text 原始 JSON 文本.
     */
    fun writeConfig(id: String, text: String): ObjectNode = withOperation("writeConfig", id) {
        val record = requireRecord(id)
        val root = try {
            configManager.parseConfigText(text)
        } catch (error: ConfigWriteValidationException) {
            throw PluginOperationException(
                code = "CONFIG_INVALID",
                message = "Invalid configuration for plugin $id",
                pluginId = id,
                errors = error.errors,
            )
        }
        val classLoader = if (record.runtimeLoaded) manager.getPluginClassLoader(id) else null
        try {
            configManager.writeValidated(record.metadata, record.path, classLoader, root)
        } catch (error: ConfigBindingException) {
            throw PluginOperationException(
                code = "CONFIG_INVALID",
                message = "Invalid configuration for plugin $id",
                pluginId = id,
                errors = error.errors,
            )
        } catch (error: Exception) {
            throw PluginOperationException(
                code = "CONFIG_RELOAD_FAILED",
                message = "Cannot write configuration for plugin $id: ${error.message}",
                pluginId = id,
            )
        }
        root
    }

    /**
     * 进入 draining 并拒绝后续生命周期/配置操作; 返回时调用方负责异步关闭 Spring.
     *
     * @return true 表示成功进入 draining; false 表示当前有操作进行中.
     */
    fun beginShutdown(): Boolean {
        if (!lock.tryLock()) return false
        try {
            draining.set(true)
            return true
        } finally {
            lock.unlock()
        }
    }

    private fun initialLoad() {
        val scan = catalog.scan()
        manager.accept(catalog.acceptedPaths())
        logger.info(
            "Plugin scan complete: directory={}, accepted={}, discovered={}, rejected={}",
            pluginsDirectory,
            catalog.acceptedPaths().size,
            catalog.records.values.count { it.state != PluginState.REJECTED },
            catalog.records.values.count { it.state == PluginState.REJECTED } + scan.errors.size,
        )
        for (record in catalog.records.values) {
            if (record.state == PluginState.REJECTED) {
                logger.warn(
                    "Plugin rejected: id={}, stage={}, reason={}",
                    record.metadata.id,
                    record.failureStage,
                    record.failureReason,
                )
            } else {
                logger.info(
                    "Plugin discovered: id={}, version={}, unloadable={}, dependencies={}",
                    record.metadata.id,
                    record.metadata.version,
                    record.metadata.unloadable,
                    record.metadata.dependencies.joinToString { it.id },
                )
            }
        }
        publishViews()
        for (id in catalog.order) {
            val record = catalog.record(id) ?: continue
            if (record.state == PluginState.REJECTED || record.state == PluginState.STARTED) continue
            val report = ReportBuilder("startup", listOf(id))
            try {
                loadRecursive(id, linkedSetOf(), report)
            } catch (error: Exception) {
                logger.error(
                    "Plugin startup failed: id={}, reason={}",
                    id,
                    error.message ?: error.javaClass.simpleName,
                )
            }
            publishViews()
        }
        logger.info(
            "Plugin system started: started={}, failed={}, discoveredNotStarted={}",
            catalog.records.values.count { it.state == PluginState.STARTED },
            catalog.records.values.count { it.state == PluginState.FAILED },
            catalog.records.values.count { it.state == PluginState.DISCOVERED },
        )
    }

    private fun rescanCatalog(includeLoadedChanges: Boolean = true): PluginRescanReport {
        val report = catalog.scan()
        manager.accept(catalog.acceptedPaths())
        if (includeLoadedChanges) {
            logger.info(
                "Plugin rescan complete: discovered={}, revalidated={}, removed={}, pendingReload={}, errors={}",
                report.discovered,
                report.revalidated,
                report.removed,
                report.pendingReload,
                report.errors.keys,
            )
        }
        return report
    }

    private fun loadRecursive(
        id: String,
        newlyStarted: MutableSet<String>,
        report: ReportBuilder,
    ): Boolean {
        val record = catalog.record(id) ?: throw PluginOperationException(
            "PLUGIN_NOT_FOUND",
            "Plugin '$id' is not known to the host",
            pluginId = id,
        )
        if (record.state == PluginState.STARTED) return true
        if (record.state == PluginState.REJECTED) {
            throw PluginOperationException(
                "PLUGIN_NOT_LOADABLE",
                "Plugin '$id' was rejected during validation; run rescan after fixing it: " +
                    "${record.failureReason}",
                pluginId = id,
            )
        }
        for (dependency in catalog.requiredDependencies(id)) {
            val depRecord = catalog.record(dependency) ?: continue
            if (depRecord.state == PluginState.STARTED) continue
            val depStarted = try {
                loadRecursive(dependency, newlyStarted, report)
            } catch (error: PluginOperationException) {
                markDependencyFailure(record, dependency, error.message)
                report.failed[dependency] = error.message
                throw PluginOperationException(
                    "PLUGIN_DEPENDENCY_NOT_READY",
                    "Required dependency '$dependency' of plugin '$id' is not ready: ${error.message}",
                    pluginId = id,
                )
            }
            if (!depStarted) {
                markDependencyFailure(record, dependency, depRecord.failureReason)
                throw PluginOperationException(
                    "PLUGIN_DEPENDENCY_NOT_READY",
                    "Required dependency '$dependency' of plugin '$id' failed to start",
                    pluginId = id,
                )
            }
        }
        val started = startLoadedPlugin(record)
        if (started) {
            newlyStarted += id
        } else {
            report.failed[id] = record.failureReason ?: "plugin failed to start"
        }
        return started
    }

    private fun startLoadedPlugin(record: PluginRecord): Boolean {
        val id = record.metadata.id
        val metadata = record.metadata
        var plugin: AbstractYuukaPlugin? = null
        var classLoader: ClassLoader? = null
        var startAttempted = false
        return withPluginMdc(id) {
            try {
                if (record.runtimeLoaded) {
                    // FAILED 实例没有可复用的已启动容器, 先彻底释放 PF4J 包装再重建.
                    runCatching { manager.unloadPluginOnly(id) }
                    record.runtimeLoaded = false
                }
                logger.info("Loading plugin: id={}, version={}", id, metadata.version)
                manager.loadPlugin(record.path)
                val wrapper = manager.getPlugin(id)
                    ?: error("PF4J did not create a plugin wrapper for $id")
                if (!wrapper.pluginState.isResolved && !wrapper.pluginState.isStarted) {
                    val reason = wrapper.failedException?.message ?: "PF4J state ${wrapper.pluginState}"
                    markFailed(record, "LOAD", reason)
                    runCatching { manager.unloadPluginOnly(id) }
                    return@withPluginMdc false
                }
                record.runtimeLoaded = true
                classLoader = wrapper.pluginClassLoader
                warnAboutBundledHostLibraries(id, record.path) { warning ->
                    logger.warn(warning)
                }
                val created = wrapper.plugin
                plugin = created as? AbstractYuukaPlugin
                if (plugin == null) {
                    markFailed(record, "LOAD", "entrypoint must extend AbstractYuukaPlugin")
                    cleanupFailedLoad(record, classLoader)
                    return@withPluginMdc false
                }
                record.state = PluginState.RESOLVED
                val scope = extensions.open(
                    id,
                    metadata.webBasePath,
                    metadata.publicPaths,
                    classLoader,
                )
                val preparedConfig = configManager.prepare(metadata, classLoader)
                record.configState = when {
                    preparedConfig.typed != null -> "DECLARED"
                    else -> "RAW"
                }
                bridge.registerMetadata(metadata)
                val runtime = PluginRuntimeContext(
                    pluginId = id,
                    pluginVersion = metadata.version,
                    homeDirectory = hostHome,
                    dataDirectory = hostHome.resolve("data").resolve(id),
                    hostInstanceId = botSystem.hostInstanceId,
                    botCatalog = botSystem,
                    botView = botSystem,
                    botOperations = botSystem,
                    botRouting = botSystem,
                    eventBus = scope.eventBus,
                    scheduler = scope.scheduler,
                    web = scope.web,
                    config = preparedConfig.pluginConfig,
                    rawConfig = preparedConfig.rawView,
                )
                bridge.attach(plugin, runtime)
                publishViews()
                startAttempted = true
                val finalState = withPluginTccl(classLoader) {
                    manager.startPlugin(id)
                }
                if (finalState != org.pf4j.PluginState.STARTED) {
                    val wrapped = manager.getPlugin(id)
                    val reason = wrapped?.failedException?.message
                        ?: "PF4J returned state $finalState"
                    cleanupFailedLoad(record, classLoader)
                    markFailed(record, "START", reason)
                    return@withPluginMdc false
                }
                record.state = PluginState.STARTED
                record.startedAt = clock.instant()
                record.failureStage = null
                record.failureReason = null
                record.configState = if (preparedConfig.typed != null) "BOUND" else record.configState
                logger.info(
                    "Plugin loaded and started: id={}, version={}, state={}",
                    id,
                    metadata.version,
                    record.state,
                )
                true
            } catch (error: ConfigBindingException) {
                record.configState = "INVALID"
                cleanupFailedLoad(record, classLoader)
                markFailed(
                    record,
                    "CONFIG",
                    error.errors.joinToString("; ") { "${it.path}: ${it.message}" },
                )
                false
            } catch (error: Throwable) {
                cleanupFailedLoad(record, classLoader)
                val stage = if (startAttempted) "START" else "LOAD"
                val reason = when (error) {
                    is LinkageError -> "linkage error: ${error.message ?: error.javaClass.simpleName}"
                    else -> error.message ?: error.javaClass.simpleName
                }
                markFailed(record, stage, reason)
                error.findVirtualMachineError()?.let { throw it }
                false
            } finally {
                publishViews()
            }
        }
    }

    private fun cleanupFailedLoad(record: PluginRecord, classLoader: ClassLoader?) {
        val id = record.metadata.id
        configManager.deactivate(id)
        extensions.revoke(id)
        bridge.discardByPluginId(id)
        try {
            runCatching { manager.unloadPluginOnly(id) }.onFailure { error ->
                logger.warn(
                    "PF4J cleanup after failed load reported an error: id={}, reason={}",
                    id,
                    error.message ?: error.javaClass.simpleName,
                )
            }
        } finally {
            record.runtimeLoaded = false
        }
    }

    private fun withPluginTccl(loader: ClassLoader, block: () -> org.pf4j.PluginState): org.pf4j.PluginState {
        val previous = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = loader
        return try {
            block()
        } finally {
            Thread.currentThread().contextClassLoader = previous
        }
    }

    private fun unloadSubtree(id: String, report: ReportBuilder) {
        val record = catalog.record(id) ?: throw PluginOperationException(
            "PLUGIN_NOT_FOUND",
            "Plugin '$id' is not known to the host",
            pluginId = id,
        )
        if (!record.runtimeLoaded &&
            record.state in setOf(PluginState.DISCOVERED, PluginState.REJECTED, PluginState.UNLOADED)
        ) {
            report.skipped[id] = "not loaded"
            publishViews()
            return
        }
        if (!record.runtimeLoaded && record.state == PluginState.FAILED) {
            // 失败启动已在回滚中释放 PF4J/容器; 显式卸载把宿主记录推进到 UNLOADED.
            record.state = PluginState.UNLOADED
            record.failureStage = null
            record.failureReason = null
            record.startedAt = null
            report.skipped[id] = "failed instance was already cleaned up; marked unloaded"
            report.unloaded += id
            return
        }
        val subtree = catalog.loadedSubtree(id).filterTo(linkedSetOf()) {
            catalog.record(it)?.runtimeLoaded == true
        }
        ensureUnloadable(id, subtree)
        for (member in catalog.inStartupOrder(subtree).reversed()) {
            val memberRecord = catalog.record(member) ?: continue
            if (memberRecord.runtimeLoaded) {
                stopAndUnload(memberRecord, report, scheduleLeakCheck = true)
            }
        }
    }

    private fun reloadSubtree(id: String, report: ReportBuilder) {
        val record = catalog.record(id) ?: throw PluginOperationException(
            "PLUGIN_NOT_FOUND",
            "Plugin '$id' is not known to the host",
            pluginId = id,
        )
        if (!record.runtimeLoaded) {
            report.skipped[id] = "not loaded"
            publishViews()
            return
        }
        val subtree = catalog.loadedSubtree(id).filterTo(linkedSetOf()) {
            catalog.record(it)?.runtimeLoaded == true
        }
        ensureUnloadable(id, subtree)
        val toRestart = catalog.inStartupOrder(subtree)
        for (member in toRestart.reversed()) {
            val memberRecord = catalog.record(member) ?: continue
            if (memberRecord.runtimeLoaded) {
                stopAndUnload(memberRecord, report, scheduleLeakCheck = true)
            }
        }
        publishViews()
        rescanCatalog(includeLoadedChanges = false)
        for (member in catalog.inStartupOrder(toRestart)) {
            val memberRecord = catalog.record(member) ?: continue
            if (memberRecord.state == PluginState.REJECTED) {
                report.failed[member] = memberRecord.failureReason ?: "invalid after reload"
                continue
            }
            if (memberRecord.state == PluginState.STARTED) continue
            val started = linkedSetOf<String>()
            try {
                if (loadRecursive(member, started, report)) {
                    report.succeeded += started
                    report.reloaded += started
                } else {
                    report.failed[member] = memberRecord.failureReason ?: "plugin failed to start"
                }
            } catch (error: PluginOperationException) {
                report.failed[member] = error.message
            }
        }
    }

    private fun ensureUnloadable(requestedId: String, subtree: Set<String>) {
        val blockers = subtree.mapNotNull { catalog.record(it) }
            .filter { !it.metadata.unloadable }
            .map { it.metadata.id }
        if (blockers.isNotEmpty()) {
            throw PluginOperationException(
                code = "PLUGIN_NOT_UNLOADABLE",
                message = "Plugin $requestedId and its dependents include non-unloadable " +
                    "plugin(s): ${blockers.joinToString()}",
                pluginId = requestedId,
            )
        }
    }

    private fun stopAndUnload(
        record: PluginRecord,
        report: ReportBuilder,
        scheduleLeakCheck: Boolean,
    ) {
        val id = record.metadata.id
        val loader = manager.getPluginClassLoader(id)
        withPluginMdc(id) {
            val warnings = extensions.quiesce(id, settings.quiesceTimeout)
            report.warnings += warnings
            val scope = extensions.scope(id)
            val scheduler = scope?.scheduler
            var fatalError: VirtualMachineError? = null
            try {
                if (loader != null) {
                    val previous = Thread.currentThread().contextClassLoader
                    Thread.currentThread().contextClassLoader = loader
                    try {
                        if (manager.getPlugin(id)?.pluginState?.isStarted == true) {
                            manager.stopPluginOnly(id)
                        }
                    } finally {
                        Thread.currentThread().contextClassLoader = previous
                    }
                }
            } catch (error: Throwable) {
                report.warnings += "Plugin $id stop raised: ${error.message}"
                logger.warn("Plugin stop failed, continuing unload: id={}", id, error)
                fatalError = error.findVirtualMachineError()
            }
            configManager.deactivate(id)
            extensions.revoke(id)
            bridge.discardByPluginId(id)
            try {
                manager.unloadPluginOnly(id)
            } catch (error: Throwable) {
                logger.warn("PF4J unload reported an error: id={}, reason={}", id, error.message)
                error.findVirtualMachineError()?.let { vm ->
                    if (fatalError == null) fatalError = vm
                    else if (fatalError !== vm) fatalError.addSuppressed(vm)
                }
            }
            record.runtimeLoaded = false
            record.state = PluginState.UNLOADED
            record.startedAt = null
            record.failureStage = null
            record.failureReason = null
            record.configState = if (record.metadata.configClass != null) "DECLARED" else "RAW"
            report.unloaded += id
            logger.info("Plugin unloaded: id={}, state={}", id, record.state)
            if (scheduleLeakCheck && loader != null && scheduler != null) {
                leakDetector.watch(id, loader, scheduler)
            }
            fatalError?.let { throw it }
        }
    }

    private fun markDependencyFailure(record: PluginRecord, dependency: String, reason: String?) {
        record.state = PluginState.FAILED
        record.failureStage = "DEPENDENCY"
        record.failureReason = "required dependency '$dependency' is not ready" +
            if (reason.isNullOrBlank()) "" else ": $reason"
        record.startedAt = null
    }

    private fun markFailed(record: PluginRecord, stage: String, reason: String) {
        record.state = PluginState.FAILED
        record.failureStage = stage
        record.failureReason = reason
        record.startedAt = null
        logger.error(
            "Plugin failed: id={}, stage={}, reason={}",
            record.metadata.id,
            stage,
            reason,
        )
    }

    private fun publishViews() {
        publishedViews = catalog.views()
    }

    private fun recordLeakWarning(pluginId: String, warning: String) {
        lock.withLock {
            val record = catalog.record(pluginId) ?: return
            record.leakWarnings = (record.leakWarnings + warning).distinct()
            publishViews()
        }
    }

    private fun requireRecord(id: String): PluginRecord = catalog.record(id)
        ?: throw PluginOperationException(
            "PLUGIN_NOT_FOUND",
            "Plugin '$id' is not known to the host",
            pluginId = id,
        )

    private fun <T> withOperation(action: String, pluginId: String? = null, block: () -> T): T {
        if (!lock.tryLock()) {
            throw PluginOperationException(
                "PLUGIN_BUSY",
                "A plugin or configuration operation is already in progress",
                pluginId = pluginId,
                retryAfter = true,
            )
        }
        try {
            if (draining.get()) {
                throw PluginOperationException(
                    "PLUGIN_BUSY",
                    "Host is shutting down and no longer accepts lifecycle operations",
                    pluginId = pluginId,
                    retryAfter = true,
                )
            }
            return try {
                if (pluginId == null) block() else withPluginMdc(pluginId, block)
            } finally {
                // 所有修改目录/记录的操作在成功或异常退出时都发布一致快照.
                publishViews()
            }
        } finally {
            lock.unlock()
        }
    }

    private fun shutdownAll() {
        if (!closing.compareAndSet(false, true)) return
        running.set(false)
        draining.set(true)
        lock.withLock {
            var fatalError: VirtualMachineError? = null
            try {
                val report = ReportBuilder("shutdown", catalog.records.keys.toList())
                for (id in catalog.order.reversed()) {
                    val record = catalog.record(id) ?: continue
                    if (record.runtimeLoaded) {
                        try {
                            stopAndUnload(record, report, scheduleLeakCheck = false)
                        } catch (error: Throwable) {
                            val fatal = error.findVirtualMachineError()
                            if (fatal != null) {
                                if (fatalError == null) fatalError = fatal else fatalError.addSuppressed(fatal)
                            } else {
                                logger.error("Plugin shutdown failed, continuing other plugins: id={}", id, error)
                            }
                        }
                    }
                }
                publishViews()
                logger.info("Plugin system stopped: unloaded={}", report.unloaded)
            } catch (error: Throwable) {
                logger.error("Plugin system shutdown encountered an error", error)
            } finally {
                publishViews()
                leakDetector.close()
                extensions.close()
            }
            fatalError?.let { throw it }
        }
    }

    private inner class ReportBuilder(
        private val action: String,
        private val requested: List<String>,
    ) {
        val succeeded = linkedSetOf<String>()
        val skipped = linkedMapOf<String, String>()
        val failed = linkedMapOf<String, String>()
        val unloaded = linkedSetOf<String>()
        val reloaded = linkedSetOf<String>()
        val warnings = mutableListOf<String>()

        fun build(): PluginOperationReport = PluginOperationReport(
            action = action,
            requested = requested,
            succeeded = succeeded.toList(),
            skipped = skipped.toMap(),
            failed = failed.toMap(),
            unloaded = unloaded.toList(),
            reloaded = reloaded.toList(),
            warnings = warnings.distinct(),
        )
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginLifecycleCoordinator::class.java)
    }
}
