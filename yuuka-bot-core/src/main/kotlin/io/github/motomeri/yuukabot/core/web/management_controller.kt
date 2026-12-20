package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.api.bot.BotCatalogEntry
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotView
import io.github.motomeri.yuukabot.api.management.BotAuditView
import io.github.motomeri.yuukabot.api.management.BridgeRestartReport
import io.github.motomeri.yuukabot.api.management.ConfigReloadReport
import io.github.motomeri.yuukabot.api.management.ForceResyncReport
import io.github.motomeri.yuukabot.api.management.ForceResyncRequest
import io.github.motomeri.yuukabot.api.management.HealthResponse
import io.github.motomeri.yuukabot.api.management.PluginOperationReport
import io.github.motomeri.yuukabot.api.management.PluginRescanReport
import io.github.motomeri.yuukabot.api.management.PluginView
import io.github.motomeri.yuukabot.core.bot.AdapterSupervisor
import io.github.motomeri.yuukabot.core.bot.BotSystem
import io.github.motomeri.yuukabot.core.plugin.HOST_VERSION
import io.github.motomeri.yuukabot.core.plugin.PluginLifecycleCoordinator
import io.github.motomeri.yuukabot.core.plugin.PluginOperationException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 宿主管理 API 的纯 HTTP 适配层.
 *
 * 控制器只做参数/状态码映射, 生命周期、配置与关闭业务全部委托协调器或关闭服务. 鉴权已由
 * [HostAuthFilter] 在进入控制器前完成.
 *
 * @param coordinator 插件与配置单写者协调器.
 * @param shutdownService 优雅关闭触发服务.
 * @param clock 健康检查运行时长时钟.
 */
@RestController
@RequestMapping("/api/v1")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class ManagementController(
    private val coordinator: PluginLifecycleCoordinator,
    private val shutdownService: HostShutdownService,
    @Qualifier("botSystem") private val botSystem: BotSystem,
    private val adapterSupervisor: AdapterSupervisor,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val startedAt: Instant = clock.instant()

    /** 公开存活检查, 只暴露最小运行信息. */
    @GetMapping("/health")
    fun health(): HealthResponse = HealthResponse(
        status = "UP",
        version = HOST_VERSION,
        uptimeSeconds = Duration.between(startedAt, clock.instant()).seconds.coerceAtLeast(0),
    )

    /** 插件详细信息列表. */
    @GetMapping("/plugins")
    fun plugins(): List<PluginView> = coordinator.views()

    /** 单个插件详情. */
    @GetMapping("/plugins/{id}")
    fun plugin(@PathVariable id: String): PluginView = coordinator.view(id)
        ?: throw PluginOperationException(
            "PLUGIN_NOT_FOUND",
            "Plugin '$id' is not known to the host",
            pluginId = id,
        )

    /** 重扫目录, 只发现不加载. */
    @PostMapping("/plugins/rescan")
    fun rescan(): PluginRescanReport = coordinator.rescan()

    /** 加载并启动插件及必需依赖闭包. */
    @PostMapping("/plugins/{id}/load")
    fun load(@PathVariable id: String): PluginOperationReport = coordinator.load(id)

    /** 卸载插件及依赖方子树. */
    @PostMapping("/plugins/{id}/unload")
    fun unload(@PathVariable id: String): PluginOperationReport = coordinator.unload(id)

    /** 热重载插件及依赖方子树. */
    @PostMapping("/plugins/{id}/reload")
    fun reload(@PathVariable id: String): PluginOperationReport = coordinator.reload(id)

    /** 卸载全部可卸载且已加载的插件. */
    @PostMapping("/plugins/unload")
    fun unloadAll(): PluginOperationReport = coordinator.unloadAll()

    /** 热重载全部可卸载且已加载的插件. */
    @PostMapping("/plugins/reload")
    fun reloadAll(): PluginOperationReport = coordinator.reloadAll()

    /** 校验并原子写入单个插件配置, 不广播也不替换当前快照. */
    @PutMapping("/config/plugins/{id}")
    fun writeConfig(
        @PathVariable id: String,
        request: HttpServletRequest,
    ): Map<String, Any> {
        val text = request.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        coordinator.writeConfig(id, text)
        return linkedMapOf("pluginId" to id, "written" to true)
    }

    /** 全量重载插件配置并仅向变化插件广播. */
    @PostMapping("/config/reload")
    fun reloadConfigs(): ConfigReloadReport = coordinator.reloadConfigs()

    /** 接受异步优雅关闭请求; 响应返回后再关闭 Spring 上下文. */
    @PostMapping("/shutdown")
    fun shutdown(): ResponseEntity<Map<String, String>> {
        shutdownService.requestShutdown()
        return ResponseEntity.accepted().body(linkOf("status" to "accepted"))
    }

    /** 当前 Bot 连接目录的一致只读快照. */
    @GetMapping("/bots")
    fun bots(): List<BotCatalogEntry> = botSystem.snapshot()

    /** forceResyncBot 的宿主审计历史(只读). */
    @GetMapping("/bots/audit")
    fun botAudit(): List<BotAuditView> = botSystem.auditLog().map {
        BotAuditView(
            occurredAt = it.occurredAt,
            action = it.action,
            botId = it.botId.toString(),
            reason = it.reason,
            connectionId = it.connectionId?.value,
            result = it.result,
        )
    }

    /** 单个 Bot 的目录投影. */
    @GetMapping("/bots/{botId}")
    fun bot(@PathVariable botId: String): BotCatalogEntry {
        val id = parseBotId(botId)
        return botSystem.get(id) ?: throw PluginOperationException(
            "BOT_NOT_FOUND",
            "Bot '$botId' has no current connection",
        )
    }

    /** 显式放弃逐条续传: 围栏旧连接并让下次快照以 RESYNC 重建状态. */
    @PostMapping("/bots/{botId}/force-resync")
    fun forceResync(
        @PathVariable botId: String,
        @RequestBody request: ForceResyncRequest,
    ): ForceResyncReport {
        val id = parseBotId(botId)
        if (request.reason.isBlank()) {
            throw PluginOperationException("INVALID_REQUEST", "reason must not be blank")
        }
        val accepted = botSystem.forceResyncBot(id, request.reason)
        return ForceResyncReport(botId, accepted, request.reason)
    }

    /** 当前宿主物化读模型的只读管理诊断视图(不含消息历史). */
    @GetMapping("/bots/{botId}/view")
    fun botView(@PathVariable botId: String): BotView {
        val id = parseBotId(botId)
        return botSystem.view(id) ?: throw PluginOperationException(
            "BOT_NOT_FOUND",
            "Bot '$botId' has no retained host view",
        )
    }

    /** 在保留读模型/水位的前提下重建某适配器插件的长期平台桥. */
    @PostMapping("/adapters/{pluginId}/restart")
    fun restartAdapter(@PathVariable pluginId: String): BridgeRestartReport =
        BridgeRestartReport(pluginId, adapterSupervisor.restart(pluginId))

    private fun linkOf(vararg pairs: Pair<String, String>): Map<String, String> =
        linkedMapOf(*pairs)

    private fun parseBotId(raw: String): BotId =
        try { BotId.parse(raw) } catch (error: IllegalArgumentException) {
            throw PluginOperationException("INVALID_REQUEST", "Invalid BotId: $raw")
        }
}
