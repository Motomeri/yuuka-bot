package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterProvider
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 受信适配器插件从提供者到 Bot 连接的宿主侧监督者.
 *
 * 只由插件桥接层在启动/停止阶段调用. 每个提供者创建一个适配器, 经 [BotConnectionFactory]
 * 获得唯一连接句柄后启动; 任一启动失败都会逆序关闭本轮已启动的适配器/连接并释放插件
 * BotId 租约. 停止时先关闭适配器, 再关闭连接并统一回收插件租约, 不向插件暴露内部句柄.
 *
 * @param connectionFactory 宿主受信连接工厂.
 * @param botRegistry 用于最后回收插件租约的内部注册表.
 * @param startTimeout 单个适配器 [BotAdapter.start] 的最长等待时间.
 */
internal class AdapterSupervisor(
    private val connectionFactory: BotConnectionFactory,
    private val botRegistry: BotRegistry,
    private val startTimeout: Duration = Duration.ofSeconds(30),
) {
    private data class ActiveAdapter(
        val pluginId: String,
        val beanName: String,
        val adapter: BotAdapter,
        val connection: BotConnection,
    )

    private val lock = Any()
    private val activeByPlugin = LinkedHashMap<String, MutableList<ActiveAdapter>>()

    /**
     * 创建并启动一个插件的全部适配器提供者.
     *
     * @param pluginId 已通过元数据校验、不可卸载的适配器插件 ID.
     * @param providers Spring Bean 名到提供者的映射, 保持 Bean 顺序.
     * @throws Throwable 任一提供者创建、连接或启动失败时, 清理已启动资源后原样抛出.
     */
    fun start(pluginId: String, providers: Map<String, AdapterProvider>) {
        if (providers.isEmpty()) return
        val owner = AdapterOwner.loadedPlugin(pluginId)
        val started = mutableListOf<ActiveAdapter>()
        try {
            for ((beanName, provider) in providers) {
                var adapter: BotAdapter? = null
                var connection: BotConnection? = null
                try {
                    val created = provider.create()
                    adapter = created
                    val opened = connectionFactory.open(owner, created)
                    connection = opened
                    awaitAdapterStart(pluginId, beanName, created, opened)
                    started += ActiveAdapter(pluginId, beanName, created, opened)
                } catch (error: Throwable) {
                    closeResources(pluginId, beanName, adapter, connection)
                    throw error
                }
            }
            synchronized(lock) { activeByPlugin[pluginId] = started.toMutableList() }
        } catch (error: Throwable) {
            started.asReversed().forEach { active ->
                closeResources(active.pluginId, active.beanName, active.adapter, active.connection)
            }
            botRegistry.releasePlugin(pluginId)
            throw error
        }
    }

    /**
     * 停止一个插件的全部适配器, 关闭连接并释放其 BotId 租约.
     *
     * 关闭失败只记录日志并继续其它资源与租约回收; 重复调用无副作用.
     *
     * @param pluginId 要停止的插件 ID.
     */
    fun stop(pluginId: String) {
        val entries = synchronized(lock) { activeByPlugin.remove(pluginId).orEmpty() }
        if (entries.isEmpty()) return
        try {
            entries.asReversed().forEach { active ->
                closeResources(active.pluginId, active.beanName, active.adapter, active.connection)
            }
        } finally {
            botRegistry.releasePlugin(pluginId)
        }
    }

    /** 当前由监督者持有的某插件活动适配器数量, 供诊断与测试读取. */
    fun activeCount(pluginId: String): Int =
        synchronized(lock) { activeByPlugin[pluginId]?.size ?: 0 }

    /**
     * 在命名虚拟线程中调用适配器启动并施加有界等待, 防止平台连接无限占住生命周期线程.
     */
    private fun awaitAdapterStart(
        pluginId: String,
        beanName: String,
        adapter: BotAdapter,
        connection: BotConnection,
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Thread.ofVirtual().name("adapter-start-$pluginId-$beanName").start {
            try {
                adapter.start(connection)
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }
        if (!completed.await(startTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
            throw IllegalStateException(
                "Adapter start timed out after ${startTimeout.toMillis()} ms: " +
                    "pluginId=$pluginId, bean=$beanName",
            )
        }
        failure.get()?.let { throw it }
    }

    private fun closeResources(
        pluginId: String,
        beanName: String,
        adapter: BotAdapter?,
        connection: BotConnection?,
    ) {
        if (adapter != null) {
            try {
                adapter.close()
            } catch (error: Throwable) {
                logger.warn(
                    "Adapter close failed, pluginId={}, bean={}, reason={}",
                    pluginId,
                    beanName,
                    error.message ?: error.javaClass.simpleName,
                    error,
                )
            }
        }
        if (connection != null) {
            try {
                connection.close()
            } catch (error: Throwable) {
                logger.warn(
                    "Adapter connection close failed, pluginId={}, bean={}, reason={}",
                    pluginId,
                    beanName,
                    error.message ?: error.javaClass.simpleName,
                    error,
                )
            }
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(AdapterSupervisor::class.java)
    }
}
