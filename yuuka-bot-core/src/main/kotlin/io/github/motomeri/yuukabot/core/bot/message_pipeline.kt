package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.CommonEventTypes
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.MessageEvent
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 入站消息管线.
 *
 * 提交线程依次执行入口校验, 原子去重与按会话入队; 重复事件在占用等待容量前即被丢弃.
 * 每个会话的工作虚拟线程按 FIFO 串行更新成员观察并同步分发事件, 因此同一会话内业务
 * 监听器绝不会并发执行, 不同会话可以并行. 若管线正在关闭而无法接纳新事件, 或队列溢出
 * 淘汰等待项, 对应该次登记的凭证会被精确回滚, 使合法重试不被误判为重复. 无效事件被拒绝
 * 并记录告警, 不向适配器抛异常; 单个事件失败不会终止工作线程.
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

    private val ingressLock = ReentrantLock()
    private val dispatcher = ConversationDispatcher<PipelineSubmission>(
        maxQueueSize = maxQueueSize,
        targetOf = { submission -> submission.event.target },
        describe = { submission ->
            "sourceBotId=${submission.event.sourceBotId}, messageId=${submission.event.messageId}, " +
                "occurredAt=${submission.event.occurredAt}"
        },
        processor = { submission -> process(submission.event) },
        onOverflowDiscard = { submission -> deduplicator.release(submission.claim) },
    )
    private val rejectedCounter = AtomicLong()
    private val dispatchedCounter = AtomicLong()

    /** 因入口校验失败或管线停止接收而被拒绝的事件数量. */
    val rejectedCount: Long get() = rejectedCounter.get()

    /** 已进入同步事件总线分发的唯一事件数量. */
    val dispatchedCount: Long get() = dispatchedCounter.get()

    /** 因每会话队列溢出被丢弃的等待事件数量. */
    val overflowDropCount: Long get() = dispatcher.overflowDropCount

    /**
     * 入口校验与原子去重后按会话提交事件.
     *
     * 未注册或离线 Bot 的事件, 目标平台与来源 Bot 命名空间不一致的事件, 以及非
     * `common:message.received` 类型都会被拒绝并记录告警. 重复消息在入队前丢弃; 管线停止
     * 接收导致提交失败时撤销本次去重登记, 不抛异常.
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

        var rejectedWhileStopping = false
        ingressLock.withLock {
            // 入队补偿也在该临界区内完成, 避免关闭或溢出尚未回滚时被并发重试误判为重复.
            val claim = deduplicator.claim(event) ?: return
            if (!dispatcher.submit(PipelineSubmission(event, claim))) {
                deduplicator.release(claim)
                rejectedWhileStopping = true
            }
        }
        if (rejectedWhileStopping) {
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
        // 只有成功入队且未被溢出淘汰的唯一事件才会进入工作线程并刷新成员观察.
        membership.observe(event.target, event.sourceBotId)
        eventBus.publish(event)
        dispatchedCounter.incrementAndGet()
    }

    private data class PipelineSubmission(
        val event: MessageEvent,
        val claim: Deduplicator.Claim,
    )

    private companion object {
        private val logger = LoggerFactory.getLogger(MessagePipeline::class.java)
    }
}
