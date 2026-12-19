package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bot 后端的 Spring 生命周期编排.
 *
 * 启动时开启一个守护的会话观察清理任务并记录空转状态; Spring 应用完全就绪后向事件总线
 * 发布一次 [HostReadyEvent]. 停止时先关闭管线入口, 在有界时间内等待已入队事件排空, 再
 * 终止清理任务. 本类不启动任何适配器, 没有适配器时后端保持空转且不创建消息工作线程.
 *
 * @param eventBus 发布宿主就绪事件的总线.
 * @param botRegistry 启动日志中统计当前在线 Bot 数量.
 * @param pipeline 入站消息管线, 停止时负责排空.
 * @param membership 定期清理其过期观察.
 * @param settings 排空超时与清理间隔等运行参数.
 * @param clock 生成就绪事件时间戳的时钟.
 */
internal class BotRuntime(
    private val eventBus: EventBus,
    private val botRegistry: BotRegistry,
    private val pipeline: MessagePipeline,
    private val membership: ConversationMembership,
    private val settings: BotRuntimeSettings,
    private val clock: Clock,
) : SmartLifecycle, ApplicationListener<ApplicationReadyEvent> {

    private val running = AtomicBoolean(false)
    private val hostReadyPublished = AtomicBoolean(false)

    @Volatile
    private var membershipCleaner: ScheduledExecutorService? = null

    /** 启动清理任务; 自动启动且重复调用无副作用的生命周期入口. */
    override fun start() {
        if (!running.compareAndSet(false, true)) {
            return
        }
        hostReadyPublished.set(false)

        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread.ofPlatform()
                .daemon(true)
                .name("yuuka-membership-cleaner")
                .unstarted(runnable)
        }
        val intervalNanos = settings.membershipCleanupInterval.toNanos()
        try {
            scheduler.scheduleWithFixedDelay(
                ::cleanupMembership,
                intervalNanos,
                intervalNanos,
                TimeUnit.NANOSECONDS,
            )
            membershipCleaner = scheduler
        } catch (error: RuntimeException) {
            scheduler.shutdownNow()
            running.set(false)
            throw error
        }

        logger.info(
            "Bot runtime started: onlineBots={}, queueCapacityPerConversation={}, membershipTtl={}, cleanupInterval={}",
            botRegistry.onlineBotInfos().size,
            settings.conversationQueueCapacity,
            settings.membershipTtl,
            settings.membershipCleanupInterval,
        )
    }

    /** 有界排空消息管线并停止清理任务; 重复调用无副作用. */
    override fun stop() {
        if (!running.compareAndSet(true, false)) {
            return
        }

        logger.info(
            "Stopping Bot runtime: closing inbound pipeline, drainTimeout={}",
            settings.shutdownDrainTimeout,
        )
        pipeline.close()
        val drained = pipeline.awaitIdle(settings.shutdownDrainTimeout)
        if (drained) {
            logger.info("Inbound message pipeline drained")
        } else {
            logger.warn(
                "Inbound message pipeline did not drain within {}",
                settings.shutdownDrainTimeout,
            )
        }

        val scheduler = membershipCleaner
        membershipCleaner = null
        if (scheduler != null) {
            stopCleaner(scheduler)
        }
        logger.info("Bot runtime stopped")
    }

    /** 先停止运行时, 无论停止是否成功都通知 Spring 生命周期继续. */
    override fun stop(callback: Runnable) {
        try {
            stop()
        } finally {
            callback.run()
        }
    }

    override fun isRunning(): Boolean = running.get()

    /**
     * 宿主应用就绪事件到达后通知业务监听器.
     *
     * 只发布一次; 运行时未启动或已停止时忽略. 事件监听器异常由事件总线隔离.
     *
     * @param event Spring Boot 的应用就绪事件.
     */
    override fun onApplicationEvent(event: ApplicationReadyEvent) {
        publishHostReady()
    }

    /** 在运行时存活期间发布一次宿主就绪事件; 供 Spring 就绪回调与同一模块测试调用. */
    internal fun publishHostReady() {
        if (!running.get() || !hostReadyPublished.compareAndSet(false, true)) {
            return
        }

        val ready = HostReadyEvent(occurredAt = clock.instant())
        logger.info("Host ready: publishing event, occurredAt={}", ready.occurredAt)
        eventBus.publish(ready)
    }

    private fun cleanupMembership() {
        try {
            val purged = membership.purgeExpired()
            if (purged > 0) {
                logger.debug("Purged {} expired conversation membership observation(s)", purged)
            }
        } catch (error: RuntimeException) {
            logger.warn("Periodic conversation membership cleanup failed", error)
        }
    }

    private fun stopCleaner(scheduler: ScheduledExecutorService) {
        scheduler.shutdownNow()
        try {
            if (!scheduler.awaitTermination(cleanerShutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                logger.warn(
                    "Conversation membership cleaner did not terminate within {}",
                    cleanerShutdownTimeout,
                )
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.warn("Interrupted while stopping conversation membership cleaner")
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(BotRuntime::class.java)
        private val cleanerShutdownTimeout: Duration = Duration.ofSeconds(5)
    }
}
