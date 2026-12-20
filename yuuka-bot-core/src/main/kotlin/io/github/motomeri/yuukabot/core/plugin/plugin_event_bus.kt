package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.EventDeduplication
import io.github.motomeri.yuukabot.api.event.EventListener
import io.github.motomeri.yuukabot.api.event.Subscription
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.sdk.plugin.PluginScheduler
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

/**
 * 单个插件的同步事件总线作用域.
 *
 * 普通订阅同时挂到宿主全局总线与插件私有总线: 全局事件只经全局路径到达一次, 配置变更等
 * 私有事件只发布到私有总线, 因此不会泄露给其它插件. 订阅句柄由作用域跟踪, 卸载时统一关闭.
 *
 * @param globalBus 宿主全局事件总线.
 * @param localBus 仅本插件可见的私有事件总线.
 */
internal class ScopedEventBus(
    private val globalBus: EventBus,
    private val localBus: EventBusImpl,
    private val register: (Subscription) -> Subscription = { it },
) : EventBus {
    private val stateLock = Any()
    private var accepting = true
    private var inFlight = 0

    override fun <T : BotEvent> subscribe(
        type: Class<T>,
        priority: Int,
        deduplication: EventDeduplication,
        listener: EventListener<T>,
    ): Subscription {
        val gated = EventListener<T> { event ->
            val release = tryEnter() ?: return@EventListener
            try {
                listener.onEvent(event)
            } finally {
                release()
            }
        }
        val local = localBus.subscribe(type, priority, deduplication, gated)
        val global = globalBus.subscribe(type, priority, deduplication, gated)
        val combined = object : Subscription {
            override fun close() {
                local.close()
                global.close()
            }
        }
        return register(combined)
    }

    override fun publish(event: BotEvent) {
        globalBus.publish(event)
    }

    /** 只向本插件监听器同步投递, 供配置重载使用. */
    fun publishPrivate(event: BotEvent) {
        localBus.publish(event)
    }

    /** 停止受理新监听回调; 已开始执行的同步回调由 [awaitIdle] 等待. */
    fun beginQuiesce() {
        synchronized(stateLock) { accepting = false }
    }

    /** 等待已开始的同步监听回调全部返回; 超时返回 false. */
    fun awaitIdle(timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (synchronized(stateLock) { inFlight } > 0) {
            if (System.nanoTime() >= deadline) return false
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
        }
        return true
    }

    private fun tryEnter(): (() -> Unit)? {
        synchronized(stateLock) {
            if (!accepting) return null
            inFlight++
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                synchronized(stateLock) { inFlight-- }
            }
        }
    }
}

/**
 * 某插件的插件级调度器实现.
 *
 * 异步任务运行在命名虚拟线程上, 定时任务运行在单线程守护平台线程上. 所有执行都计入
 * 活跃任务数并受停止准入控制, 供协调器等待在途任务与泄漏检测读取.
 *
 * @param pluginId 所属插件 ID, 用于线程命名与日志归属.
 */
