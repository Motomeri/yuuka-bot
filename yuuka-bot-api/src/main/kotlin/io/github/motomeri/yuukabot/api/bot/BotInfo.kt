package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import java.time.Instant

/**
 * 宿主记录的 Bot 实例信息.
 *
 * @property botId Bot 的稳定标识.
 * @property displayName 面向用户的显示名.
 * @property online 当前是否在线并可参与出站候选筛选.
 * @property adapterPluginId 创建并管理该 Bot 的适配器插件 ID.
 * @property connectionId 注册该 Bot 的适配器连接标识.
 * @property capabilities 注册连接声明的消息能力快照.
 * @property connectedAt 当前连接注册或最近一次重连的时间.
 */
data class BotInfo(
    val botId: BotId,
    val displayName: String,
    val online: Boolean,
    val adapterPluginId: String,
    val connectionId: String,
    val capabilities: AdapterCapabilities,
    val connectedAt: Instant,
) {

    /** 平台 ID, 由 BotId 的命名空间派生. */
    val platform: String get() = botId.value.namespace
}
