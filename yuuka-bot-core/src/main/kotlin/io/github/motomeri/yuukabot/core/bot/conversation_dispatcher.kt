package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.message.MessageTarget
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 按会话目标串行执行事件的虚拟线程调度器.
 *
 * 每个活跃会话最多只有一个工作虚拟线程, 按提交顺序取出事件交给 [processor]. 不同会话
 * 使用不同工作线程并行执行. 每会话等待队列有界, 满了以后丢弃最旧等待事件并告警; 正在
 * 处理的事件不受影响. 队列空闲时从索引移除, 长期运行不会因会话数量增长而保留空队列.
 *
 * @param T 队列项类型.
 * @param maxQueueSize 每个会话最多等待的队列项数量, 必须为正.
 * @param targetOf 从队列项提取会话目标.
 * @param describe 生成用于告警的队列项摘要, 不得包含敏感正文.
 * @param processor 单个队列项的顺序处理逻辑; 实现应自行隔离业务异常.
 * @param onOverflowDiscard 因容量溢出丢弃最旧等待项时的同步补偿回调.
 * @throws IllegalArgumentException 队列容量不是正数时抛出.
 */
internal class ConversationDispatcher<T : Any>(
    private val maxQueueSize: Int = 256,
    private val targetOf: (T) -> MessageTarget,
    private val describe: (T) -> String,
    private val processor: (T) -> Unit,
    private val onOverflowDiscard: (T) -> Unit = {},
) : AutoCloseable {

    init {
        require(maxQueueSize > 0) {
            "Conversation queue capacity must be positive"
        }
    }

    private val accepting = AtomicBoolean(true)
    private val admissionLock = ReentrantLock()
    private val queues = ConcurrentHashMap<MessageTarget, ConversationQueue<T>>()
    private val activeWorkers = AtomicInteger()
    private val idleLock = ReentrantLock()
    private val idleCondition = idleLock.newCondition()
    private val nextQueueId = AtomicLong(1)
    private val overflowCounter = AtomicLong()

    /** 因队列溢出被丢弃的最旧等待事件数量. */
    val overflowDropCount: Long get() = overflowCounter.get()

    /**
     * 提交一个队列项到目标的 FIFO 队列.
     *
     * 同一调用线程的提交顺序就是入队顺序. 若调度器已经停止接收则返回 false, 不抛出异常.
     *
     * @param item 已通过入口校验的队列项.
     * @return 已入队时为 true; 正在停止或已停止时为 false.
     */
    fun submit(item: T): Boolean {
        if (!accepting.get()) {
            return false
        }

        val target = targetOf(item)
        var dropped: T? = null
        var startWorker = false
        lateinit var queue: ConversationQueue<T>
        admissionLock.withLock {
            // close 与本临界区互斥, 保证停止后不会再增加工作线程计数.
            if (!accepting.get()) {
                return false
            }

            queue = acquireQueue(target)
            synchronized(queue.monitor) {
                if (queue.events.size >= maxQueueSize) {
                    dropped = queue.events.removeFirst()
                }
                queue.events.addLast(item)

                if (!queue.running) {
                    queue.running = true
                    activeWorkers.incrementAndGet()
                    startWorker = true
                }
            }
            dropped?.let(onOverflowDiscard)
        }

        dropped?.let { droppedItem ->
            val count = overflowCounter.incrementAndGet()
            logger.warn(
                "Dropped oldest queued item due to overflow, target={}, queueCapacity={}, item={}, overflowDropCount={}",
                target,
                maxQueueSize,
                describe(droppedItem),
                count,
            )
        }

        if (startWorker) {
            startWorker(queue)
        }
        return true
    }

    /**
     * 等待所有已入队事件处理完成, 包括已经进入监听器的事件.
     *
     * @param timeout 最长等待时间, 不得为负.
     * @return 在超时前空闲时为 true; 仍有工作未完成时为 false.
     * @throws IllegalArgumentException 超时为负时抛出.
     */
    fun awaitIdle(timeout: Duration): Boolean {
        require(!timeout.isNegative) {
            "Idle timeout must not be negative"
        }

        val deadline = System.nanoTime() + timeout.toNanos()
        idleLock.withLock {
            while (activeWorkers.get() > 0 || hasQueuedWork()) {
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) {
                    return false
                }

                try {
                    idleCondition.awaitNanos(remainingNanos)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return true
    }

    /** 停止接收新事件; 已入队事件继续处理, 调用方可通过 [awaitIdle] 有界等待排空. */
    override fun close() {
        admissionLock.withLock {
            accepting.set(false)
        }
    }

    private fun acquireQueue(target: MessageTarget): ConversationQueue<T> {
        while (true) {
            val existing = queues[target]
            val queue = existing ?: queues.computeIfAbsent(target) {
                ConversationQueue(target = target, id = nextQueueId.getAndIncrement())
            }
            synchronized(queue.monitor) {
                if (queues[target] === queue) {
                    return queue
                }
            }
            // 队列在拿到锁前已被空闲工作线程摘除, 重新取得当前队列避免同一目标出现两个工作线程.
        }
    }

    private fun startWorker(queue: ConversationQueue<T>) {
        val threadName = "yuuka-pipeline-vt-${queue.id}"
        try {
            Thread.ofVirtual().name(threadName).start {
                drain(queue)
            }
        } catch (error: Exception) {
            synchronized(queue.monitor) {
                queue.running = false
            }
            notifyWorkerFinished()
            logger.error(
                "Failed to start conversation worker, target={}, thread={}",
                queue.target,
                threadName,
                error,
            )
        }
    }

    private fun drain(queue: ConversationQueue<T>) {
        try {
            while (true) {
                val next = synchronized(queue.monitor) {
                    val event = queue.events.pollFirst()
                    if (event == null) {
                        queue.running = false
                        queues.remove(queue.target, queue)
                    }
                    event
                } ?: break

                try {
                    processor(next)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    logger.warn(
                        "Conversation worker interrupted, stopping drain loop, thread={}, item={}",
                        Thread.currentThread().name,
                        describe(next),
                        error,
                    )
                    synchronized(queue.monitor) {
                        queue.events.addFirst(next)
                    }
                    break
                } catch (error: Exception) {
                    logger.error(
                        "Unhandled failure in message pipeline worker, thread={}, item={}",
                        Thread.currentThread().name,
                        describe(next),
                        error,
                    )
                }

                if (Thread.currentThread().isInterrupted) {
                    logger.warn(
                        "Conversation worker observed interrupt, stopping drain loop, thread={}",
                        Thread.currentThread().name,
                    )
                    break
                }
            }
        } finally {
            synchronized(queue.monitor) {
                queue.running = false
                if (queue.events.isEmpty()) {
                    queues.remove(queue.target, queue)
                }
            }
            notifyWorkerFinished()
        }
    }

    private fun hasQueuedWork(): Boolean =
        queues.values.any { queue ->
            synchronized(queue.monitor) {
                queue.events.isNotEmpty()
            }
        }

    private fun notifyWorkerFinished() {
        activeWorkers.decrementAndGet()
        idleLock.withLock {
            idleCondition.signalAll()
        }
    }

    private class ConversationQueue<T : Any>(
        val target: MessageTarget,
        val id: Long,
    ) {
        val monitor = Any()
        val events = ArrayDeque<T>()
        var running: Boolean = false
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ConversationDispatcher::class.java)
    }
}
