package io.github.motomeri.yuukabot.sdk.plugin

import io.github.motomeri.yuukabot.api.event.Subscription
import java.time.Duration
import java.util.concurrent.Future

/**
 * 宿主为单个插件管理的虚拟线程执行器与定时任务入口.
 *
 * 插件不得自行创建线程、线程池或定时器. 卸载时宿主停止接收新任务, 取消定时任务并关闭
 * 执行器; 已提交任务的执行情况由泄漏检测器继续观察.
 */
interface PluginScheduler : AutoCloseable {
    /**
     * 异步执行一个不返回结果的任务.
     *
     * @param task 要执行的任务.
     */
    fun execute(task: () -> Unit)

    /**
     * 提交一个返回结果的任务.
     *
     * @param T 返回值类型.
     * @param task 要执行的任务.
     * @return 可用于等待或取消的 Future.
     */
    fun <T> submit(task: () -> T): Future<T>

    /**
     * 按相同 key 的提交顺序串行执行任务; 不同 key 之间可并行.
     *
     * @param key 串行分组键.
     * @param task 要执行的任务.
     */
    fun executeSerial(key: Any, task: () -> Unit)

    /**
     * 以固定周期调度任务.
     *
     * @param initialDelay 首次执行前延迟.
     * @param period 两次开始之间的周期, 必须大于零.
     * @param task 周期任务; 单次异常被记录但不终止后续调度.
     * @return 取消周期任务的句柄.
     */
    fun scheduleAtFixedRate(
        initialDelay: Duration,
        period: Duration,
        task: () -> Unit,
    ): Subscription
}