internal class PluginSchedulerImpl(
    val pluginId: String,
    private val executor: java.util.concurrent.ExecutorService = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("$pluginId-vt-", 0).factory(),
    ),
) : PluginScheduler {

    private val stateLock = Any()
    private var accepting = true
    private var closed = false
    private var activeTasks = 0
    private val serialLanes = ConcurrentHashMap<Any, SerialLane>()
    private val timer = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread.ofPlatform().daemon(true).name("$pluginId-timer").unstarted(runnable)
    }

    /** 当前已开始但尚未结束的异步/定时任务数量. */
    val activeTaskCount: Int get() = synchronized(stateLock) { activeTasks }

    /** 执行器是否已完全终止, 泄漏检测的诊断指标. */
    fun isTerminated(): Boolean = executor.isTerminated && timer.isTerminated

    override fun execute(task: () -> Unit) {
        val release = requireTicket()
        try {
            executor.execute {
                runReserved(task, isolate = true, release = release)
            }
        } catch (error: RejectedExecutionException) {
            release()
            throw IllegalStateException("Plugin scheduler is stopped: $pluginId", error)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    override fun <T> submit(task: () -> T): Future<T> {
        val release = requireTicket()
        val future = ScheduledFuture(task, release)
        try {
            executor.execute(future)
            return future
        } catch (error: RejectedExecutionException) {
            release()
            throw IllegalStateException("Plugin scheduler is stopped: $pluginId", error)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    /**
     * 显式 NEW/RUNNING/终态取消状态机: cancel 与 run 只在短锁内转换状态, 不覆盖任务体.
     * 新任务取消成功时立即释放; 已进入任务体只由其 finally 在实际退出后释放.
     */
    private class ScheduledFuture<T>(
        private val task: () -> T,
        private val release: () -> Unit,
    ) : Future<T>, Runnable {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val changed = lock.newCondition()
        private var running = false
        private var terminal = false
        private var cancelled = false
        private var runner: Thread? = null
        private var result: T? = null
        private var failure: Throwable? = null

        override fun run() {
            lock.lock()
            try {
                if (terminal || cancelled) return
                running = true
                runner = Thread.currentThread()
            } finally {
                lock.unlock()
            }
            try {
                result = task()
            } catch (error: Throwable) {
                failure = error
            } finally {
                lock.lock()
                try {
                    if (!terminal) {
                        terminal = true
                        release()
                        changed.signalAll()
                    }
                } finally {
                    lock.unlock()
                }
            }
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            lock.lock()
            try {
                if (terminal) return false
                if (!running) {
                    cancelled = true
                    terminal = true
                    release()
                    changed.signalAll()
                    return true
                }
                if (!mayInterruptIfRunning) return false
                if (cancelled) return false
                cancelled = true
                runner?.interrupt()
                return true
            } finally {
                lock.unlock()
            }
        }

        override fun isCancelled(): Boolean = lock.withLockValue { cancelled }
        override fun isDone(): Boolean = lock.withLockValue { terminal }

        override fun get(): T {
            lock.lock()
            try {
                while (!terminal) changed.await()
                return finish()
            } finally {
                lock.unlock()
            }
        }

        override fun get(timeout: Long, unit: TimeUnit): T {
            lock.lock()
            try {
                var nanos = unit.toNanos(timeout)
                while (!terminal) {
                    if (nanos <= 0) throw java.util.concurrent.TimeoutException()
                    nanos = changed.awaitNanos(nanos)
                }
                return finish()
            } finally {
                lock.unlock()
            }
        }

        private fun finish(): T {
            if (cancelled) throw java.util.concurrent.CancellationException()
            failure?.let { throw java.util.concurrent.ExecutionException(it) }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }

        private inline fun <R> java.util.concurrent.locks.ReentrantLock.withLockValue(block: () -> R): R {
            lock()
            try {
                return block()
            } finally {
                unlock()
            }
        }
    }

    override fun executeSerial(key: Any, task: () -> Unit) {
        val release = requireTicket()
        val item = SerialItem(task, release)
        val toStart = java.util.concurrent.atomic.AtomicReference<SerialLane?>()
        serialLanes.compute(key) { _, existing ->
            val lane = existing ?: SerialLane()
            if (lane.enqueue(item)) toStart.set(lane)
            lane
        }
        val start = toStart.get() ?: return
        try {
            executor.execute { drainSerialLane(key, start) }
        } catch (error: RejectedExecutionException) {
            start.abortQueued()
            throw IllegalStateException("Plugin scheduler is stopped: $pluginId", error)
        } catch (error: Throwable) {
            start.abortQueued()
            throw error
        }
    }

    private fun drainSerialLane(key: Any, lane: SerialLane) {
        var fatal: Throwable? = null
        try {
            while (true) {
                val item = lane.take()
                if (item != null) {
                    if (synchronized(stateLock) { closed }) {
                        item.release()
                        continue
                    }
                    try {
                        runReserved(item.task, isolate = true, release = item.release)
                    } catch (error: Throwable) {
                        if (fatal == null) fatal = error else if (error !== fatal) fatal.addSuppressed(error)
                    }
                    continue
                }
                if (!lane.finishIfEmpty()) continue
                serialLanes.compute(key) { _, existing -> if (existing === lane && lane.isIdle()) null else existing }
                break
            }
        } finally {
            val needsRestart = lane.markIdleForFailure()
            if (needsRestart) {
                var restart = false
                serialLanes.compute(key) { _, existing ->
                    if (existing === lane && lane.resumeIfIdle()) restart = true
                    existing
                }
                if (restart) {
                    try {
                        executor.execute { drainSerialLane(key, lane) }
                    } catch (_: Throwable) {
                        lane.abortQueued()
                    }
                }
            } else {
                serialLanes.compute(key) { _, existing -> if (existing === lane && lane.isIdle()) null else existing }
            }
        }
        fatal?.let { throw it }
    }

    private class SerialItem(val task: () -> Unit, val release: () -> Unit)

    private class SerialLane {
        private val lock = Any()
        private val queue = ArrayDeque<SerialItem>()
        private var scheduled = false

        fun enqueue(item: SerialItem): Boolean = synchronized(lock) {
            queue.addLast(item)
            if (scheduled) false else {
                scheduled = true
                true
            }
        }

        fun take(): SerialItem? = synchronized(lock) { queue.removeFirstOrNull() }

        fun finishIfEmpty(): Boolean = synchronized(lock) {
            if (queue.isEmpty()) {
                scheduled = false
                true
            } else false
        }

        fun markIdleForFailure(): Boolean = synchronized(lock) {
            val hadQueue = queue.isNotEmpty()
            scheduled = false
            hadQueue
        }

        fun resumeIfIdle(): Boolean = synchronized(lock) {
            if (scheduled) false else {
                scheduled = true
                true
            }
        }

        fun isIdle(): Boolean = synchronized(lock) { !scheduled && queue.isEmpty() }

        fun abortQueued() {
            val remaining = synchronized(lock) { queue.toList().also { queue.clear() } }
            remaining.forEach { it.release() }
        }
    }

    override fun scheduleAtFixedRate(
        initialDelay: Duration,
        period: Duration,
        task: () -> Unit,
    ): Subscription {
        require(!period.isNegative && !period.isZero) { "period must be greater than zero" }
        require(!initialDelay.isNegative) { "initialDelay must not be negative" }
        synchronized(stateLock) {
            if (!accepting || closed) {
                throw RejectedExecutionException("Plugin scheduler is stopped: $pluginId")
            }
        }
        val future = try {
            timer.scheduleAtFixedRate(
                {
                    val release = acquireTicket() ?: return@scheduleAtFixedRate
                    runReserved(task, isolate = true, release = release)
                },
                initialDelay.toNanos(),
                period.toNanos(),
                TimeUnit.NANOSECONDS,
            )
        } catch (error: RejectedExecutionException) {
            throw IllegalStateException("Plugin scheduler is stopped: $pluginId", error)
        }
        val cancelled = AtomicBoolean(false)
        return object : Subscription {
            override fun close() {
                if (cancelled.compareAndSet(false, true)) {
                    future.cancel(false)
                }
            }
        }
    }

    /** 停止接收新任务, 但暂不关闭执行器, 以便等待在途任务归零. */
    fun beginQuiesce() {
        synchronized(stateLock) { accepting = false }
    }

    /** 等待活跃任务归零; 超时返回 false, 不强行终止线程. */
    fun awaitIdle(timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (activeTaskCount > 0) {
            if (System.nanoTime() >= deadline) return false
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5))
        }
        return true
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            accepting = false
        }
        serialLanes.values.forEach { it.abortQueued() }
        timer.shutdownNow()
        executor.shutdownNow()
        try {
            executor.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            timer.awaitTermination(SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * 在同一锁内完成"仍开放、准入、占用名额"; 返回幂等的释放回调.
     */
    private fun acquireTicket(): (() -> Unit)? {
        synchronized(stateLock) {
            if (!accepting || closed) return null
            activeTasks++
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                synchronized(stateLock) { activeTasks-- }
            }
        }
    }

    private fun requireTicket(): () -> Unit = acquireTicket()
        ?: throw RejectedExecutionException("Plugin scheduler is stopped: $pluginId")

    private fun runReserved(task: () -> Unit, isolate: Boolean, release: () -> Unit) {
        try {
            task()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.warn("Plugin scheduled task interrupted, pluginId={}", pluginId, error)
        } catch (error: Exception) {
            if (isolate) {
                logger.error("Plugin scheduled task failed, pluginId={}", pluginId, error)
            } else {
                throw error
            }
        } finally {
            release()
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginSchedulerImpl::class.java)
        private val SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}
