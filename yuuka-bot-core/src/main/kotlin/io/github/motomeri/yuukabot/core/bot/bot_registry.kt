package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotInfo
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.MessageEvent
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID

/**
 * 一个在线或离线 Bot 的完整内部绑定.
 *
 * 公共 [BotInfo] 只暴露稳定元数据, 适配器引用留在 core 内, 供出站路由调用.
 *
 * @property info 宿主记录的 Bot 元数据快照.
 * @property adapter 注册该 Bot 的适配器实例.
 */
internal data class BotBinding(
    val info: BotInfo,
    val adapter: BotAdapter,
)

/**
 * 宿主 Bot 实例注册表.
 *
 * 以 BotId 为键维护 [BotBinding], 以 `(adapterPluginId, connectionId)` 判定注册身份.
 * 同一身份再次注册视为重连, 不同身份占用已有 BotId 时拒绝后来者; 注销只把 Bot 标记离线,
 * 保留记录直到适配器插件卸载时由未来的生命周期集成清理. 所有状态修改串行执行且不持有
 * 锁调用适配器或发布事件, 避免业务监听器重入造成死锁.
 *
 * @param eventBus 发布 Bot 上线与离线事件的同步事件总线.
 * @param clock 生成连接时间的时钟, 测试可注入可控时钟.
 */
