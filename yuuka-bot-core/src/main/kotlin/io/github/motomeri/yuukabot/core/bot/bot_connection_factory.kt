package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.BotAdapter

/**
 * 宿主插件管理器使用的受信适配器连接工厂.
 *
 * 该接口位于 core 而非 api, 不应注入业务插件. 工厂绑定共享注册表与入站管线, 为每次
 * 适配器连接生成唯一连接 ID, 并确保发布的事件经过统一校验, 去重与按会话串行管线.
 * 调用方必须是宿主侧编排代码, 且 [AdapterOwner] 必须由宿主验证插件后创建.
 */
interface BotConnectionFactory {

    /**
     * 为一个受信适配器插件创建尚未启动的适配器连接.
     *
     * @param owner 宿主验证的适配器插件身份.
     * @param adapter 将被该连接启动和关闭的唯一适配器实例.
     * @return 插件管理器持有, 可交给适配器作为 [AdapterHost] 使用的连接句柄.
     * @throws IllegalArgumentException 适配器平台不是合法命名空间时抛出.
     */
    fun open(owner: AdapterOwner, adapter: BotAdapter): BotConnection
}

/**
 * 基于宿主注册表与管线实现的连接工厂.
 *
 * @param botRegistry 创建并跟踪连接租约的注册表.
 * @param pipeline 接收连接发布事件的生产消息管线.
 */
internal class BotConnectionFactoryImpl(
    private val botRegistry: BotRegistry,
    private val pipeline: MessagePipeline,
) : BotConnectionFactory {

    override fun open(owner: AdapterOwner, adapter: BotAdapter): BotConnection =
        botRegistry.openConnection(
            adapterPluginId = owner.pluginId,
            adapter = adapter,
            eventPublisher = pipeline::publish,
        )
}
