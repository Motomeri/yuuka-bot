package io.github.motomeri.yuukabot.api.event

fun interface EventListener<in T : BotEvent> {
    fun onEvent(event: T)
}

interface Subscription : AutoCloseable {
    override fun close()
}

enum class EventDeduplication {
    /** 每个订阅对每个 (platform, installationEpoch, logicalEventId) 只收到最先到达的一份. */
    DISTINCT_LOGICAL_EVENT,
    /** 每个经入站校验的 Bot 观察副本都调用订阅. */
    ALL_OBSERVATIONS,
}

/**
 * 宿主事件总线. 每个订阅独立选择是否按逻辑事件折叠多 Bot 观察副本.
 */
interface EventBus {
    fun <T : BotEvent> subscribe(
        type: Class<T>,
        priority: Int = 0,
        listener: EventListener<T>,
    ): Subscription = subscribe(type, priority, EventDeduplication.DISTINCT_LOGICAL_EVENT, listener)

    fun <T : BotEvent> subscribe(
        type: Class<T>,
        priority: Int = 0,
        deduplication: EventDeduplication,
        listener: EventListener<T>,
    ): Subscription

    fun publish(event: BotEvent)
}
