package io.github.motomeri.yuukabot.core.event

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.BotObservedEnvelope
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.EventDeduplication
import io.github.motomeri.yuukabot.api.event.EventListener
import io.github.motomeri.yuukabot.api.event.Subscription
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 基于不可变发布快照的同步事件总线.
 *
 * 订阅者保存在写时复制的列表中, 发布时按优先级降序与订阅顺序生成快照. 每个监听器单独
 * 隔离可恢复的 [Exception], 因此普通业务异常不会中断同一事件的其它监听器; JVM 级
 * [Error] 不在此处吞掉, 交给线程的未捕获异常处理. 监听器抛出 [InterruptedException]
 * 时恢复当前线程中断标志并结束本次事件的剩余分发. 监听器可重入地订阅, 取消订阅或发布
 * 事件; 变更只影响后续发布快照.
 */
class EventBusImpl : EventBus {

    private val registrations = CopyOnWriteArrayList<Registration<*>>()
    private val nextOrder = AtomicLong()

    override fun <T : BotEvent> subscribe(
        type: Class<T>,
        priority: Int,
        deduplication: EventDeduplication,
        listener: EventListener<T>,
    ): Subscription {
        val registration = Registration(
            type = type,
            priority = priority,
            order = nextOrder.getAndIncrement(),
            deduplication = deduplication,
            listener = listener,
        )
        registrations.add(registration)
        return registration
    }

    override fun publish(event: BotEvent) {
        val snapshot = registrations.toList()
            .sortedWith(DISPATCH_ORDER)

        for (registration in snapshot) {
            if (registration.closed.get()) {
                continue
            }

            try {
                registration.deliver(event)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                logger.warn(
                    "Event listener interrupted, dispatch stopped, typeId={}, priority={}",
                    event.typeId,
                    registration.priority,
                    error,
                )
                return
            } catch (error: Exception) {
                logger.error(
                    "Event listener failed, typeId={}, priority={}",
                    event.typeId,
                    registration.priority,
                    error,
                )
            }
        }
    }

    private inner class Registration<T : BotEvent>(
        private val type: Class<T>,
        val priority: Int,
        val order: Long,
        private val deduplication: EventDeduplication,
        private val listener: EventListener<T>,
    ) : Subscription {

        val closed = AtomicBoolean(false)
        private val seenLogicalEvents: MutableSet<DedupKey>? =
            if (deduplication == EventDeduplication.DISTINCT_LOGICAL_EVENT) ConcurrentHashMap.newKeySet() else null

        fun deliver(event: BotEvent) {
            if (!type.isInstance(event)) {
                return
            }
            if (seenLogicalEvents != null && event is BotObservedEnvelope) {
                val key = DedupKey(
                    platform = event.observerBotId.value.namespace,
                    installationEpoch = event.installationEpoch.value,
                    logicalEventId = event.logicalEventId.value,
                )
                if (!seenLogicalEvents.add(key)) {
                    return
                }
            }

            listener.onEvent(type.cast(event))
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                registrations.remove(this)
            }
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(EventBusImpl::class.java)

        // 相同优先级必须保持订阅顺序, 因此再以单调递增的序号升序排列.
        private val DISPATCH_ORDER: Comparator<Registration<*>> =
            compareByDescending<Registration<*>> { it.priority }
                .thenBy { it.order }
    }

    private data class DedupKey(val platform: String, val installationEpoch: String, val logicalEventId: String)
}
