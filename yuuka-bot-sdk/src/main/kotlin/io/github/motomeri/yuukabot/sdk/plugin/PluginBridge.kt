package io.github.motomeri.yuukabot.sdk.plugin

/**
 * 宿主在 SDK 与 core 之间的窄桥接边界.
 *
 * 插件作者不实现或调用本接口; 它由宿主协调器实现并只通过 [AbstractYuukaPlugin] 委托.
 */
interface PluginBridge {
    /**
     * 在 PF4J 启动插件前注入桥接与运行时上下文, 每个插件实例只允许一次.
     *
     * @param plugin 即将启动的插件实例.
     * @param runtime 该实例专属的运行时上下文.
     */
    fun attach(plugin: AbstractYuukaPlugin, runtime: PluginRuntimeContext)

    /**
     * 完成配置绑定、子容器创建与 refresh、SPI 收集及启动钩子.
     *
     * @param plugin 已 attach 的插件实例.
     */
    fun start(plugin: AbstractYuukaPlugin)

    /**
     * 撤销贡献、调用停止钩子并关闭子容器.
     *
     * @param plugin 要停止的插件实例; 重复调用应当无害.
     */
    fun stop(plugin: AbstractYuukaPlugin)
}
