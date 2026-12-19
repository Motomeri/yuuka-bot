package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterHost

/**
 * 宿主创建的适配器连接句柄.
 *
 * 该窄接口只向插件管理器提供连接生命周期能力: 适配器启动时只接收其 [AdapterHost] 视图,
 * 插件管理器保留句柄并在适配器停止, 连接失败或插件卸载时调用 [close]. 关闭幂等, 会撤销
 * 该连接的全部 Bot 绑定并停止接收其注册与发布; 同一适配器插件的新连接可随后接管 BotId.
 */
interface BotConnection : AdapterHost, AutoCloseable {

    /** 终止本次连接; 重复调用无副作用. */
    override fun close()
}
