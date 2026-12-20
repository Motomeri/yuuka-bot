package io.github.motomeri.yuukabot.sdk.plugin

import io.github.motomeri.yuukabot.api.bot.BotCatalog
import io.github.motomeri.yuukabot.api.bot.BotOperations
import io.github.motomeri.yuukabot.api.bot.BotRouting
import io.github.motomeri.yuukabot.api.bot.BotViewQuery
import io.github.motomeri.yuukabot.api.bot.HostInstanceId
import io.github.motomeri.yuukabot.api.config.PluginConfig
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.sdk.web.PluginWebRoutes
import java.nio.file.Path

/**
 * 一个插件实例专属的运行时上下文.
 *
 * 同一批插件作用域对象既注册进插件子容器, 也由此暴露, 两种获取方式等价.
 *
 * @property pluginId 插件 ID.
 * @property pluginVersion 本次启动元数据版本.
 * @property homeDirectory 宿主运行目录 YUUKA_HOME.
 * @property dataDirectory 该插件专属数据目录.
 * @property hostInstanceId 当前宿主进程标识.
 * @property botCatalog 当前已连接 Bot 目录的只读投影.
 * @property botView 物化读模型查询.
 * @property botOperations 显式 Bot 动作入口.
 * @property botRouting 独立自动路由入口.
 * @property eventBus 该插件的同步作用域事件总线.
 * @property scheduler 该插件专属调度器.
 * @property web 该插件的函数式 Web 路由注册入口.
 * @property config 已声明 `config.class` 时的类型化配置持有器, 否则为 null.
 * @property rawConfig 该插件始终可用的只读 JSON 视图; 未声明类型化配置且无文件时为空对象.
 */
class PluginRuntimeContext(
    val pluginId: String,
    val pluginVersion: String,
    val homeDirectory: Path,
    val dataDirectory: Path,
    val hostInstanceId: HostInstanceId,
    val botCatalog: BotCatalog,
    val botView: BotViewQuery,
    val botOperations: BotOperations,
    val botRouting: BotRouting,
    val eventBus: EventBus,
    val scheduler: PluginScheduler,
    val web: PluginWebRoutes,
    val config: PluginConfig<*>?,
    val rawConfig: ConfigView?,
)
