package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.DetachReason
import io.github.motomeri.yuukabot.api.adapter.PlatformAdapter
import io.github.motomeri.yuukabot.api.adapter.PlatformAdapterProvider
import io.github.motomeri.yuukabot.core.ingress.ManagedIngressService
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 长期平台桥的宿主监督者.
 *
 * 插件生命周期启动/停止/重启桥; start/close 在有界虚拟线程中执行, 超时进入隔离监督并在
 * 迟到线程退出后补做宿主侧回收. 桥关闭时先围栏全部 Bot 动作, 再关闭监听和适配器.
 */
internal class AdapterSupervisor(
    private val botSystem: BotSystem,
    private val ingress: ManagedIngressService,
    private val startTimeout: Duration = Duration.ofSeconds(30),
    private val closeTimeout: Duration = Duration.ofSeconds(5),
    private val startCancellationGrace: Duration = Duration.ofSeconds(1),
) : AutoCloseable {
    init {
        require(!startTimeout.isNegative && !startTimeout.isZero) { "startTimeout must be positive" }
        require(!closeTimeout.isNegative && !closeTimeout.isZero) { "closeTimeout must be positive" }
        require(!startCancellationGrace.isNegative) { "startCancellationGrace must not be negative" }
    }

    private data class ActiveAdapter(
        val pluginId: String,
        val beanName: String,
        val adapter: PlatformAdapter,
        val platform: String,
        val generation: Long,
    )

    private data class CloseAttempt(
        val done: CountDownLatch = CountDownLatch(1),
        val failure: AtomicReference<Throwable?> = AtomicReference(null),
        var thread: Thread? = null,
    )

    private val lock = Any()
    private val activeByPlugin = LinkedHashMap<String, ActiveAdapter>()
    private val providersByPlugin = LinkedHashMap<String, Pair<String, PlatformAdapterProvider>>()
    private val generations = LinkedHashMap<String, Long>()
    private var nextGeneration = 0L
    private val monitor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread.ofPlatform().daemon(true).name("yuuka-adapter-health").unstarted(runnable)
    }
    private val quarantinedStarts = AtomicInteger(0)
    private val quarantinedCloses = AtomicInteger(0)
    private val adapterClosures = IdentityHashMap<PlatformAdapter, CloseAttempt>()
    private val lifecycleLock = ReentrantLock()

    init {
        monitor.scheduleWithFixedDelay(::monitorHealth, 1, 1, TimeUnit.SECONDS)
    }

    /** 创建并启动一个插件的平台桥. 失败时回收其监听、挂接与适配器并原样抛出. */
    fun start(pluginId: String, providers: Map<String, PlatformAdapterProvider>) =
        lifecycleLock.withLock { startInternal(pluginId, providers) }

    private fun startInternal(pluginId: String, providers: Map<String, PlatformAdapterProvider>) {
        if (providers.isEmpty()) return
        if (providers.size != 1) {
            throw IllegalStateException("A platform adapter plugin must expose exactly one PlatformAdapterProvider: $pluginId")
        }
        val (beanName, provider) = providers.entries.single()
        var adapter: PlatformAdapter? = null
        var generation = 0L
        try {
            val created = provider.create()
            adapter = created
            val platform = created.platform
            require(platform.matches(Regex("^[a-z][a-z0-9._-]{0,63}$"))) { "Invalid adapter platform: $platform" }
            synchronized(lock) {
                if (activeByPlugin.containsKey(pluginId)) error("Platform adapter already active: $pluginId")
                generation = ++nextGeneration
                generations[pluginId] = generation
                providersByPlugin[pluginId] = beanName to provider
            }
            botSystem.registerPlugin(pluginId, platform)
            val runtime = botSystem.adapterRuntime(pluginId, ingress.ingressFor(pluginId))
            awaitAdapterStart(pluginId, beanName, created, runtime, generation, releaseOwnershipOnFailure = true)
            synchronized(lock) { activeByPlugin[pluginId] = ActiveAdapter(pluginId, beanName, created, platform, generation) }
        } catch (error: Throwable) {
            cleanupAfterFailure(pluginId, beanName, adapter, generation, releaseOwnership = true)
            throw error
        }
    }

    /** 停止并释放插件: 围栏并丢弃视图、关闭监听与适配器. */
    fun stop(pluginId: String) = lifecycleLock.withLock { stopInternal(pluginId) }

    private fun stopInternal(pluginId: String) {
        val active = synchronized(lock) {
            generations.remove(pluginId)
            providersByPlugin.remove(pluginId)
            activeByPlugin.remove(pluginId)
        }
        if (active == null) {
            botSystem.releasePlugin(pluginId)
            ingress.releasePlugin(pluginId)
            return
        }
        try {
            closeAdapterAndResources(active, releaseViews = true)
        } finally {
            botSystem.releasePlugin(pluginId)
            ingress.releasePlugin(pluginId)
        }
    }

    /**
     * 重建长期桥但保留宿主读模型/水位. 新适配器用同一 pluginId/platform 重新注册监听与挂接.
     * 成功返回 true; 任一阶段失败返回 false 并保留被围栏读模型供后续再次重建.
     */
    fun restart(pluginId: String): Boolean = lifecycleLock.withLock { restartInternal(pluginId) }

    private fun restartInternal(pluginId: String): Boolean {
        val old: ActiveAdapter?
        val provider: Pair<String, PlatformAdapterProvider>
        val generation: Long
        synchronized(lock) {
            provider = providersByPlugin[pluginId] ?: return false
            old = activeByPlugin.remove(pluginId)
            generation = ++nextGeneration
            generations[pluginId] = generation
        }
        try {
            if (old != null) {
                closeAdapterAndResources(old, releaseViews = false)
            } else {
                botSystem.fencePlugin(pluginId, DetachReason.BRIDGE_CLOSED, clearViews = false)
                ingress.releasePlugin(pluginId)
            }
            var created: PlatformAdapter? = null
            try {
                created = provider.second.create()
                awaitAdapterStart(
                    pluginId, provider.first, created,
                    botSystem.adapterRuntime(pluginId, ingress.ingressFor(pluginId)), generation,
                    releaseOwnershipOnFailure = false,
                )
                synchronized(lock) {
                    activeByPlugin[pluginId] = ActiveAdapter(pluginId, provider.first, created, created.platform, generation)
                }
                return true
            } catch (error: Throwable) {
                logger.error("Platform adapter restart failed: pluginId={}", pluginId, error)
                if (created != null) closeAdapterBounded(pluginId, provider.first, created)
                botSystem.fencePlugin(pluginId, DetachReason.BRIDGE_CLOSED, clearViews = false)
                ingress.releasePlugin(pluginId)
                return false
            }
        } catch (error: Throwable) {
            logger.error("Platform adapter restart failed before start: pluginId={}", pluginId, error)
            return false
        }
    }

    fun activeCount(pluginId: String): Int = synchronized(lock) { if (activeByPlugin.containsKey(pluginId)) 1 else 0 }
    fun quarantinedStartCount(): Int = quarantinedStarts.get()
    fun quarantinedCloseCount(): Int = quarantinedCloses.get()

    /** 生命周期事件由 BotSystem 同步发布, 不存在旧模型的后台 Bot 事件队列. */
    fun awaitEventDelivery(timeout: Duration): Boolean = true

    private fun cleanupAfterFailure(
        pluginId: String,
        beanName: String,
        adapter: PlatformAdapter?,
        generation: Long,
        releaseOwnership: Boolean,
    ) {
        if (adapter != null) closeAdapterBounded(pluginId, beanName, adapter)
        val currentGeneration = synchronized(lock) { generations[pluginId] == generation }
        if (!currentGeneration) return
        if (releaseOwnership) {
            val owner = synchronized(lock) {
                if (generations[pluginId] == generation) {
                    generations.remove(pluginId)
                    providersByPlugin.remove(pluginId)
                    true
                } else false
            }
            if (owner) {
                ingress.releasePlugin(pluginId)
                botSystem.releasePlugin(pluginId)
            }
        } else {
            // 仅重同步失败的桥清理监听/适配器资源; 保留宿主读模型、平台注册与 provider, 允许后续再次 restart.
            ingress.releasePlugin(pluginId)
        }
    }

    private fun closeAdapterAndResources(active: ActiveAdapter, releaseViews: Boolean) {
        // 先围栏全部动作/入站, 再关闭适配器和监听.
        botSystem.fencePlugin(active.pluginId, DetachReason.BRIDGE_CLOSED, clearViews = releaseViews)
        try {
            closeAdapterBounded(active.pluginId, active.beanName, active.adapter)
        } finally {
            ingress.releasePlugin(active.pluginId)
            if (releaseViews) botSystem.releasePlugin(active.pluginId)
        }
    }

    private fun awaitAdapterStart(
        pluginId: String,
        beanName: String,
        adapter: PlatformAdapter,
        runtime: io.github.motomeri.yuukabot.api.adapter.AdapterRuntime,
        generation: Long,
        releaseOwnershipOnFailure: Boolean,
    ) {
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val thread = Thread.ofVirtual().name("adapter-start-$pluginId-$beanName").start {
            try {
                adapter.start(runtime)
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
        if (completed.count != 0L) {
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
                logger.warn(
                    "Adapter start still running after timeout and interrupt, quarantined: pluginId={}, bean={}",
                    pluginId, beanName,
                )
                Thread.ofVirtual().name("adapter-start-reaper-$pluginId-$beanName").start {
                    try {
                        while (thread.isAlive) {
                            try { thread.join() } catch (_: InterruptedException) { }
                        }
                        cleanupAfterFailure(pluginId, beanName, adapter, generation, releaseOwnershipOnFailure)
                    } finally {
                        quarantinedStarts.decrementAndGet()
                    }
                }
            }
            if (interrupted != null) {
                Thread.currentThread().interrupt()
                throw interrupted
            }
            throw IllegalStateException(
                "Adapter start timed out after ${startTimeout.toMillis()} ms (${if (exitedGracefully) "cancelled" else "quarantined"}): pluginId=$pluginId",
            )
        }
        if (interrupted != null) Thread.currentThread().interrupt()
        failure.get()?.let { throw it }
    }

    private fun closeAdapterBounded(pluginId: String, beanName: String, adapter: PlatformAdapter) {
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
            quarantinedCloses.incrementAndGet()
            logger.warn("Adapter close still running after {} ms (single-flight quarantined): pluginId={}, bean={}", closeTimeout.toMillis(), pluginId, beanName)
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
        } else {
            synchronized(adapterClosures) {
                if (adapterClosures[adapter] === attempt) adapterClosures.remove(adapter)
            }
            attempt.failure.get()?.let { error ->
                logger.warn("Adapter close failed, pluginId={}, bean={}, reason={}", pluginId, beanName, error.message ?: error.javaClass.simpleName, error)
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** 运行期发现受管监听进入 FAILED 时, 围栏这一代桥并保留视图片供重建/续传. */
    private fun monitorHealth() {
        if (!lifecycleLock.tryLock()) return
        try {
            val unhealthy = synchronized(lock) {
                activeByPlugin.values.filter { ingress.hasUnhealthy(it.pluginId) }
            }
            unhealthy.forEach { active ->
                val removed = synchronized(lock) {
                    if (activeByPlugin[active.pluginId] === active) {
                        activeByPlugin.remove(active.pluginId)
                        true
                    } else false
                }
                if (removed) {
                    logger.warn("Platform adapter ingress became unhealthy, fencing connection generation: pluginId={}, generation={}", active.pluginId, active.generation)
                    runCatching { closeAdapterAndResources(active, releaseViews = false) }
                        .onFailure { logger.warn("Failed to clean up unhealthy adapter: pluginId={}", active.pluginId, it) }
                }
            }
        } finally {
            lifecycleLock.unlock()
        }
    }

    override fun close() {
        monitor.shutdownNow()
        val ids = synchronized(lock) { activeByPlugin.keys.toList() }
        ids.forEach { runCatching { stop(it) } }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(AdapterSupervisor::class.java)
    }
}