internal class BotRegistry(
    private val eventBus: EventBus,
    private val clock: Clock = Clock.systemUTC(),
) {

    private val lock = Any()
    private val bindings = LinkedHashMap<BotId, BotBinding>()

    /**
     * 创建一次适配器连接, 但尚未启动适配器.
     *
     * @param adapterPluginId 拥有该连接的适配器插件 ID.
     * @param adapter 将被该连接启动并管理的适配器.
     * @param eventPublisher 连接发布入站事件的内部入口; 当前仅由测试或未来插件集成装配.
     * @return 携带唯一连接 ID 的宿主回调.
     * @throws IllegalArgumentException 插件 ID 为空或适配器平台不是合法命名空间时抛出.
     */
    fun openConnection(
        adapterPluginId: String,
        adapter: BotAdapter,
        eventPublisher: (MessageEvent) -> Unit,
    ): AdapterConnection {
        require(adapterPluginId.isNotBlank()) {
            "Adapter plugin ID must not be blank"
        }
        requireValidPlatform(adapter.platform)

        return AdapterConnection(
            registry = this,
            adapterPluginId = adapterPluginId,
            connectionId = UUID.randomUUID().toString(),
            adapter = adapter,
            eventPublisher = eventPublisher,
        )
    }

    /**
     * 通过连接注册 Bot, 或按同一身份刷新重连状态.
     *
     * @param connection 发起注册的连接.
     * @param botId 平台 Bot 标识.
     * @param displayName 面向用户的显示名.
     */
    fun registerBot(
        connection: AdapterConnection,
        botId: BotId,
        displayName: String,
    ) {
        if (connection.closed.get()) {
            logger.warn(
                "Rejected Bot registration from closed connection, botId={}, connectionId={}",
                botId,
                connection.connectionId,
            )
            return
        }

        val capabilities = try {
            connection.adapter.capabilities
        } catch (error: Exception) {
            logger.error(
                "Rejected Bot registration because adapter capabilities failed, botId={}, adapterPluginId={}, connectionId={}",
                botId,
                connection.adapterPluginId,
                connection.connectionId,
                error,
            )
            return
        }

        val outcome = synchronized(lock) {
            registerLocked(connection, botId, displayName, capabilities)
        }

        when (outcome) {
            is RegistrationOutcome.Accepted -> {
                logger.info(
                    "Bot {}: botId={}, displayName={}, adapterPluginId={}, connectionId={}, connectedAt={}",
                    if (outcome.reconnected) "reconnected" else "online",
                    botId,
                    outcome.info.displayName,
                    outcome.info.adapterPluginId,
                    outcome.info.connectionId,
                    outcome.info.connectedAt,
                )
                if (outcome.becameOnline) {
                    eventBus.publish(
                        BotOnlineEvent(botId = botId, occurredAt = outcome.info.connectedAt),
                    )
                }
            }

            is RegistrationOutcome.Rejected -> {
                if (outcome.conflict) {
                    logger.error(
                        "Rejected conflicting Bot registration, botId={}, rejectedAdapterPluginId={}, rejectedConnectionId={}, reason={}",
                        botId,
                        connection.adapterPluginId,
                        connection.connectionId,
                        outcome.reason,
                    )
                } else {
                    logger.warn(
                        "Rejected Bot registration, botId={}, adapterPluginId={}, connectionId={}, reason={}",
                        botId,
                        connection.adapterPluginId,
                        connection.connectionId,
                        outcome.reason,
                    )
                }
            }
        }
    }

    /**
     * 由注册身份匹配的连接注销一个 Bot.
     *
     * @param connection 发起注销的连接.
     * @param botId 要注销的 Bot 标识.
     */
    fun unregisterBot(connection: AdapterConnection, botId: BotId) {
        val result = synchronized(lock) {
            unregisterLocked(connection, botId)
        }

        result.warning?.let { warning ->
            logger.warn(
                "Ignored Bot unregistration, botId={}, adapterPluginId={}, connectionId={}, reason={}",
                botId,
                connection.adapterPluginId,
                connection.connectionId,
                warning,
            )
        }
        result.offlineEvent?.let { event ->
            logger.info(
                "Bot offline: botId={}, adapterPluginId={}, connectionId={}, occurredAt={}",
                event.botId,
                connection.adapterPluginId,
                connection.connectionId,
                event.occurredAt,
            )
            eventBus.publish(event)
        }
    }

    /**
     * 清理一个已经关闭的连接留下的在线状态并发布离线事件.
     *
     * 由 [AdapterConnection.close] 在首次关闭时调用; 离线记录本身仍保留.
     *
     * @param connection 已经标记为关闭的连接.
     */
    fun closeConnection(connection: AdapterConnection) {
        val offlineEvents = mutableListOf<BotOfflineEvent>()
        val occurredAt = clock.instant()

        synchronized(lock) {
            for ((botId, binding) in bindings.toList()) {
                if (!binding.belongsTo(connection) || !binding.info.online) {
                    continue
                }

                bindings[botId] = binding.copy(info = binding.info.copy(online = false))
                offlineEvents += BotOfflineEvent(
                    botId = botId,
                    reason = "connection closed",
                    occurredAt = occurredAt,
                )
            }
        }

        offlineEvents.forEach { event ->
            logger.info(
                "Bot offline: botId={}, adapterPluginId={}, connectionId={}, reason={}, occurredAt={}",
                event.botId,
                connection.adapterPluginId,
                connection.connectionId,
                event.reason,
                event.occurredAt,
            )
            eventBus.publish(event)
        }
    }

    /**
     * 按连接身份判断一个 Bot 是否归该连接所有.
     *
     * 离线但仍保留的记录仍属于原连接, 用于拒绝越权注销和发布; 是否在线由管线另行校验.
     *
     * @param botId Bot 标识.
     * @param adapterPluginId 发起操作的适配器插件 ID.
     * @param connectionId 发起操作的连接 ID.
     * @return 记录存在且身份完全匹配时为 true.
     */
    fun isOwnedBy(botId: BotId, adapterPluginId: String, connectionId: String): Boolean =
        synchronized(lock) {
            val binding = bindings[botId] ?: return@synchronized false
            binding.info.adapterPluginId == adapterPluginId &&
                binding.info.connectionId == connectionId
        }

    /**
     * 查询 Bot 的内部绑定, 包括离线记录.
     *
     * @param botId Bot 标识.
     * @return 绑定快照, 未注册时为 null.
     */
    fun binding(botId: BotId): BotBinding? =
        synchronized(lock) {
            bindings[botId]
        }

    /**
     * 查询当前在线 Bot 的内部绑定快照.
     *
     * @param platform 可选平台 ID, 为 null 时返回全部平台.
     * @return 按首次注册顺序排列的在线绑定列表.
     */
    fun onlineBindings(platform: String? = null): List<BotBinding> =
        synchronized(lock) {
            bindings.values.filter { binding ->
                binding.info.online &&
                    (platform == null || binding.info.platform == platform)
            }
        }

    /**
     * 查询当前在线 Bot 的公共信息快照.
     *
     * @param platform 可选平台 ID, 为 null 时返回全部平台.
     * @return 按首次注册顺序排列的在线 Bot 信息.
     */
    fun onlineBotInfos(platform: String? = null): List<BotInfo> =
        onlineBindings(platform).map { it.info }

    private fun registerLocked(
        connection: AdapterConnection,
        botId: BotId,
        displayName: String,
        capabilities: AdapterCapabilities,
    ): RegistrationOutcome {
        if (connection.closed.get()) {
            return RegistrationOutcome.Rejected("connection is closed")
        }
        if (botId.value.namespace != connection.adapter.platform) {
            return RegistrationOutcome.Rejected(
                "BotId namespace '${botId.value.namespace}' does not match adapter platform " +
                    "'${connection.adapter.platform}'",
            )
        }
        if (displayName.isBlank()) {
            return RegistrationOutcome.Rejected("displayName must not be blank")
        }

        val existing = bindings[botId]
        if (existing != null && !existing.belongsTo(connection)) {
            return RegistrationOutcome.Rejected(
                reason = "already registered by adapterPluginId='${existing.info.adapterPluginId}', " +
                    "connectionId='${existing.info.connectionId}'",
                conflict = true,
            )
        }

        val connectedAt = clock.instant()
        val capabilitiesSnapshot = capabilities.copy(
            supportedSegments = capabilities.supportedSegments.toSet(),
        )
        val info = BotInfo(
            botId = botId,
            displayName = displayName,
            online = true,
            adapterPluginId = connection.adapterPluginId,
            connectionId = connection.connectionId,
            capabilities = capabilitiesSnapshot,
            connectedAt = connectedAt,
        )
        bindings[botId] = BotBinding(info = info, adapter = connection.adapter)

        return RegistrationOutcome.Accepted(
            info = info,
            becameOnline = existing?.info?.online != true,
            reconnected = existing != null,
        )
    }

    private fun unregisterLocked(
        connection: AdapterConnection,
        botId: BotId,
    ): UnregisterOutcome {
        if (connection.closed.get()) {
            return UnregisterOutcome(warning = "connection is closed")
        }

        val existing = bindings[botId]
            ?: return UnregisterOutcome(warning = "BotId is not registered")
        if (!existing.belongsTo(connection)) {
            return UnregisterOutcome(warning = "BotId is owned by another connection")
        }
        if (!existing.info.online) {
            return UnregisterOutcome()
        }

        bindings[botId] = existing.copy(info = existing.info.copy(online = false))
        return UnregisterOutcome(
            offlineEvent = BotOfflineEvent(
                botId = botId,
                occurredAt = clock.instant(),
            ),
        )
    }

    private fun BotBinding.belongsTo(connection: AdapterConnection): Boolean =
        info.adapterPluginId == connection.adapterPluginId &&
            info.connectionId == connection.connectionId

    private sealed interface RegistrationOutcome {
        data class Accepted(
            val info: BotInfo,
            val becameOnline: Boolean,
            val reconnected: Boolean,
        ) : RegistrationOutcome

        data class Rejected(
            val reason: String,
            val conflict: Boolean = false,
        ) : RegistrationOutcome
    }

    private data class UnregisterOutcome(
        val offlineEvent: BotOfflineEvent? = null,
        val warning: String? = null,
    )

    private companion object {
        private val logger = LoggerFactory.getLogger(BotRegistry::class.java)

        private fun requireValidPlatform(platform: String) {
            val probe = runCatching {
                NamespacedIdentifier.parse("$platform:probe")
            }.getOrNull()
            require(probe != null && probe.namespace == platform) {
                "Invalid adapter platform: $platform"
            }
        }
    }
}
