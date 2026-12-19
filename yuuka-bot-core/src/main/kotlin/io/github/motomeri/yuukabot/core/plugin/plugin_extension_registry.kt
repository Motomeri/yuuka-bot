package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.Subscription
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.sdk.web.PluginWebRoutes
import org.slf4j.MDC
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * 一个插件从加载到卸载期间的全部宿主作用域服务.
 *
 * 事件订阅、Web 路由、调度任务都由本对象唯一持有, 清理时集中撤销, 防止半初始化残留.
 *
 * @property pluginId 所属插件.
 * @property eventBus 插件作用域事件总线.
 * @property scheduler 插件专属调度器.
 * @property web 插件 Web 路由注册入口.
 */
internal class PluginScope(
    val pluginId: String,
    globalBus: EventBus,
    private val webRegistry: PluginWebRegistry,
    private val closeGrace: Duration = Duration.ofSeconds(5),
) : AutoCloseable {
    private val localBus = EventBusImpl()
    private val stateLock = Any()
    private var closed = false
    private val subscriptions = LinkedHashSet<Subscription>()

    val eventBus = ScopedEventBus(globalBus, localBus, ::track)
    val scheduler = PluginSchedulerImpl(pluginId)
    val web: PluginWebRoutes = webRegistry.routesFor(pluginId)

    /**
     * 原子登记一个随本作用域关闭的订阅句柄.
     *
     * 与 [close] 在同一锁下互斥: 已关闭时立即关闭新句柄, 不会留下卸载后的监听器.
     *
     * @param subscription 要登记的句柄.
     * @return 原句柄, 便于调用方继续使用.
     */
    fun track(subscription: Subscription): Subscription {
        val closeImmediately = synchronized(stateLock) {
            if (closed) {
                true
            } else {
                subscriptions += subscription
                false
            }
        }
        if (closeImmediately) subscription.close()
        return subscription
    }

    /** 只向本插件同步分发私有事件. */
    fun publishPrivate(event: BotEvent) {
        eventBus.publishPrivate(event)
    }

    /** 停止新调度与路由准入并等待在途任务; 超时计入告警. */
    fun quiesce(timeout: Duration): List<String> {
        val warnings = mutableListOf<String>()
        eventBus.beginQuiesce()
        scheduler.beginQuiesce()
        if (!eventBus.awaitIdle(timeout)) {
            warnings += "plugin $pluginId still has in-flight event listener invocation(s)"
        }
        if (!scheduler.awaitIdle(timeout)) {
            warnings += "plugin $pluginId still has ${scheduler.activeTaskCount} active scheduled task(s)"
        }
        if (!webRegistry.quiesce(pluginId, timeout)) {
            warnings += "plugin $pluginId still has in-flight HTTP request(s)"
        }
        return warnings
    }

    override fun close() {
        val toClose = synchronized(stateLock) {
            if (closed) return
            closed = true
            subscriptions.toList().also { subscriptions.clear() }
        }
        // 即使调用方跳过 quiesce (启动失败回滚/直接 revoke), 关闭自身也先关准入并有界等待.
        eventBus.beginQuiesce()
        scheduler.beginQuiesce()
        if (!eventBus.awaitIdle(closeGrace)) {
            org.slf4j.LoggerFactory.getLogger(PluginScope::class.java).warn(
                "Plugin scope close timed out waiting for event listeners: pluginId={}",
                pluginId,
            )
        }
        if (!scheduler.awaitIdle(closeGrace)) {
            org.slf4j.LoggerFactory.getLogger(PluginScope::class.java).warn(
                "Plugin scope close timed out waiting for scheduled tasks: pluginId={}, active={}",
                pluginId,
                scheduler.activeTaskCount,
            )
        }
        webRegistry.quiesce(pluginId, closeGrace)
        toClose.forEach { runCatching { it.close() } }
        webRegistry.remove(pluginId)
        scheduler.close()
    }
}

/**
 * 按插件 ID 管理作用域服务, 并保证卸载清理幂等.
 *
 * @param globalBus 宿主全局事件总线.
 * @param webRegistry 插件路由注册表.
 */
internal class PluginExtensionRegistry(
    private val globalBus: EventBus,
    val webRegistry: PluginWebRegistry,
    private val closeGrace: Duration = Duration.ofSeconds(5),
) : AutoCloseable {
    private val scopes = ConcurrentHashMap<String, PluginScope>()

    /** 为新加载的插件创建作用域与路由部署. */
    fun open(
        pluginId: String,
        basePath: String,
        publicPaths: List<String>,
        classLoader: ClassLoader,
    ): PluginScope {
        scopes.remove(pluginId)?.close()
        webRegistry.open(pluginId, basePath, publicPaths, classLoader)
        val scope = PluginScope(pluginId, globalBus, webRegistry, closeGrace)
        scopes[pluginId] = scope
        return scope
    }

    /** 返回已打开的作用域; 插件未加载时为 null. */
    fun scope(pluginId: String): PluginScope? = scopes[pluginId]

    /** 停止作用域准入并等待在途工作, 不关闭子容器持有的对象. */
    fun quiesce(pluginId: String, timeout: Duration): List<String> =
        scopes[pluginId]?.quiesce(timeout).orEmpty()

    /** 撤销一个插件的全部宿主贡献并释放作用域. 幂等. */
    fun revoke(pluginId: String) {
        scopes.remove(pluginId)?.close()
    }

    override fun close() {
        scopes.keys.toList().forEach { revoke(it) }
    }
}

/**
 * 在调用插件代码期间设置日志 MDC 的 `pluginId`, 调用结束恢复旧值.
 *
 * @param pluginId 当前调用所属插件.
 * @param block 要执行的插件代码.
 */
internal inline fun <T> withPluginMdc(pluginId: String, block: () -> T): T {
    val previous = MDC.get("pluginId")
    MDC.put("pluginId", pluginId)
    return try {
        block()
    } finally {
        if (previous == null) MDC.remove("pluginId") else MDC.put("pluginId", previous)
    }
}
