package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.CommonEventTypes
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.MessageEvent
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * 入站消息管线.
 *
 * 提交线程只做快速入口校验与按会话入队; 每个会话的工作虚拟线程按 FIFO 串行执行
 * 去重, 更新成员观察与同步事件分发. 因此同一会话内业务监听器绝不会并发执行, 不同会话
 * 可以并行. 无效事件被拒绝并记录告警, 不向适配器抛异常; 单个事件失败不会终止工作线程.
 *
 * @param eventBus 同步事件总线, 监听器异常由总线隔离.
 * @param botRegistry 校验来源 Bot 注册状态.
 * @param deduplicator 窗口内去重.
 * @param membership 群聊与频道的成员观察.
 * @param maxQueueSize 每个会话等待队列容量, 默认 256.
 */
internal class MessagePipeline(
    private val eventBus: EventBus,
    private val botRegistry: BotRegistry,
    private val deduplicator: Deduplicator,
    private val membership: ConversationMembership,
    maxQueueSize: Int = 256,
) : AutoCloseable {

    private val dispatcher = ConversationDispatcher(maxQueueSize = maxQueueSize) { event ->
        process(event)
    }
    private val rejectedCounter = AtomicLong()
    private val dispatchedCounter = AtomicLong()

    /** 因入口校验失败或管线停止接收而被拒绝的事件数量. */
    val rejectedCount: Long get() = rejectedCounter.get()

    /** 已进入同步事件总线分发的唯一事件数量. */
    val dispatchedCount: Long get() = dispatchedCounter.get()

    /** 因每会话队列溢出被丢弃的等待事件数量. */
    val overflowDropCount: Long get() = dispatcher.overflowDropCount

    /**
     * 入口校验后按会话提交事件.
     *
     * 未注册或离线 Bot 的事件, 目标平台与来源 Bot 命名空间不一致的事件, 以及非
     * `common:message.received` 类型都会被拒绝并记录告警. 管线停止接收后也不抛异常.
     *
     * @param event 适配器发布的入站消息事件.
     */
    fun publish(event: MessageEvent) {
        val rejection = validate(event)
        if (rejection != null) {
            rejectedCounter.incrementAndGet()
            logger.warn(
                "Rejected inbound message, sourceBotId={}, target={}, messageId={}, reason={}",
                event.sourceBotId,
                event.target,
                event.messageId,
                rejection,
            )
            return
        }

        if (!dispatcher.submit(event.target, event)) {
            rejectedCounter.incrementAndGet()
            logger.warn(
                "Rejected inbound message because pipeline is stopping, sourceBotId={}, target={}, messageId={}",
                event.sourceBotId,
                event.target,
                event.messageId,
            )
        }
    }

    /**
     * 有界等待当前已提交事件全部处理完毕.
     *
     * @param timeout 最长等待时间.
     * @return 在超时前空闲时为 true.
     */
    fun awaitIdle(timeout: Duration): Boolean = dispatcher.awaitIdle(timeout)

    /** 立即清理到期的会话成员观察. */
    fun purgeMembership(): Int = membership.purgeExpired()

    /** 停止接收新事件; 已入队事件继续排空, 由运行时通过 [awaitIdle] 有界等待. */
    override fun close() {
        dispatcher.close()
    }

    private fun validate(event: MessageEvent): String? {
        if (event.typeId != CommonEventTypes.MESSAGE_RECEIVED) {
            return "event type must be ${CommonEventTypes.MESSAGE_RECEIVED}"
        }

        val binding = botRegistry.binding(event.sourceBotId)
        if (binding == null || !binding.info.online) {
            return "source Bot is not registered as online"
        }
        if (event.target.platform != event.sourceBotId.value.namespace) {
            return "target platform '${event.target.platform}' does not match source Bot " +
                "namespace '${event.sourceBotId.value.namespace}'"
        }

        return null
    }

    private fun process(event: MessageEvent) {
        if (deduplicator.isDuplicate(event)) {
            return
        }

        // 只有原子去重胜出的首发事件才能刷新成员观察.
        membership.observe(event.target, event.sourceBotId)
        eventBus.publish(event)
        dispatchedCounter.incrementAndGet()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(MessagePipeline::class.java)
    }
}
