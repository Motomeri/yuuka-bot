package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterRuntime
import io.github.motomeri.yuukabot.api.adapter.BotAttachment
import io.github.motomeri.yuukabot.api.adapter.BotAttachmentSpec
import io.github.motomeri.yuukabot.api.adapter.BotCapabilities
import io.github.motomeri.yuukabot.api.adapter.BotActionKind
import io.github.motomeri.yuukabot.api.adapter.DetachReason
import io.github.motomeri.yuukabot.api.adapter.HostIngress
import io.github.motomeri.yuukabot.api.adapter.InvalidationListeners
import io.github.motomeri.yuukabot.api.adapter.ObservationRejection
import io.github.motomeri.yuukabot.api.adapter.Admission
import io.github.motomeri.yuukabot.api.adapter.SnapshotMode
import io.github.motomeri.yuukabot.api.bot.ActionTicket
import io.github.motomeri.yuukabot.api.bot.BotActionCommand
import io.github.motomeri.yuukabot.api.bot.BotActionEndpoint
import io.github.motomeri.yuukabot.api.bot.BotActionError
import io.github.motomeri.yuukabot.api.bot.BotActionRequest
import io.github.motomeri.yuukabot.api.bot.BotActionResult
import io.github.motomeri.yuukabot.api.bot.BotActionValue
import io.github.motomeri.yuukabot.api.bot.BotCatalog
import io.github.motomeri.yuukabot.api.bot.BotCatalogEntry
import io.github.motomeri.yuukabot.api.bot.BotConnectionState
import io.github.motomeri.yuukabot.api.bot.BotHandle
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotMediaHandle
import io.github.motomeri.yuukabot.api.bot.BotOperations
import io.github.motomeri.yuukabot.api.bot.BotOutboundMessage
import io.github.motomeri.yuukabot.api.bot.BotOutboundSegment
import io.github.motomeri.yuukabot.api.bot.BotRouting
import io.github.motomeri.yuukabot.api.bot.BotSnapshot
import io.github.motomeri.yuukabot.api.bot.BotView
import io.github.motomeri.yuukabot.api.bot.BotViewQuery
import io.github.motomeri.yuukabot.api.bot.CommandId
import io.github.motomeri.yuukabot.api.bot.ConnectionId
import io.github.motomeri.yuukabot.api.bot.FriendAction
import io.github.motomeri.yuukabot.api.bot.GroupAction
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.GroupMemberView
import io.github.motomeri.yuukabot.api.bot.GroupRole
import io.github.motomeri.yuukabot.api.bot.HostInstanceId
import io.github.motomeri.yuukabot.api.bot.ImageUpload
import io.github.motomeri.yuukabot.api.bot.InstallationEpoch
import io.github.motomeri.yuukabot.api.bot.MuteState
import io.github.motomeri.yuukabot.api.bot.ResumeCursor
import io.github.motomeri.yuukabot.api.bot.RoutedSendResult
import io.github.motomeri.yuukabot.api.bot.StreamId
import io.github.motomeri.yuukabot.api.bot.UnboundOutboundMessage
import io.github.motomeri.yuukabot.api.bot.UnboundSegment
import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.BotObservedEnvelope
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.BotStateResynchronizedEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 宿主记录的一条 Bot 管理审计; 不含密钥或消息正文. */
data class BotAuditEntry(
    val occurredAt: Instant,
    val action: String,
    val botId: BotId,
    val reason: String,
    val connectionId: ConnectionId?,
    val result: String,
)

/**
 * v2 Bot 运行时核心.
 *
 * 同一个对象同时拥有挂接围栏、只读目录投影、物化读模型、每 Bot 串行通道、入站校验与动作账本.
 * 所有登记/接受判定都在该对象的锁与每个 Bot 的串行 lane 内完成; 监听器调用和适配器调用不持有锁.
 */
