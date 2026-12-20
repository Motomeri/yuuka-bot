package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotInfo
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.MessageEvent
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
 * 连接关闭时原子移除该连接的绑定, 但保留 BotId 对适配器插件 ID 的租约, 使同一插件的新连接
 * 可以接管而其它插件仍不能抢占. [releasePlugin] 在插件卸载时清除租约. 所有状态修改串行
 * 执行; 事件只入队, 由独立单一后台 drainer 按序发布, 慢/阻塞监听器不会拖住关闭或租约回收.
 *
 * @param eventBus 发布 Bot 上线与离线事件的事件总线.
 * @param clock 生成连接时间的时钟, 测试可注入可控时钟.
 * @param eventErrorHandler Error 级发布失败的传播入口; 默认从 drainer 任务抛出.
 */
internal class BotRegistry(
    private val eventBus: EventBus,
    private val clock: Clock = Clock.systemUTC(),
    private val eventErrorHandler: (Throwable) -> Unit = { throw it },
    private val closeTimeout: java.time.Duration = java.time.Duration.ofSeconds(5),
) : AutoCloseable {

    private val lock = Any()
    private val bindings = LinkedHashMap<BotId, BotBinding>()
    private val pluginLeases = LinkedHashMap<BotId, String>()
    private val activeConnections = LinkedHashSet<AdapterConnection>()
    private data class PendingBotEvent(val sequence: Long, val event: BotEvent)
    private val pendingEvents = ArrayDeque<PendingBotEvent>()
    private var nextEventSequence = 0L
    private var completedEventSequence = 0L
    private var failedEventSequence = 0L
    private val drainScheduled = AtomicBoolean(false)
    @Volatile private var drainActive = false
    private val eventExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread.ofPlatform().daemon(true).name("yuuka-bot-event-drainer").unstarted(runnable)
    }

    /**
     * 创建一次适配器连接, 但尚未启动适配器.
     *
     * @param adapterPluginId 拥有该连接的适配器插件 ID.
     * @param adapter 将被该连接启动并管理的适配器.
     * @param eventPublisher 连接发布入站事件的内部入口; 生产装配由受信连接工厂提供.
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

        val connection = AdapterConnection(
            registry = this,
            adapterPluginId = adapterPluginId,
            connectionId = UUID.randomUUID().toString(),
            adapter = adapter,
            eventPublisher = eventPublisher,
        )
        synchronized(lock) {
            activeConnections += connection
        }
        return connection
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
            val result = registerLocked(connection, botId, displayName, capabilities)
            if (result is RegistrationOutcome.Accepted && result.becameOnline) {
                enqueueEventLocked(BotOnlineEvent(botId = botId, occurredAt = result.info.connectedAt))
            }
            result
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
            val outcome = unregisterLocked(connection, botId)
            outcome.offlineEvent?.let(::enqueueEventLocked)
            outcome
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
        }
    }

    /**
     * 终止连接租约: 移除该连接的全部绑定并为其在线 Bot 发布离线事件.
     *
     * 由 [AdapterConnection.close] 在首次关闭时调用. 绑定移除后, 同一 `adapterPluginId`
     * 的新连接可以立即注册相同 BotId; 其它插件仍受 BotId 的插件租约限制. 已关闭连接
     * 不能再次注册或发布.
     *
     * @param connection 已经标记为关闭的连接.
     */
    fun closeConnection(connection: AdapterConnection) {
        val offlineEvents = mutableListOf<BotOfflineEvent>()
        val occurredAt = clock.instant()

        synchronized(lock) {
            activeConnections.remove(connection)
            val iterator = bindings.entries.iterator()
            while (iterator.hasNext()) {
                val (botId, binding) = iterator.next()
                if (!binding.belongsTo(connection)) {
                    continue
                }
                if (binding.info.online) {
                    offlineEvents += BotOfflineEvent(
                        botId = botId,
                        reason = "connection closed",
                        occurredAt = occurredAt,
                    )
                }
                iterator.remove()
            }
            offlineEvents.forEach(::enqueueEventLocked)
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
        }
    }

    /**
     * 唤醒独立单一后台 drainer; 状态变更方不等待同步监听器返回.
     *
     * drainScheduled 在任务开始前复位, Error 杀死任务后下一次入队可重新启动 drainer.
     */
    private fun scheduleDrain() {
        if (!drainScheduled.compareAndSet(false, true)) return
        try {
            synchronized(lock) { drainActive = true }
            eventExecutor.execute {
                drainScheduled.set(false)
                try {
                    while (true) {
                        val pending = synchronized(lock) { pendingEvents.removeFirstOrNull() } ?: break
                        val event = pending.event
                        try {
                            eventBus.publish(event)
                            synchronized(lock) {
                                completedEventSequence = maxOf(completedEventSequence, pending.sequence)
                            }
                        } catch (error: Exception) {
                            if (error is InterruptedException) Thread.currentThread().interrupt()
                            synchronized(lock) {
                                failedEventSequence = maxOf(failedEventSequence, pending.sequence)
                                completedEventSequence = maxOf(completedEventSequence, pending.sequence)
                            }
                            logger.error("Failed to publish Bot registry event: type={}", event.typeId, error)
                        } catch (error: Throwable) {
                            synchronized(lock) {
                                failedEventSequence = maxOf(failedEventSequence, pending.sequence)
                                completedEventSequence = maxOf(completedEventSequence, pending.sequence)
                            }
                            try {
                                eventErrorHandler(error)
                            } catch (propagated: Throwable) {
                                throw propagated
                            }
                        }
                    }
                } finally {
                    val reschedule = synchronized(lock) {
                        drainActive = false
                        pendingEvents.isNotEmpty()
                    }
                    if (reschedule) scheduleDrain()
                }
            }
        } catch (error: Throwable) {
            drainScheduled.set(false)
            drainActive = false
            throw error
        }
    }

    /** 测试/停机辅助: 等待此前入队的事件发布任务结束, 不等待未入队的后续事件. */
    internal fun awaitEventDelivery(timeout: java.time.Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        val target = synchronized(lock) { nextEventSequence }
        while (System.nanoTime() < deadline) {
            val idle = synchronized(lock) { pendingEvents.isEmpty() && !drainActive }
            if (idle) return synchronized(lock) { failedEventSequence == 0L || failedEventSequence < target }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2))
        }
        return false
    }

    private fun enqueueEventLocked(event: BotEvent) {
        val sequence = ++nextEventSequence
        pendingEvents.addLast(PendingBotEvent(sequence, event))
        scheduleDrain()
    }

    /** Spring destroy: 不受历史失败短路, 有界等待当前入队事件排空后关闭 daemon executor. */
    override fun close() {
        val drained = awaitEventDelivery(closeTimeout)
        if (!drained) {
            logger.warn("Bot event drainer did not drain within {} before shutdown", closeTimeout)
        }
        eventExecutor.shutdownNow()
        try {
            eventExecutor.awaitTermination(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * 回收一个适配器插件持有的全部连接与 BotId 租约.
     *
     * 由未来的插件生命周期在卸载时调用: 关闭仍活动的连接, 为在线 Bot 发布离线事件, 再清除
     * BotId 的插件租约. 关闭后旧连接保持终止状态; 租约清除后其它插件才可注册同平台 BotId.
     *
     * @param adapterPluginId 已被宿主确认卸载的适配器插件 ID.
     * @return 本次清除的 BotId 租约数量.
     */
    fun releasePlugin(adapterPluginId: String): Int {
        require(adapterPluginId.isNotBlank()) {
            "Adapter plugin ID must not be blank"
        }

        val ownedConnections = synchronized(lock) {
            activeConnections.filter { it.adapterPluginId == adapterPluginId }
        }
        ownedConnections.forEach { connection -> connection.close() }

        val releasedLeases = synchronized(lock) {
            val count = pluginLeases.values.count { it == adapterPluginId }
            val iterator = pluginLeases.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value == adapterPluginId) {
                    iterator.remove()
                }
            }
            count
        }
        logger.info(
            "Released Bot leases for adapter plugin: adapterPluginId={}, releasedLeases={}",
            adapterPluginId,
            releasedLeases,
        )
        return releasedLeases
    }

    /**
     * 按连接身份判断一个 Bot 是否归该连接所有.
     *
     * 仍在活动连接中的离线记录属于原连接, 用于拒绝越权注销和发布; 是否在线由管线另行校验.
     * 连接关闭后绑定被移除, 此查询返回 false.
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
     * 查询 Bot 的内部绑定, 包括活动连接上的离线记录; 已关闭连接的绑定已被移除.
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
        if (existing == null) {
            val leasedPluginId = pluginLeases[botId]
            if (leasedPluginId != null && leasedPluginId != connection.adapterPluginId) {
                return RegistrationOutcome.Rejected(
                    reason = "BotId is reserved by adapterPluginId='$leasedPluginId'",
                    conflict = true,
                )
            }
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
        pluginLeases[botId] = connection.adapterPluginId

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
