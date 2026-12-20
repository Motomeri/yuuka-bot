package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterProvider
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 受信适配器插件从提供者到 Bot 连接的宿主侧监督者.
 *
 * 只由插件桥接层在启动/停止阶段调用. `start`、`close` 都在命名虚拟线程执行并有界等待;
 * 无论适配器是否配合返回, 连接关闭与 BotId 租约回收都不依赖插件代码返回. 超时未退出的
 * 启动线程进入隔离监督, 等其真正退出后再次关闭连接与适配器.
 *
 * @param connectionFactory 宿主受信连接工厂.
 * @param botRegistry 用于最后回收插件租约的内部注册表.
 * @param startTimeout 单个适配器 [BotAdapter.start] 的最长等待时间.
 * @param closeTimeout 单个适配器 [BotAdapter.close] 的最长等待时间.
 * @param startCancellationGrace 启动超时中断后等待启动线程退出的宽限时间.
 */
internal class AdapterSupervisor(
    private val connectionFactory: BotConnectionFactory,
    private val botRegistry: BotRegistry,
    private val startTimeout: Duration = Duration.ofSeconds(30),
    private val closeTimeout: Duration = Duration.ofSeconds(5),
    private val startCancellationGrace: Duration = Duration.ofSeconds(1),
) {
    init {
        require(!startTimeout.isNegative && !startTimeout.isZero) { "startTimeout must be positive" }
        require(!closeTimeout.isNegative && !closeTimeout.isZero) { "closeTimeout must be positive" }
        require(!startCancellationGrace.isNegative) { "startCancellationGrace must not be negative" }
    }

    private data class ActiveAdapter(
        val pluginId: String,
        val beanName: String,
        val adapter: BotAdapter,
        val connection: BotConnection,
    )

    private val lock = Any()
    private val activeByPlugin = LinkedHashMap<String, MutableList<ActiveAdapter>>()
    private val quarantinedStarts = AtomicInteger(0)
    private val quarantinedCloses = AtomicInteger(0)
    private data class CloseAttempt(
        val done: CountDownLatch = CountDownLatch(1),
        val failure: AtomicReference<Throwable?> = AtomicReference(null),
        var thread: Thread? = null,
    )
    private val adapterClosures = java.util.IdentityHashMap<BotAdapter, CloseAttempt>()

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
     * 适配器 close 的等待有独立预算; 超时只记录并继续, 连接关闭与租约回收在 finally 中完成.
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

    /** 超时后仍未退出、正处于隔离监督中的适配器启动线程数量. */
    fun quarantinedStartCount(): Int = quarantinedStarts.get()

    /** 超时后仍在后台退出的适配器 close 线程数量. */
    fun quarantinedCloseCount(): Int = quarantinedCloses.get()

    /** 停止/回滚后、关闭插件事件 gate 前等待已入队的 Bot 上下线事件送达(有界). */
    fun awaitEventDelivery(timeout: Duration): Boolean = botRegistry.awaitEventDelivery(timeout)

    /**
     * 在命名虚拟线程中调用适配器启动并施加有界等待; 超时中断并监督迟到退出.
     */
    private fun awaitAdapterStart(
        pluginId: String,
        beanName: String,
        adapter: BotAdapter,
        connection: BotConnection,
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread.ofVirtual().name("adapter-start-$pluginId-$beanName").start {
            try {
                adapter.start(connection)
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                completed.countDown()
            }
        }
        var interrupted: InterruptedException? = null
        try {
            completed.await(startTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            interrupted = error
        }
        val completedAfterWait = try {
            completed.await(0, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            if (interrupted == null) interrupted = error
            completed.count == 0L
        }
        if (!completedAfterWait) {
            thread.interrupt()
            if (startCancellationGrace.toMillis() > 0) {
                try {
                    completed.await(startCancellationGrace.toMillis(), TimeUnit.MILLISECONDS)
                } catch (error: InterruptedException) {
                    if (interrupted == null) interrupted = error
                }
            }
            val exitedGracefully = completed.count == 0L
            if (!exitedGracefully) {
                quarantinedStarts.incrementAndGet()
                val graceMs = startCancellationGrace.toMillis()
                logger.warn(
                    "Adapter start still running after timeout and interrupt, quarantined: " +
                        "pluginId={}, bean={}, startTimeoutMs={}, graceMs={}",
                    pluginId,
                    beanName,
                    startTimeout.toMillis(),
                    graceMs,
                )
                Thread.ofVirtual().name("adapter-start-reaper-$pluginId-$beanName").start {
                    try {
                        while (thread.isAlive) {
                            try {
                                thread.join()
                            } catch (_: InterruptedException) {
                                // 该监督线程没有外部中断者; 保持等待直到旧启动线程真正退出.
                            }
                        }
                        closeResources(pluginId, beanName, adapter, connection)
                        logger.warn(
                            "Quarantined adapter start exited, connection and adapter closed again: " +
                                "pluginId={}, bean={}",
                            pluginId,
                            beanName,
                        )
                    } finally {
                        quarantinedStarts.decrementAndGet()
                    }
                }
            }
            val suffix = if (exitedGracefully) "cancelled" else "quarantined"
            val timeoutError = IllegalStateException(
                "Adapter start timed out after ${startTimeout.toMillis()} ms ($suffix): " +
                    "pluginId=$pluginId, bean=$beanName",
            )
            if (interrupted != null) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
            throw timeoutError
        }
        if (interrupted != null) Thread.currentThread().interrupt()
        failure.get()?.let { throw it }
    }

    /**
     * 隔离执行适配器关闭并有界等待; 无论其成功、抛错、超时, 都在 finally 中关闭连接.
     */
    private fun closeResources(
        pluginId: String,
        beanName: String,
        adapter: BotAdapter?,
        connection: BotConnection?,
    ) {
        try {
            if (adapter != null) closeAdapterBounded(pluginId, beanName, adapter)
        } finally {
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
    }

    private fun closeAdapterBounded(pluginId: String, beanName: String, adapter: BotAdapter) {
        var interrupted = Thread.interrupted()
        val fresh = CloseAttempt()
        val attempt = synchronized(adapterClosures) {
            adapterClosures[adapter] ?: fresh.also { created ->
                adapterClosures[adapter] = created
            val closer = Thread.ofVirtual().name("adapter-close-$pluginId-$beanName").start {
                try {
                    adapter.close()
                } catch (error: Throwable) {
                    created.failure.set(error)
                } finally {
                    created.done.countDown()
                }
            }
            created.thread = closer
                created
            }
        }
        val completed = try {
            attempt.done.await(closeTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            interrupted = true
            false
        }
        if (!completed) {
            attempt.thread?.interrupt()
            if (quarantinedCloses.incrementAndGet() >= 0) {
                logger.warn(
                    "Adapter close still running after {} ms (single-flight quarantined): pluginId={}, bean={}",
                    closeTimeout.toMillis(), pluginId, beanName,
                )
                Thread.ofVirtual().name("adapter-close-reaper-$pluginId-$beanName").start {
                    while (true) {
                        try {
                            attempt.done.await()
                            break
                        } catch (_: InterruptedException) {
                            // 保持监督直到 close 实际退出.
                        }
                    }
                    quarantinedCloses.decrementAndGet()
                    synchronized(adapterClosures) {
                        if (adapterClosures[adapter] === attempt) adapterClosures.remove(adapter)
                    }
                }
            }
        } else {
            synchronized(adapterClosures) {
                if (adapterClosures[adapter] === attempt) adapterClosures.remove(adapter)
            }
            attempt.failure.get()?.let { error ->
                logger.warn(
                    "Adapter close failed, pluginId={}, bean={}, reason={}",
                    pluginId, beanName, error.message ?: error.javaClass.simpleName, error,
                )
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(AdapterSupervisor::class.java)
    }
}