internal class BotSystem(
    private val eventBus: EventBus,
    private val clock: Clock = Clock.systemUTC(),
    private val random: Random = Random(),
    private val commandTimeout: Duration = Duration.ofSeconds(15),
    private val offlinePublish: (BotOfflineEvent) -> Unit = { eventBus.publish(it) },
    val hostInstanceId: HostInstanceId = HostInstanceId("host-" + UUID.randomUUID()),
) : BotCatalog, BotViewQuery, BotOperations, BotRouting, AutoCloseable {

    private val lock = Any()
    private val slots = LinkedHashMap<BotId, BotSlot>()
    private val pluginPlatforms = LinkedHashMap<String, String>()
    private val platformOwners = LinkedHashMap<String, String>()
    private val ledger = LinkedHashMap<ActionTicket, TicketRecord>()
    private val audit = ArrayList<BotAuditEntry>()
    private val closed = AtomicBoolean(false)
    private val laneOwner = ThreadLocal<BotId?>()

    private val instanceId: HostInstanceId get() = hostInstanceId

    private class BotSlot(val botId: BotId) {
        var current: BotAttachmentImpl? = null
        var view: BotView? = null
        var pendingViewInvalidation: Boolean = false
        var lastError: String? = null
        var ownerPluginId: String? = null
        var executor: ExecutorService? = null
        var closed: Boolean = false
        val pendingAdmissions = LinkedHashSet<CompletableFuture<Admission>>()

        fun lane(): ExecutorService {
            executor?.let { return it }
            val created = Executors.newSingleThreadExecutor { runnable ->
                Thread.ofVirtual().name("yuuka-bot-lane-${botId.value.id}", 0).unstarted(runnable)
            }
            executor = created
            return created
        }
    }

    internal class BotAttachmentImpl(
        val system: BotSystem,
        override val botId: BotId,
        val pluginId: String,
        override val installationEpoch: InstallationEpoch,
        override val streamId: StreamId,
        override val connectionId: ConnectionId,
        val actions: BotActionEndpoint,
        override val resumeHint: ResumeCursor?,
        val capabilities: BotCapabilities,
        val connectedAt: Instant,
    ) : BotAttachment {
        @Volatile var state: BotConnectionState = BotConnectionState.SYNCING
        @Volatile var invalidationReason: DetachReason? = null
        @Volatile var snapshotInstalled: Boolean = false
        @Volatile var eventsAccepted: Boolean = false
        private val listeners = InvalidationListeners { invalidationReason }

        fun fireInvalidation(reason: DetachReason) {
            listeners.fire(reason)
        }

        override fun installSnapshot(snapshot: BotSnapshot, mode: SnapshotMode): Admission =
            system.installSnapshot(this, snapshot, mode)

        override fun submit(observation: BotObservedEnvelope): Admission =
            system.submit(this, observation)

        override fun activate(): Admission = system.activate(this)
        override fun detach(reason: DetachReason) = system.detach(this, reason)
        override fun invalidation(): DetachReason? = invalidationReason
        override fun addInvalidationListener(listener: (DetachReason) -> Unit): AutoCloseable =
            listeners.add(listener)
    }

    private data class TicketRecord(
        val ticket: ActionTicket,
        val request: BotActionRequest,
        val fingerprint: String,
        @Volatile var result: BotActionResult? = null,
        @Volatile var terminal: Boolean = false,
        @Volatile var inFlight: Boolean = false,
    )

    internal inner class AdapterRuntimeImpl(
        private val pluginId: String,
        override val ingress: HostIngress,
    ) : AdapterRuntime {
        override val hostInstanceId: HostInstanceId get() = this@BotSystem.hostInstanceId
        override fun attachBot(spec: BotAttachmentSpec, actions: BotActionEndpoint): BotAttachment =
            attach(pluginId, spec, actions)
    }

    private inner class BotHandleImpl(
        override val botId: BotId,
        override val connectionId: ConnectionId,
        override val installationEpoch: InstallationEpoch,
        override val streamId: StreamId,
        val attachment: BotAttachmentImpl,
    ) : BotHandle {
        override fun send(target: MessageTarget, message: BotOutboundMessage): BotActionResult =
            newAction(this, BotActionRequest.SendMessage(target, message))

        override fun recall(target: MessageTarget, messageId: MessageId): BotActionResult =
            newAction(this, BotActionRequest.RecallMessage(target, messageId))

        override fun uploadImage(image: ImageUpload): BotActionResult =
            newAction(this, BotActionRequest.UploadImage(image))

        override fun group(action: GroupAction): BotActionResult =
            newAction(this, BotActionRequest.Group(action))

        override fun friend(action: FriendAction): BotActionResult =
            newAction(this, BotActionRequest.Friend(action))

        override fun retry(ticket: ActionTicket, request: BotActionRequest): BotActionResult =
            this@BotSystem.retry(this, ticket, request)

        override fun resolve(ticket: ActionTicket): BotActionResult? =
            this@BotSystem.resolve(this, ticket)
    }

    // ------------------------------------------------------------------ plugin/runtime lifecycle

    /** 由平台桥监督者在调用适配器 start 前登记; 一个平台同时只能有一个活动桥. */
    fun registerPlugin(pluginId: String, platform: String) {
        require(pluginId.isNotBlank()) { "pluginId must not be blank" }
        require(platform.matches(Regex("^[a-z][a-z0-9._-]{0,63}$"))) { "Invalid platform: $platform" }
        synchronized(lock) {
            val existing = platformOwners[platform]
            check(existing == null || existing == pluginId) {
                "Platform '$platform' already has an active adapter plugin: $existing"
            }
            platformOwners[platform] = pluginId
            pluginPlatforms[pluginId] = platform
        }
    }

    fun adapterRuntime(pluginId: String, ingress: HostIngress): AdapterRuntime =
        AdapterRuntimeImpl(pluginId, ingress)

    fun pluginPlatform(pluginId: String): String? = synchronized(lock) { pluginPlatforms[pluginId] }

    fun currentAttachments(pluginId: String): List<BotAttachmentImpl> = synchronized(lock) {
        slots.values.mapNotNull { slot -> slot.current?.takeIf { it.pluginId == pluginId } }
    }

    /** 围栏某插件的全部旧挂接; clearViews=false 保留读模型供桥重建/断线续传. */
    fun fencePlugin(pluginId: String, reason: DetachReason, clearViews: Boolean) {
        val toFire = ArrayList<BotAttachmentImpl>()
        val events = ArrayList<BotOfflineEvent>()
        val removedSlots = ArrayList<BotSlot>()
        synchronized(lock) {
            val iterator = slots.entries.iterator()
            while (iterator.hasNext()) {
                val slot = iterator.next().value
                if (slot.ownerPluginId != pluginId) continue
                val attachment = slot.current
                if (attachment != null) {
                    if (attachment.invalidationReason == null) attachment.invalidationReason = reason
                    if (attachment.state == BotConnectionState.ACTIVE) {
                        events += BotOfflineEvent(attachment.botId, attachment.connectionId, reason.name.lowercase(), clock.instant())
                    }
                    attachment.state = BotConnectionState.CLOSING
                    slot.current = null
                    toFire += attachment
                }
                if (clearViews) {
                    slot.view = null
                    slot.pendingViewInvalidation = false
                    slot.closed = true
                    slot.executor?.shutdownNow()
                    slot.executor = null
                    val pending = slot.pendingAdmissions.toList()
                    slot.pendingAdmissions.clear()
                    pending.forEach { it.complete(Admission.StaleConnection) }
                    iterator.remove()
                }
            }
            if (clearViews) {
                pluginPlatforms.remove(pluginId)
                platformOwners.entries.removeIf { it.value == pluginId }
            }
        }
        events.forEach(::publishOffline)
        toFire.forEach { it.fireInvalidation(it.invalidationReason ?: reason) }
        removedSlots.clear()
    }

    /** 插件卸载/释放: 围栏全部挂接并丢弃读模型与流身份. */
    fun releasePlugin(pluginId: String) {
        fencePlugin(pluginId, DetachReason.BOT_REVOKED, clearViews = true)
    }

    fun cancelPluginRegistration(pluginId: String) {
        synchronized(lock) {
            pluginPlatforms.remove(pluginId)
            platformOwners.entries.removeIf { it.value == pluginId }
        }
    }

    // ------------------------------------------------------------------ catalog / views

    override fun snapshot(): List<BotCatalogEntry> = synchronized(lock) {
        slots.values.mapNotNull { slot -> entryLocked(slot) }
    }

    override fun get(botId: BotId): BotCatalogEntry? = synchronized(lock) {
        slots[botId]?.let(::entryLocked)
    }

    private fun entryLocked(slot: BotSlot): BotCatalogEntry? {
        val attachment = slot.current ?: return null
        return BotCatalogEntry(
            botId = attachment.botId,
            adapterPluginId = attachment.pluginId,
            platform = attachment.botId.value.namespace,
            connectionId = attachment.connectionId,
            installationEpoch = attachment.installationEpoch,
            streamId = attachment.streamId,
            state = attachment.state,
            capabilities = attachment.capabilities.copy(supportedSegments = attachment.capabilities.supportedSegments.toSet(), actions = attachment.capabilities.actions.toSet()),
            connectedAt = attachment.connectedAt,
            lastError = slot.lastError,
        )
    }

    override fun view(botId: BotId): BotView? = synchronized(lock) { slots[botId]?.view }

    override fun bot(botId: BotId): BotHandle? = synchronized(lock) {
        val slot = slots[botId] ?: return@synchronized null
        val attachment = slot.current ?: return@synchronized null
        if (attachment.state != BotConnectionState.ACTIVE || attachment.invalidationReason != null) return@synchronized null
        BotHandleImpl(botId, attachment.connectionId, attachment.installationEpoch, attachment.streamId, attachment)
    }

    fun auditLog(): List<BotAuditEntry> = synchronized(lock) { audit.toList() }

    fun forceResyncBot(botId: BotId, reason: String): Boolean {
        require(reason.isNotBlank()) { "reason must not be blank" }
        val now = clock.instant()
        var attachment: BotAttachmentImpl? = null
        var wasActive = false
        val accepted: Boolean
        synchronized(lock) {
            val slot = slots[botId]
            if (slot == null || (slot.current == null && slot.view == null)) {
                audit += BotAuditEntry(now, "FORCE_RESYNC", botId, reason, slot?.current?.connectionId, "NOT_FOUND")
                return false
            }
            accepted = true
            attachment = slot.current
            val old = slot.current
            if (old != null) {
                wasActive = old.state == BotConnectionState.ACTIVE
                if (old.invalidationReason == null) old.invalidationReason = DetachReason.RESYNC_REQUIRED
                old.state = BotConnectionState.CLOSING
                slot.current = null
            }
            slot.pendingViewInvalidation = true
            slot.lastError = "force resync: $reason"
            audit += BotAuditEntry(now, "FORCE_RESYNC", botId, reason, old?.connectionId, "ACCEPTED")
            scheduleViewClearLocked(slot)
        }
        val old = attachment
        if (old != null) {
            if (wasActive) {
                publishOffline(BotOfflineEvent(botId, old.connectionId, DetachReason.RESYNC_REQUIRED.name.lowercase(), now))
            }
            old.fireInvalidation(DetachReason.RESYNC_REQUIRED)
        }
        return accepted
    }

    // ------------------------------------------------------------------ attachments & serial lane

    private fun attach(pluginId: String, spec: BotAttachmentSpec, actions: BotActionEndpoint): BotAttachmentImpl {
        check(!closed.get()) { "BotSystem is closed" }
        val platform = spec.botId.value.namespace
        var newAttachment: BotAttachmentImpl? = null
        var old: BotAttachmentImpl? = null
        var oldWasActive = false
        synchronized(lock) {
            val registeredPlatform = pluginPlatforms[pluginId]
                ?: throw IllegalStateException("Platform adapter plugin is not registered: $pluginId")
            check(registeredPlatform == platform) {
                "BotId namespace '${platform}' does not match adapter platform '$registeredPlatform'"
            }
            check(spec.botId.value.id.isNotBlank()) { "BotId must not be blank" }
            check(spec.installationEpoch.value.isNotBlank() && spec.streamId.value.isNotBlank()) {
                "installationEpoch and streamId must not be blank"
            }
            val slot = slots.getOrPut(spec.botId) { BotSlot(spec.botId) }
            check(!slot.closed) { "Bot slot is closed: ${spec.botId}" }
            slot.ownerPluginId = pluginId
            old = slot.current
            val prior = old
            if (prior != null) {
                oldWasActive = prior.state == BotConnectionState.ACTIVE
                if (prior.invalidationReason == null) prior.invalidationReason = DetachReason.SUPERSEDED
                prior.state = BotConnectionState.CLOSING
                slot.current = null
            }
            val existingView = slot.view
            val mismatchesView = existingView != null &&
                (existingView.installationEpoch != spec.installationEpoch || existingView.streamId != spec.streamId)
            if (mismatchesView) {
                slot.pendingViewInvalidation = true
                scheduleViewClearLocked(slot)
            }
            val hint = if (
                !slot.pendingViewInvalidation && existingView != null &&
                existingView.installationEpoch == spec.installationEpoch &&
                existingView.streamId == spec.streamId
            ) {
                ResumeCursor(existingView.installationEpoch, existingView.streamId, existingView.lastAcceptedSeq)
            } else {
                null
            }
            val capabilities = spec.capabilities.copy(
                supportedSegments = spec.capabilities.supportedSegments.toSet(),
                actions = spec.capabilities.actions.toSet(),
            )
            val created = BotAttachmentImpl(
                system = this,
                botId = spec.botId,
                pluginId = pluginId,
                installationEpoch = spec.installationEpoch,
                streamId = spec.streamId,
                connectionId = ConnectionId(UUID.randomUUID().toString()),
                actions = actions,
                resumeHint = hint,
                capabilities = capabilities,
                connectedAt = clock.instant(),
            )
            slot.current = created
            slot.lastError = null
            newAttachment = created
        }
        val prior = old
        if (prior != null) {
            if (oldWasActive) {
                publishOffline(BotOfflineEvent(spec.botId, prior.connectionId, DetachReason.SUPERSEDED.name.lowercase(), clock.instant()))
            }
            prior.fireInvalidation(DetachReason.SUPERSEDED)
        }
        return newAttachment!!
    }

    private fun scheduleViewClearLocked(slot: BotSlot) {
        val executor = try {
            slot.lane()
        } catch (error: RejectedExecutionException) {
            return
        }
        try {
            executor.execute {
                laneOwner.set(slot.botId)
                try {
                    synchronized(lock) {
                        if (slot.pendingViewInvalidation) {
                            slot.view = null
                            slot.pendingViewInvalidation = false
                        }
                    }
                } finally {
                    laneOwner.remove()
                }
            }
        } catch (_: RejectedExecutionException) {
            // 槽位已关闭.
        }
    }

    private fun laneCall(slot: BotSlot, block: () -> Admission): Admission {
        if (laneOwner.get() == slot.botId) return Admission.Busy
        val future = CompletableFuture<Admission>()
        val executor = try {
            synchronized(lock) {
                if (slot.closed) return Admission.StaleConnection
                slot.pendingAdmissions += future
                slot.lane()
            }
        } catch (_: RejectedExecutionException) {
            return Admission.StaleConnection
        }
        try {
            executor.execute {
                synchronized(lock) { slot.pendingAdmissions.remove(future) }
                laneOwner.set(slot.botId)
                try {
                    val result = block()
                    future.complete(result)
                } catch (error: Throwable) {
                    future.completeExceptionally(error)
                } finally {
                    laneOwner.remove()
                }
            }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) { slot.pendingAdmissions.remove(future) }
            return Admission.StaleConnection
        }
        return try {
            future.get()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Admission.Busy
        } catch (error: ExecutionException) {
            logger.error("Per-Bot inbound lane failed unexpectedly, botId={}", slot.botId, error.cause)
            Admission.Busy
        }
    }

    private fun staleResult(attachment: BotAttachmentImpl): Admission {
        val reason = attachment.invalidationReason
        return if (reason == DetachReason.RESYNC_REQUIRED) Admission.ResyncRequired else Admission.StaleConnection
    }

    private fun isCurrentLocked(attachment: BotAttachmentImpl): Boolean {
        val slot = slots[attachment.botId] ?: return false
        return slot.current === attachment && attachment.invalidationReason == null
    }

    private fun installSnapshot(attachment: BotAttachmentImpl, snapshot: BotSnapshot, mode: SnapshotMode): Admission {
        val slot = synchronized(lock) { slots[attachment.botId] } ?: return Admission.StaleConnection
        return laneCall(slot) {
            if (!isCurrentLocked(attachment)) return@laneCall staleResult(attachment)
            if (attachment.state == BotConnectionState.ACTIVE || attachment.snapshotInstalled || attachment.eventsAccepted) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.SNAPSHOT_NOT_ALLOWED)
            }
            if (snapshot.botId != attachment.botId) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.SNAPSHOT_INVALID)
            }
            val newView = try {
                BotStateMachine.snapshotToView(snapshot, attachment.installationEpoch, attachment.streamId)
            } catch (error: ObservationRejected) {
                return@laneCall Admission.InvalidObservation(error.reason)
            }
            var effectiveResync = mode == SnapshotMode.RESYNC
            synchronized(lock) {
                if (!isCurrentLocked(attachment)) return@laneCall staleResult(attachment)
                val prior = slots[attachment.botId]?.view
                if (
                    prior != null && prior.installationEpoch == attachment.installationEpoch &&
                    prior.streamId == attachment.streamId && snapshot.asOfSeq < prior.lastAcceptedSeq
                ) {
                    return@laneCall Admission.InvalidObservation(ObservationRejection.SNAPSHOT_INVALID)
                }
                if (prior != null) effectiveResync = true
                val s = slots.getValue(attachment.botId)
                s.view = newView
                s.pendingViewInvalidation = false
                s.lastError = null
                attachment.snapshotInstalled = true
                attachment.eventsAccepted = false
            }
            if (effectiveResync) {
                safePublish(BotStateResynchronizedEvent(attachment.botId, attachment.streamId, snapshot.asOfSeq, "RESYNC"))
            }
            Admission.Accepted
        }
    }

    private fun submit(attachment: BotAttachmentImpl, observation: BotObservedEnvelope): Admission {
        val slot = synchronized(lock) { slots[attachment.botId] } ?: return Admission.StaleConnection
        return laneCall(slot) {
            if (!isCurrentLocked(attachment)) return@laneCall staleResult(attachment)
            if (observation.observerBotId != attachment.botId) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.OBSERVER_MISMATCH)
            }
            if (observation.installationEpoch != attachment.installationEpoch) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.INSTALLATION_MISMATCH)
            }
            if (observation.streamId != attachment.streamId) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.STREAM_MISMATCH)
            }
            if (
                observation.seq <= 0 || observation.commitRev < 0 ||
                observation.logicalEventId.value.isBlank() || observation.deliveryId.value.isBlank()
            ) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.MALFORMED)
            }
            // 快照路径在 activate 前只允许安装/激活控制动作, 不提前把 S 之后的事件送给监听器.
            if (attachment.snapshotInstalled && attachment.state != BotConnectionState.ACTIVE) {
                return@laneCall Admission.InvalidObservation(ObservationRejection.NOT_READY)
            }
            synchronized(lock) {
                if (!isCurrentLocked(attachment)) return@laneCall staleResult(attachment)
                val s = slots.getValue(attachment.botId)
                val view = s.view
                if (
                    view == null || view.installationEpoch != attachment.installationEpoch ||
                    view.streamId != attachment.streamId
                ) {
                    return@laneCall Admission.InvalidObservation(ObservationRejection.NOT_READY)
                }
                val last = view.lastAcceptedSeq
                if (observation.seq <= last) return@laneCall Admission.AcceptedDuplicate
                if (observation.seq != last + 1) return@laneCall Admission.SequenceGap(last + 1, observation.seq)
                val updated = try {
                    BotStateMachine.apply(view, observation)
                } catch (error: ObservationRejected) {
                    return@laneCall Admission.InvalidObservation(error.reason)
                }
                s.view = updated
                s.lastError = null
                attachment.eventsAccepted = true
            }
            safePublish(observation)
            Admission.Accepted
        }
    }

    private fun activate(attachment: BotAttachmentImpl): Admission {
        val slot = synchronized(lock) { slots[attachment.botId] } ?: return Admission.StaleConnection
        return laneCall(slot) {
            var newlyActive = false
            synchronized(lock) {
                if (!isCurrentLocked(attachment)) return@laneCall staleResult(attachment)
                if (attachment.state == BotConnectionState.ACTIVE) return@laneCall Admission.Accepted
                val view = slots.getValue(attachment.botId).view
                if (
                    view == null || view.installationEpoch != attachment.installationEpoch ||
                    view.streamId != attachment.streamId
                ) {
                    return@laneCall Admission.InvalidObservation(ObservationRejection.NOT_READY)
                }
                if (!attachment.snapshotInstalled && attachment.resumeHint == null) {
                    return@laneCall Admission.InvalidObservation(ObservationRejection.NOT_READY)
                }
                attachment.state = BotConnectionState.ACTIVE
                newlyActive = true
            }
            if (newlyActive) safePublish(BotOnlineEvent(attachment.botId, attachment.connectionId, clock.instant()))
            Admission.Accepted
        }
    }

    private fun detach(attachment: BotAttachmentImpl, reason: DetachReason) {
        var offline: BotOfflineEvent? = null
        var shouldFire = false
        val actualReason: DetachReason
        synchronized(lock) {
            val slot = slots[attachment.botId]
            val priorReason = attachment.invalidationReason
            actualReason = priorReason ?: reason
            if (priorReason == null) {
                attachment.invalidationReason = reason
                shouldFire = true
            }
            if (slot != null && slot.current === attachment) {
                if (attachment.state == BotConnectionState.ACTIVE) {
                    offline = BotOfflineEvent(attachment.botId, attachment.connectionId, actualReason.name.lowercase(), clock.instant())
                }
                attachment.state = BotConnectionState.CLOSING
                slot.current = null
                if (actualReason == DetachReason.BOT_REVOKED || actualReason == DetachReason.ACCOUNT_REMOVED) {
                    slot.view = null
                    slot.pendingViewInvalidation = false
                } else if (actualReason == DetachReason.RESYNC_REQUIRED) {
                    slot.pendingViewInvalidation = true
                    scheduleViewClearLocked(slot)
                }
            }
        }
        offline?.let(::publishOffline)
        if (shouldFire) attachment.fireInvalidation(actualReason)
    }

    private fun publishOffline(event: BotOfflineEvent) {
        try {
            offlinePublish(event)
        } catch (error: Throwable) {
            logger.error("Failed to publish BotOfflineEvent for {}", event.botId, error)
        }
    }

    private fun safePublish(event: BotEvent) {
        try {
            eventBus.publish(event)
        } catch (error: Throwable) {
            logger.error("Event publication failed after inbound acceptance: typeId={}", event.typeId, error)
        }
    }

    // ------------------------------------------------------------------ actions

    private fun newTicket(botId: BotId, install: InstallationEpoch, stream: StreamId): ActionTicket =
        ActionTicket(instanceId, botId, install, stream, CommandId(UUID.randomUUID().toString()))

    private fun handleStillActiveLocked(handle: BotHandleImpl): Boolean {
        val slot = slots[handle.botId] ?: return false
        return slot.current === handle.attachment &&
            handle.connectionId == handle.attachment.connectionId &&
            handle.attachment.state == BotConnectionState.ACTIVE &&
            handle.attachment.invalidationReason == null
    }

    private fun newAction(handle: BotHandleImpl, request: BotActionRequest): BotActionResult {
        val ticket = newTicket(handle.botId, handle.installationEpoch, handle.streamId)
        val fingerprint = fingerprint(request)
        val record: TicketRecord
        synchronized(lock) {
            val created = TicketRecord(ticket, request, fingerprint)
            ledger[ticket] = created
            record = created
            if (!handleStillActiveLocked(handle)) {
                // 连接层拒绝不是平台终态: 同一流重连取得新句柄后仍可用原 ticket 继续重试.
                val unavailable = BotActionResult.Unavailable(ticket, BotActionError.BOT_NOT_ACTIVE, retryable = true, detail = "handle is not active")
                created.result = unavailable
                return unavailable
            }
            val unsupported = capabilityError(handle.attachment.capabilities, request)
            if (unsupported != null) {
                val rejected = BotActionResult.Rejected(ticket, BotActionError.VALIDATION_FAILED, unsupported)
                created.result = rejected
                created.terminal = true
                return rejected
            }
        }
        return executeRecord(handle.attachment, handle.connectionId, record, BotActionError.BOT_NOT_ACTIVE)
    }

    private fun executeRecord(
        attachment: BotAttachmentImpl,
        connectionId: ConnectionId,
        record: TicketRecord,
        mismatchError: BotActionError,
    ): BotActionResult {
        val ticket = record.ticket
        synchronized(lock) {
            if (record.terminal) {
                return record.result ?: BotActionResult.OutcomeUnknown(ticket, "terminal result is missing")
            }
            if (record.inFlight) {
                return BotActionResult.Unavailable(ticket, BotActionError.IN_PROGRESS, retryable = true, detail = "action is already in progress")
            }
            val slot = slots[ticket.botId]
            if (slot?.current !== attachment || attachment.connectionId != connectionId ||
                attachment.state != BotConnectionState.ACTIVE || attachment.invalidationReason != null
            ) {
                // 未知/不可用不得被连接层错误覆盖.
                val existing = record.result
                if (existing is BotActionResult.OutcomeUnknown) return existing
                val unavailable = BotActionResult.Unavailable(ticket, mismatchError, retryable = true, detail = "connection is not active")
                record.result = unavailable
                return unavailable
            }
            record.inFlight = true
        }
        val command = BotActionCommand(ticket, record.request, clock.instant().plus(commandTimeout))
        val raw = try {
            attachment.actions.execute(command)
        } catch (error: Throwable) {
            logger.warn("Bot action endpoint threw, treating outcome as unknown: botId={}, commandId={}", ticket.botId, ticket.commandId, error)
            BotActionResult.OutcomeUnknown(ticket, "action endpoint failure")
        }
        val normalized = if (raw.ticket == ticket) raw else BotActionResult.OutcomeUnknown(ticket, "endpoint returned a mismatched ticket")
        synchronized(lock) {
            record.inFlight = false
            val slot = slots[ticket.botId]
            val stillCurrent = slot?.current === attachment && attachment.connectionId == connectionId &&
                attachment.state == BotConnectionState.ACTIVE && attachment.invalidationReason == null
            if (stillCurrent) {
                record.result = normalized
                record.terminal = normalized is BotActionResult.Success || normalized is BotActionResult.Rejected
                return normalized
            }
            // 平台/适配器可能已经提交; 平台终态保留供同流新句柄 resolve/retry, 但原调用只看到未知.
            if (normalized is BotActionResult.Success || normalized is BotActionResult.Rejected) {
                record.result = normalized
                record.terminal = true
            } else if (record.result !is BotActionResult.OutcomeUnknown) {
                record.result = BotActionResult.OutcomeUnknown(ticket, "connection fenced while action was in flight")
            }
            return BotActionResult.OutcomeUnknown(ticket, "connection fenced while action was in flight")
        }
    }

    private fun retry(handle: BotHandleImpl, ticket: ActionTicket, request: BotActionRequest): BotActionResult {
        if (ticket.hostInstanceId != hostInstanceId) {
            return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
        }
        val fingerprint = fingerprint(request)
        val record: TicketRecord
        synchronized(lock) {
            val slot = slots[ticket.botId]
            val currentIdentity = slot?.current?.let { it.installationEpoch to it.streamId }
                ?: slot?.view?.let { it.installationEpoch to it.streamId }
            if (slot == null || currentIdentity == null ||
                currentIdentity != (ticket.installationEpoch to ticket.streamId)
            ) {
                return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
            }
            if (ticket.botId != handle.botId || ticket.installationEpoch != handle.installationEpoch ||
                ticket.streamId != handle.streamId
            ) {
                return BotActionResult.Rejected(ticket, BotActionError.IDEMPOTENCY_CONFLICT)
            }
            val existing = ledger[ticket] ?: return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
            if (existing.fingerprint != fingerprint) {
                return BotActionResult.Rejected(ticket, BotActionError.IDEMPOTENCY_CONFLICT)
            }
            record = existing
            if (existing.inFlight) {
                return BotActionResult.Unavailable(ticket, BotActionError.IN_PROGRESS, retryable = true, detail = "action is already in progress")
            }
            if (existing.terminal) {
                return existing.result ?: BotActionResult.OutcomeUnknown(ticket, "terminal result is missing")
            }
            if (!handleStillActiveLocked(handle)) {
                return BotActionResult.Unavailable(ticket, BotActionError.BOT_NOT_ACTIVE, retryable = true, detail = "obtain a current handle for this stream and retry")
            }
        }
        return executeRecord(handle.attachment, handle.connectionId, record, BotActionError.BOT_NOT_ACTIVE)
    }

    private fun resolve(handle: BotHandleImpl, ticket: ActionTicket): BotActionResult? {
        if (ticket.hostInstanceId != hostInstanceId) {
            return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
        }
        synchronized(lock) {
            val slot = slots[ticket.botId] ?: return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
            val identity = slot.current?.let { it.installationEpoch to it.streamId }
                ?: slot.view?.let { it.installationEpoch to it.streamId }
            if (identity == null || identity != (ticket.installationEpoch to ticket.streamId)) {
                return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
            }
            if (ticket.botId != handle.botId || ticket.installationEpoch != handle.installationEpoch ||
                ticket.streamId != handle.streamId
            ) {
                return BotActionResult.Rejected(ticket, BotActionError.IDEMPOTENCY_CONFLICT)
            }
            val record = ledger[ticket] ?: return BotActionResult.Rejected(ticket, BotActionError.TICKET_STALE)
            return record.result
        }
    }

    override fun sendAuto(target: MessageTarget, message: UnboundOutboundMessage): RoutedSendResult {
        val request = BotActionRequest.SendMessage(target, BotOutboundMessage.from(message))
        val selected: Pair<ActionTicket, BotHandleImpl>
        synchronized(lock) {
            if (closed.get()) return RoutedSendResult.NoCandidate(BotActionError.NO_CANDIDATE)
            val now = clock.instant()
            val candidates = slots.values.mapNotNull { slot ->
                val attachment = slot.current ?: return@mapNotNull null
                if (attachment.state != BotConnectionState.ACTIVE || attachment.invalidationReason != null) return@mapNotNull null
                if (!autoCandidateLocked(slot, attachment, target, message, now)) return@mapNotNull null
                BotHandleImpl(attachment.botId, attachment.connectionId, attachment.installationEpoch, attachment.streamId, attachment)
            }
            if (candidates.isEmpty()) return RoutedSendResult.NoCandidate(BotActionError.NO_CANDIDATE)
            val chosen = candidates[random.nextInt(candidates.size)]
            val ticket = newTicket(chosen.botId, chosen.installationEpoch, chosen.streamId)
            val record = TicketRecord(ticket, request, fingerprint(request))
            ledger[ticket] = record
            selected = ticket to chosen
        }
        val (ticket, handle) = selected
        // 真正下发前按原 connectionId 再核对一次; 失效也不重新抽签.
        var record: TicketRecord? = null
        var terminal: BotActionResult? = null
        synchronized(lock) {
            val existing = ledger[ticket]
            record = existing
            if (existing == null) {
                terminal = BotActionResult.Rejected(ticket, BotActionError.STALE_SESSION)
            } else if (!handleStillActiveLocked(handle)) {
                val rejected = BotActionResult.Rejected(ticket, BotActionError.STALE_SESSION)
                existing.result = rejected
                existing.terminal = true
                terminal = rejected
            }
        }
        val result = terminal ?: executeRecord(handle.attachment, handle.connectionId, record!!, BotActionError.STALE_SESSION)
        return RoutedSendResult.Selected(ticket, result)
    }

    private fun autoCandidateLocked(
        slot: BotSlot,
        attachment: BotAttachmentImpl,
        target: MessageTarget,
        message: UnboundOutboundMessage,
        now: Instant,
    ): Boolean {
        val platform = attachment.botId.value.namespace
        if (target.platform != platform) return false
        if (capabilityError(attachment.capabilities, BotActionRequest.SendMessage(target, BotOutboundMessage.from(message))) != null) return false
        val view = slot.view ?: return false
        if (view.installationEpoch != attachment.installationEpoch || view.streamId != attachment.streamId) return false
        when (target) {
            is MessageTarget.Group -> {
                val group = view.groups.firstOrNull { it.groupId == target.groupId } ?: return false
                val member = group.members.firstOrNull { it.userId.value == attachment.botId.value } ?: return false
                if (isMuted(member, now)) return false
                if (group.allMuted && member.role == GroupRole.MEMBER) return false
            }
            is MessageTarget.Private -> {
                if (target.userId.value == attachment.botId.value) return false
                if (view.friends.none { it.value == target.userId.value }) return false
            }
            is MessageTarget.Channel -> return false
        }
        return true
    }

    private fun isMuted(member: GroupMemberView, now: Instant): Boolean =
        when (val state = member.muteState) {
            MuteState.Unmuted -> false
            MuteState.Permanent -> true
            is MuteState.Until -> state.expiresAt.isAfter(now)
        }

    private fun capabilityError(capabilities: BotCapabilities, request: BotActionRequest): String? {
        val kind = when (request) {
            is BotActionRequest.SendMessage -> BotActionKind.SEND_MESSAGE
            is BotActionRequest.RecallMessage -> BotActionKind.RECALL_MESSAGE
            is BotActionRequest.UploadImage -> BotActionKind.UPLOAD_IMAGE
            is BotActionRequest.Group -> when (request.action) {
                is GroupAction.Create -> BotActionKind.CREATE_GROUP
                is GroupAction.Rename -> BotActionKind.RENAME_GROUP
                is GroupAction.SetAllMuted -> BotActionKind.SET_ALL_MUTED
                is GroupAction.InviteMember -> BotActionKind.INVITE_MEMBER
                is GroupAction.Leave -> BotActionKind.LEAVE_GROUP
                is GroupAction.KickMember -> BotActionKind.KICK_MEMBER
                is GroupAction.MuteMember -> BotActionKind.MUTE_MEMBER
                is GroupAction.UnmuteMember -> BotActionKind.UNMUTE_MEMBER
                is GroupAction.GrantAdmin -> BotActionKind.GRANT_ADMIN
                is GroupAction.RevokeAdmin -> BotActionKind.REVOKE_ADMIN
                is GroupAction.TransferOwnership -> BotActionKind.TRANSFER_OWNERSHIP
                is GroupAction.Dissolve -> BotActionKind.DISSOLVE_GROUP
            }
            is BotActionRequest.Friend -> when (request.action) {
                is FriendAction.SendRequest -> BotActionKind.SEND_FRIEND_REQUEST
                is FriendAction.AcceptRequest -> BotActionKind.ACCEPT_FRIEND_REQUEST
                is FriendAction.RejectRequest -> BotActionKind.REJECT_FRIEND_REQUEST
                is FriendAction.CancelRequest -> BotActionKind.CANCEL_FRIEND_REQUEST
                is FriendAction.Remove -> BotActionKind.REMOVE_FRIEND
            }
        }
        if (capabilities.actions.isNotEmpty() && kind !in capabilities.actions) return "Action $kind is not supported by the Bot"
        if (request is BotActionRequest.SendMessage) {
            val segments = request.message.segments
            if (capabilities.supportedSegments.isNotEmpty()) {
                val required = segments.mapNotNull { segment ->
                    when (segment) {
                        is BotOutboundSegment.Text -> CommonSegmentTypes.TEXT
                        is BotOutboundSegment.At -> CommonSegmentTypes.AT
                        is BotOutboundSegment.InlineImage, is BotOutboundSegment.BoundImage -> CommonSegmentTypes.IMAGE
                    }
                }.toSet()
                val missing = required - capabilities.supportedSegments
                if (missing.isNotEmpty()) return "Unsupported message segment(s): ${missing.joinToString()}"
            }
            capabilities.maxSegments?.let { if (segments.size > it) return "Message exceeds maxSegments" }
            val textLength = segments.filterIsInstance<BotOutboundSegment.Text>().sumOf { it.text.codePointCount(0, it.text.length) }
            capabilities.maxTextLength?.let { if (textLength > it) return "Message text exceeds maxTextLength" }
            val images = segments.filter { it is BotOutboundSegment.InlineImage || it is BotOutboundSegment.BoundImage }
            capabilities.maxImagesPerMessage?.let { if (images.size > it) return "Message exceeds maxImagesPerMessage" }
            val maxBytes = capabilities.maxImageBytes
            if (maxBytes != null) {
                segments.forEach { segment ->
                    if (segment is BotOutboundSegment.InlineImage && segment.bytes.size > maxBytes) return "Image exceeds maxImageBytes"
                }
            }
        }
        return null
    }

    private fun fingerprint(request: BotActionRequest): String {
        val text = buildString { appendRequest(this, request) }
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun appendRequest(out: StringBuilder, request: BotActionRequest) {
        when (request) {
            is BotActionRequest.SendMessage -> {
                out.field("sendMessage")
                appendTarget(out, request.target)
                out.field(request.message.segments.size.toString())
                request.message.segments.forEach { appendOutboundSegment(out, it) }
            }
            is BotActionRequest.RecallMessage -> {
                out.field("recallMessage")
                appendTarget(out, request.target)
                out.field(request.messageId.value.toString())
            }
            is BotActionRequest.UploadImage -> {
                out.field("uploadImage")
                out.field(request.image.fileName)
                out.field(request.image.mimeType)
                out.appendBytes(request.image.bytes)
            }
            is BotActionRequest.Group -> {
                out.field("group")
                when (val action = request.action) {
                    is GroupAction.Create -> { out.field("create"); out.field(action.name) }
                    is GroupAction.Rename -> { out.field("rename"); out.field(action.groupId.toString()); out.field(action.name) }
                    is GroupAction.SetAllMuted -> { out.field("setAllMuted"); out.field(action.groupId.toString()); out.field(action.muted.toString()) }
                    is GroupAction.InviteMember -> { out.field("inviteMember"); out.field(action.groupId.toString()); out.field(action.userId.toString()) }
                    is GroupAction.Leave -> { out.field("leave"); out.field(action.groupId.toString()) }
                    is GroupAction.KickMember -> { out.field("kickMember"); out.field(action.groupId.toString()); out.field(action.userId.toString()) }
                    is GroupAction.MuteMember -> { out.field("muteMember"); out.field(action.groupId.toString()); out.field(action.userId.toString()); out.field(action.until?.toString()); out.field(action.permanent.toString()) }
                    is GroupAction.UnmuteMember -> { out.field("unmuteMember"); out.field(action.groupId.toString()); out.field(action.userId.toString()) }
                    is GroupAction.GrantAdmin -> { out.field("grantAdmin"); out.field(action.groupId.toString()); out.field(action.userId.toString()) }
                    is GroupAction.RevokeAdmin -> { out.field("revokeAdmin"); out.field(action.groupId.toString()); out.field(action.userId.toString()) }
                    is GroupAction.TransferOwnership -> { out.field("transferOwnership"); out.field(action.groupId.toString()); out.field(action.newOwnerId.toString()) }
                    is GroupAction.Dissolve -> { out.field("dissolve"); out.field(action.groupId.toString()) }
                }
            }
            is BotActionRequest.Friend -> {
                out.field("friend")
                when (val action = request.action) {
                    is FriendAction.SendRequest -> { out.field("sendRequest"); out.field(action.toUserId.toString()); out.field(action.message) }
                    is FriendAction.AcceptRequest -> { out.field("acceptRequest"); out.field(action.requestId.toString()) }
                    is FriendAction.RejectRequest -> { out.field("rejectRequest"); out.field(action.requestId.toString()) }
                    is FriendAction.CancelRequest -> { out.field("cancelRequest"); out.field(action.requestId.toString()) }
                    is FriendAction.Remove -> { out.field("remove"); out.field(action.peerUserId.toString()) }
                }
            }
        }
    }

    private fun appendTarget(out: StringBuilder, target: MessageTarget) {
        when (target) {
            is MessageTarget.Group -> { out.field("group"); out.field(target.groupId.toString()) }
            is MessageTarget.Private -> { out.field("private"); out.field(target.userId.toString()) }
            is MessageTarget.Channel -> { out.field("channel"); out.field(target.channelId.toString()) }
        }
    }

    private fun appendOutboundSegment(out: StringBuilder, segment: BotOutboundSegment) {
        when (segment) {
            is BotOutboundSegment.Text -> { out.field("text"); out.field(segment.text) }
            is BotOutboundSegment.At -> { out.field("at"); out.field(segment.userId.toString()); out.field(segment.displayName) }
            is BotOutboundSegment.InlineImage -> { out.field("inlineImage"); out.field(segment.alt); out.appendBytes(segment.bytes) }
            is BotOutboundSegment.BoundImage -> { out.field("boundImage"); out.field(segment.handle.token); out.field(segment.alt) }
        }
    }

    private fun StringBuilder.field(value: String?): StringBuilder {
        if (value == null) append("null;") else append("str").append(value.length).append(':').append(value).append(';')
        return this
    }

    private fun StringBuilder.appendBytes(bytes: ByteArray): StringBuilder {
        append("bytes").append(bytes.size).append(':')
        bytes.forEach { append("%02x".format(it)) }
        append(';')
        return this
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toFire = ArrayList<BotAttachmentImpl>()
        val events = ArrayList<BotOfflineEvent>()
        val executors = ArrayList<ExecutorService>()
        synchronized(lock) {
            slots.values.forEach { slot ->
                slot.current?.let { attachment ->
                    if (attachment.invalidationReason == null) attachment.invalidationReason = DetachReason.HOST_SHUTDOWN
                    if (attachment.state == BotConnectionState.ACTIVE) {
                        events += BotOfflineEvent(attachment.botId, attachment.connectionId, "host_shutdown", clock.instant())
                    }
                    attachment.state = BotConnectionState.CLOSING
                    slot.current = null
                    toFire += attachment
                }
                slot.closed = true
                slot.executor?.let { executors += it }
                slot.executor = null
                val pending = slot.pendingAdmissions.toList()
                slot.pendingAdmissions.clear()
                pending.forEach { it.complete(Admission.StaleConnection) }
            }
        }
        events.forEach(::publishOffline)
        toFire.forEach { it.fireInvalidation(DetachReason.HOST_SHUTDOWN) }
        executors.forEach { it.shutdownNow() }
        executors.forEach {
            try {
                it.awaitTermination(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(BotSystem::class.java)
    }
}
