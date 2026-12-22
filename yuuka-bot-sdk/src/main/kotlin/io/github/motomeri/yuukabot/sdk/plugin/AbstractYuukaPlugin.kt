package io.github.motomeri.yuukabot.sdk.plugin

import org.pf4j.Plugin
import org.pf4j.PluginWrapper

/**
 * 所有 YuukaBot 插件入口类的基类.
 *
 * 宿主负责实例化、注入桥接并驱动完整生命周期. 子类只实现 [onStart] 与可选的 [onStop],
 * 业务 Bean 使用 Spring 注解声明. [start] 与 [stop] 为 final, 防止插件绕过宿主的清理序列.
 *
 * @param wrapper PF4J 创建的插件描述包装器.
 */
abstract class AbstractYuukaPlugin(wrapper: PluginWrapper) : Plugin(wrapper) {

    private lateinit var bridge: PluginBridge
    private lateinit var runtime: PluginRuntimeContext

    /**
     * 仅由宿主桥接层调用, 注入桥接与运行时上下文.
     *
     * @param bridge 宿主实现的桥接器.
     * @param runtime 本次实例专属上下文.
     * @throws IllegalStateException 同一实例被重复注入时抛出.
     */
    fun attach(bridge: PluginBridge, runtime: PluginRuntimeContext) {
        check(!this::bridge.isInitialized) { "plugin already attached" }
        this.bridge = bridge
        this.runtime = runtime
    }

    /**
     * 返回宿主注入的运行时上下文.
     *
     * @return 本次启动实例的上下文.
     * @throws UninitializedPropertyAccessException 宿主尚未 attach 时抛出.
     */
    fun runtimeContext(): PluginRuntimeContext = runtime

    /** 委托宿主完成整个启动事务; 插件不得覆盖. */
    final override fun start() {
        check(this::bridge.isInitialized) { "plugin not attached by host" }
        bridge.start(this)
    }

    /** 委托宿主完成撤销与清理; 插件不得覆盖. */
    final override fun stop() {
        if (this::bridge.isInitialized) {
            bridge.stop(this)
        }
    }

    /**
     * 子容器 refresh 与 SPI 收集完成后的启动钩子.
     *
     * 此时可通过 Spring 注入或 [context] 获取插件作用域服务; 应避免执行阻塞操作.
     *
     * @param context 与本实例对应的运行时上下文.
     */
    protected abstract fun onStart(context: PluginRuntimeContext)

    /** 撤销贡献并关闭子容器之前调用的停止钩子, 用于释放插件自有资源. */
    protected open fun onStop() = Unit

    /**
     * 仅由宿主桥接层调用以执行受保护的启动钩子; 插件作者不得直接调用.
     *
     * @param context 本次实例的运行时上下文.
     */
    fun invokeOnStartForHost(context: PluginRuntimeContext) {
        onStart(context)
    }

    /** 仅由宿主桥接层调用以执行受保护的停止钩子; 插件作者不得直接调用. */
    fun invokeOnStopForHost() {
        onStop()
    }
}
