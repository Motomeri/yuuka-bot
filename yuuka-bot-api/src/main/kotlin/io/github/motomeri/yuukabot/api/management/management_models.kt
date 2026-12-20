package io.github.motomeri.yuukabot.api.management

import java.time.Instant

/**
 * 对外暴露的插件生命周期状态.
 *
 * `DISCOVERED` 与 `REJECTED` 是宿主态; 其余状态与 PF4J 状态对应. 启用即加载并启动,
 * 禁用即卸载, 不存在持久的禁用状态.
 */
enum class PluginState {
    DISCOVERED,
    REJECTED,
    CREATED,
    RESOLVED,
    STARTED,
    STOPPED,
    FAILED,
    UNLOADED,
}

/**
 * 插件状态与诊断信息的不可变视图快照.
 *
 * @property id 插件 ID.
 * @property name 展示名.
 * @property version 当前元数据版本.
 * @property state 当前生命周期状态.
 * @property unloadable 是否允许卸载与热重载.
 * @property dependencies 声明依赖的插件 ID 列表.
 * @property dependents 声明依赖本插件的插件 ID 列表.
 * @property configState 配置状态摘要.
 * @property failureStage 最近一次失败的阶段.
 * @property failureReason 最近一次失败的原因.
 * @property leakWarnings 尚未消除的类加载器或线程泄漏告警.
 * @property startedAt 当前启动实例的启动时间; 未启动时为 null.
 */
data class PluginView(
    val id: String,
    val name: String,
    val version: String,
    val state: PluginState,
    val unloadable: Boolean,
    val dependencies: List<String>,
    val dependents: List<String>,
    val configState: String,
    val failureStage: String?,
    val failureReason: String?,
    val leakWarnings: List<String>,
    val startedAt: Instant?,
)

/**
 * 单次插件生命周期操作的汇总报告.
 *
 * @property action 操作名.
 * @property requested 请求涉及的插件 ID.
 * @property succeeded 成功处理的插件 ID.
 * @property skipped 被跳过插件及原因.
 * @property failed 失败插件及原因.
 * @property unloaded 实际卸载的插件 ID.
 * @property reloaded 实际重新启动的插件 ID.
 * @property warnings 非致命告警.
 */
data class PluginOperationReport(
    val action: String,
    val requested: List<String>,
    val succeeded: List<String> = emptyList(),
    val skipped: Map<String, String> = emptyMap(),
    val failed: Map<String, String> = emptyMap(),
    val unloaded: List<String> = emptyList(),
    val reloaded: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

/**
 * 重扫插件目录的结果.
 *
 * @property discovered 新发现或由拒绝态恢复为可加载的插件 ID.
 * @property revalidated 重新校验通过的原有条目.
 * @property removed 因 JAR 删除而移除的未加载条目.
 * @property pendingReload 磁盘制品已变化但仍在运行的插件.
 * @property errors 非法条目或文件及原因.
 */
data class PluginRescanReport(
    val discovered: List<String>,
    val revalidated: List<String>,
    val removed: List<String>,
    val pendingReload: List<String>,
    val errors: Map<String, String>,
)

/**
 * 全量配置重载报告.
 *
 * @property revision 重载后的全局配置 revision; 失败时保持旧值.
 * @property changedPlugins 发生变化的插件 ID.
 * @property unchangedPlugins 未发生变化的插件 ID.
 * @property errors 失败插件或配置项及原因.
 */
data class ConfigReloadReport(
    val revision: Long,
    val changedPlugins: List<String>,
    val unchangedPlugins: List<String>,
    val errors: Map<String, String> = emptyMap(),
)

/**
 * 公开存活检查响应, 不包含插件或 Bot 明细.
 *
 * @property status 固定为 `UP` 或 `DOWN`.
 * @property version 宿主发布版本.
 * @property uptimeSeconds 进程内宿主已运行秒数.
 */
data class HealthResponse(
    val status: String,
    val version: String,
    val uptimeSeconds: Long,
)

/** 显式要求某 Bot 放弃逐条续传的宿主管理请求. */
data class ForceResyncRequest(val reason: String = "")

/** forceResyncBot 的管理结果; accepted=false 表示 BotId 当前不存在. */
data class ForceResyncReport(
    val botId: String,
    val accepted: Boolean,
    val reason: String,
)

/** 宿主 Bot 管理审计条目的只读视图. */
data class BotAuditView(
    val occurredAt: Instant,
    val action: String,
    val botId: String,
    val reason: String,
    val connectionId: String?,
    val result: String,
)

/** 长期平台桥重建结果. */
data class BridgeRestartReport(
    val pluginId: String,
    val restarted: Boolean,
)
