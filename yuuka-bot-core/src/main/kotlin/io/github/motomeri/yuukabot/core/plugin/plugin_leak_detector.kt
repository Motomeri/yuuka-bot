package io.github.motomeri.yuukabot.core.plugin

import org.slf4j.LoggerFactory
import java.lang.ref.WeakReference
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 卸载后的类加载器、线程与调度器残留检测器.
 *
 * 检测只在日志与插件视图中发出告警, 不阻止卸载也不强行终止线程. 弱引用本身不持有插件
 * 对象; 真正的强引用来自外部线程、未终止的执行器或其它 JVM 全局缓存.
 *
 * @param clock 用于告警时间戳的时钟.
 * @param checkDelays 卸载后各次检查延迟, 默认 +5s 与 +30s.
 * @param grepHint 每次检查前是否调用提示性 `System.gc()`.
 * @param onWarning 发现残留时的异步回调.
 */
internal class PluginLeakDetector(
    private val clock: Clock = Clock.systemUTC(),
    checkDelays: List<Duration> = listOf(Duration.ofSeconds(5), Duration.ofSeconds(30)),
    private val grepHint: Boolean = true,
    private val onWarning: (String, String) -> Unit,
) : AutoCloseable {

    private val delays = checkDelays.toList()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread.ofPlatform().daemon(true).name("yuuka-leak-detector").unstarted(runnable)
    }
    private val closed = AtomicBoolean(false)

    init {
        require(delays.isNotEmpty()) { "at least one leak check delay is required" }
        require(delays.all { !it.isNegative && !it.isZero }) { "leak check delays must be positive" }
    }

    /**
     * 安排对一个已卸载插件资源的延迟检查.
     *
     * @param pluginId 已卸载插件 ID.
     * @param classLoader 被卸载的插件类加载器.
     * @param scheduler 被关闭的插件调度器.
     */
    fun watch(
        pluginId: String,
        classLoader: ClassLoader,
        scheduler: PluginSchedulerImpl,
    ) {
        if (closed.get()) return
        val loaderRef = WeakReference(classLoader)
        val schedulerRef = WeakReference(scheduler)
        val baseDelay = delays.last()
        for ((index, delay) in delays.withIndex()) {
            val finalCheck = index == delays.lastIndex
            try {
                this.scheduler.schedule(
                    { inspect(pluginId, loaderRef, schedulerRef, delay, finalCheck) },
                    delay.toMillis(),
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                return
            }
        }
    }

    private fun inspect(
        pluginId: String,
        loaderRef: WeakReference<ClassLoader>,
        schedulerRef: WeakReference<PluginSchedulerImpl>,
        delay: Duration,
        finalCheck: Boolean,
    ) {
        if (closed.get()) return
        if (grepHint) {
            System.gc()
        }
        val warnings = mutableListOf<String>()
        val loader = loaderRef.get()
        if (loader == null) {
            return
        }

        val scheduler = schedulerRef.get()
        if (scheduler != null && !scheduler.isTerminated()) {
            warnings += "plugin scheduler executor has not terminated"
        }

        // 平台线程可枚举; 虚拟线程不可靠枚举, 其残留主要由调度器状态发现.
        val leakedThreads = Thread.getAllStackTraces().keys.filter { thread ->
            thread.isAlive && thread !== Thread.currentThread() && thread.contextClassLoader === loader
        }
        for (thread in leakedThreads) {
            val top = thread.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}" }
                ?: "unknown"
            warnings += "platform thread still references plugin class loader: " +
                "name=${thread.name}, state=${thread.state}, top=$top"
        }
        if (warnings.isEmpty()) return

        // 仅有弱引用暂未清除时不告警: Spring/Jackson/JVM 的全局缓存可能在单次重载后短暂
        // 持有插件类. 只有发现可归因的强引用 (存活线程或未终止执行器) 才说明类加载器
        // 确实未被回收, 这与最终检查点无关.
        val message = "PLUGIN LEAK WARNING pluginId=$pluginId elapsed=${delay.toSeconds()}s: " +
            "plugin class loader was not reclaimed: " +
            warnings.joinToString("; ")
        logger.warn(message)
        try {
            onWarning(
                pluginId,
                "[+${delay.toSeconds()}s] plugin class loader was not reclaimed: " +
                    warnings.joinToString("; "),
            )
        } catch (error: Exception) {
            logger.warn("Failed to publish plugin leak warning, pluginId={}", pluginId, error)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scheduler.shutdownNow()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginLeakDetector::class.java)
    }
}
