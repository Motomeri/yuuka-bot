package io.github.motomeri.yuukabot.api.event

/**
 * 事件监听器.
 *
 * 同一事件的监听器按优先级从大到小执行; 相同优先级保持订阅顺序. 监听器由宿主同步调用,
 * 不应耗时阻塞, 耗时操作应交给插件调度器.
 *
 * @param T 该监听器能接收的事件类型.
 */
fun interface EventListener<in T : BotEvent> {
    /**
     * 处理一个已发布事件.
     *
     * 宿主捕获实现抛出的异常并记录日志, 不中断其它监听器. 实现不应抛异常作为正常控制流.
     *
     * @param event 与订阅类型匹配的事件实例.
     */
    fun onEvent(event: T)
}

/**
 * 可关闭的事件订阅句柄.
 *
 * 关闭后对应监听器不再接收事件; 重复关闭应当是无害的幂等操作.
 */
interface Subscription : AutoCloseable {
    /** 取消该订阅. 宿主保证重复调用不会重复移除或抛出异常. */
    override fun close()
}

/**
 * 宿主事件总线.
 *
 * 事件在进程内按引用同步分发, 按监听器订阅的具体事件类匹配. 发布某个类的实例只会通知
 * 订阅了该类的监听器, 未知事件类不经过反射或反序列化. 插件作用域实现还会隔离私有事件,
 * 但公共契约仅规定同步分发与异常隔离.
 */
interface EventBus {

    /**
     * 订阅一个具体事件类型.
     *
     * @param T 监听的事件类型.
     * @param type 监听的事件运行时类, 只有该类的实例才会触发监听器.
     * @param priority 分发优先级, 数值越大越先执行, 默认 0.
     * @param listener 接收事件的回调.
     * @return 用于取消订阅的句柄.
     */
    fun <T : BotEvent> subscribe(
        type: Class<T>,
        priority: Int = 0,
        listener: EventListener<T>,
    ): Subscription

    /**
     * 同步广播一个事件.
     *
     * 每个匹配监听器至多被调用一次. 单个监听器失败由实现记录并隔离, 不向发布方传播,
     * 后续监听器仍按优先级继续接收事件.
     *
     * @param event 要广播的事件实例.
     */
    fun publish(event: BotEvent)
}
