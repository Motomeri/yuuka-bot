package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.adapter.BotCapabilities

enum class BotConnectionState { SYNCING, ACTIVE, CLOSING }

/**
 * 适配器已连接 Bot 目录在宿主中的只读投影.
 *
 * 一个 BotId 至多一条当前记录; 状态推进与连接替换都经宿主同一围栏产生. 只有 ACTIVE 项可被
 * 显式路由取句柄或进入自动路由候选, 列表本身不代表可发送.
 */
data class BotCatalogEntry(
    val botId: BotId,
    val adapterPluginId: String,
    val platform: String,
    val connectionId: ConnectionId,
    val installationEpoch: InstallationEpoch,
    val streamId: StreamId,
    val state: BotConnectionState,
    val capabilities: BotCapabilities,
    val connectedAt: java.time.Instant,
    val lastError: String? = null,
)

/** 对当前连接目录的一致只读快照查询. */
interface BotCatalog {
    fun snapshot(): List<BotCatalogEntry>
    fun get(botId: BotId): BotCatalogEntry?
}

/** 插件查询宿主物化读模型的只读入口. */
interface BotViewQuery {
    fun view(botId: BotId): BotView?
    fun group(botId: BotId, groupId: GroupId): GroupView? =
        view(botId)?.groups?.firstOrNull { it.groupId == groupId }
}
