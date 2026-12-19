package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginLifecycleCoordinator
import io.github.motomeri.yuukabot.core.plugin.PluginOperationException
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 管理端点触发的异步优雅关闭.
 *
 * 先让协调器进入 draining 并拒绝后续操作, 再在独立守护线程中短暂延迟后关闭 Spring 上下文;
 * 延迟保证 202 响应先写出. 上下文关闭会驱动 SmartLifecycle 停止全部插件.
 *
 * @param beginDraining 尝试进入 draining 的原子准入函数.
 * @param closeAction 延迟后执行的上下文关闭动作.
 */
internal class HostShutdownService(
    private val beginDraining: () -> Boolean,
    private val closeAction: () -> Unit,
) {
    constructor(coordinator: PluginLifecycleCoordinator, context: ApplicationContext) : this(
        beginDraining = coordinator::beginShutdown,
        closeAction = { (context as? ConfigurableApplicationContext)?.close() },
    )

    private val requested = AtomicBoolean(false)

    /**
     * 请求关闭; 若已有生命周期操作正在进行或已请求关闭则返回 PLUGIN_BUSY.
     *
     * @throws PluginOperationException 忙碌或 draining 时抛出.
     */
    fun requestShutdown() {
        if (!beginDraining()) {
            throw PluginOperationException(
                "PLUGIN_BUSY",
                "A plugin or configuration operation is already in progress",
                retryAfter = true,
            )
        }
        if (!requested.compareAndSet(false, true)) {
            throw PluginOperationException(
                "PLUGIN_BUSY",
                "Shutdown has already been requested",
                retryAfter = true,
            )
        }
        Thread.ofPlatform().daemon(true).name("yuuka-shutdown").start {
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            closeAction()
        }
    }
}
