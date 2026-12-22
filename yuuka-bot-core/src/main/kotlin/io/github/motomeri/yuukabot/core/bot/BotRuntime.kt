package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/** Bot v2 运行时的 Spring 生命周期; Spring 就绪后发布一次 HostReadyEvent. */
internal class BotRuntime(
    private val eventBus: EventBus,
    private val botSystem: BotSystem,
    private val clock: Clock,
) : SmartLifecycle, ApplicationListener<ApplicationReadyEvent> {
    private val running = AtomicBoolean(false)
    private val hostReadyPublished = AtomicBoolean(false)

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        hostReadyPublished.set(false)
        logger.info("Bot runtime v2 started: activeBots={}", botSystem.snapshot().count { it.state.name == "ACTIVE" })
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        botSystem.close()
        logger.info("Bot runtime v2 stopped")
    }

    override fun stop(callback: Runnable) {
        try { stop() } finally { callback.run() }
    }

    override fun isRunning(): Boolean = running.get()

    override fun onApplicationEvent(event: ApplicationReadyEvent) {
        publishHostReady()
    }

    internal fun publishHostReady() {
        if (!running.get() || !hostReadyPublished.compareAndSet(false, true)) return
        val ready = HostReadyEvent(occurredAt = clock.instant())
        logger.info("Host ready: publishing event, occurredAt={}", ready.occurredAt)
        eventBus.publish(ready)
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(BotRuntime::class.java)
    }
}
