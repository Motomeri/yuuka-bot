package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.MessageEvent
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
 * @param maxQueueSize 每个会话最多等待的事件数量, 必须为正.
 * @param processor 单个事件的顺序处理逻辑; 实现应自行隔离业务异常.
 * @throws IllegalArgumentException 队列容量不是正数时抛出.
 */
internal class ConversationDispatcher(
    private val maxQueueSize: Int = 256,
    private val processor: (MessageEvent) -> Unit,
) : AutoCloseable {

    init {
        require(maxQueueSize > 0) {
            "Conversation queue capacity must be positive"
        }
    }

    private val accepting = AtomicBoolean(true)
    private val admissionLock = ReentrantLock()
    private val queues = ConcurrentHashMap<MessageTarget, ConversationQueue>()
    private val activeWorkers = AtomicInteger()
    private val idleLock = ReentrantLock()
    private val idleCondition = idleLock.newCondition()
    private val nextQueueId = AtomicLong(1)
    private val overflowCounter = AtomicLong()

    /** 因队列溢出被丢弃的最旧等待事件数量. */
    val overflowDropCount: Long get() = overflowCounter.get()

    /**
     * 提交一个事件到目标的 FIFO 队列.
     *
     * 同一调用线程的提交顺序就是入队顺序. 若调度器已经停止接收则返回 false, 不抛出异常.
     *
     * @param target 决定串行队列的会话目标.
     * @param event 已通过入口校验的事件.
     * @return 已入队时为 true; 正在停止或已停止时为 false.
     */
    fun submit(target: MessageTarget, event: MessageEvent): Boolean {
        if (!accepting.get()) {
            return false
        }

        var dropped: MessageEvent? = null
        var startWorker = false
        lateinit var queue: ConversationQueue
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
                queue.events.addLast(event)

                if (!queue.running) {
                    queue.running = true
                    activeWorkers.incrementAndGet()
                    startWorker = true
                }
            }
        }

        dropped?.let { droppedEvent ->
            val count = overflowCounter.incrementAndGet()
            logger.warn(
                "Dropped oldest queued message due to overflow, target={}, queueCapacity={}, droppedMessageId={}, droppedOccurredAt={}, overflowDropCount={}",
                target,
                maxQueueSize,
                droppedEvent.messageId,
                droppedEvent.occurredAt,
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
            while (activeWorkers.get() > 0) {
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

    private fun acquireQueue(target: MessageTarget): ConversationQueue {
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

    private fun startWorker(queue: ConversationQueue) {
        val threadName = "yuuka-pipeline-vt-${queue.id}"
        try {
            Thread.ofVirtual().name(threadName).start {
                drain(queue)
            }
        } catch (error: Throwable) {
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

    private fun drain(queue: ConversationQueue) {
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
                } catch (error: Throwable) {
                    logger.error(
                        "Unhandled failure in message pipeline, target={}, sourceBotId={}, messageId={}",
                        next.target,
                        next.sourceBotId,
                        next.messageId,
                        error,
                    )
                }
            }
        } finally {
            synchronized(queue.monitor) {
                queue.running = false
            }
            notifyWorkerFinished()
        }
    }

    private fun notifyWorkerFinished() {
        activeWorkers.decrementAndGet()
        idleLock.withLock {
            idleCondition.signalAll()
        }
    }

    private class ConversationQueue(
        val target: MessageTarget,
        val id: Long,
    ) {
        val monitor = Any()
        val events = ArrayDeque<MessageEvent>()
        var running: Boolean = false
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ConversationDispatcher::class.java)
    }
}
