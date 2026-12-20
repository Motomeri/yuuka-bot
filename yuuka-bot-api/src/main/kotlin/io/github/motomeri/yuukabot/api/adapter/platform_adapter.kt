package io.github.motomeri.yuukabot.api.adapter

import io.github.motomeri.yuukabot.api.bot.BotActionEndpoint
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotSnapshot
import io.github.motomeri.yuukabot.api.bot.ConnectionId
import io.github.motomeri.yuukabot.api.bot.HostInstanceId
import io.github.motomeri.yuukabot.api.bot.InstallationEpoch
import io.github.motomeri.yuukabot.api.bot.ResumeCursor
import io.github.motomeri.yuukabot.api.bot.StreamId
import io.github.motomeri.yuukabot.api.event.BotObservedEnvelope
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v2 长期平台桥.
 *
 * 一个实例负责一个平台的全部 Bot 连接; 单个 Bot 只通过 [AdapterRuntime.attachBot] 动态挂接.
 * 适配器不得自行创建裸线程、未登记的监听端口或长期执行器; 应使用注入的插件调度器和
 * [AdapterRuntime.ingress] 受管入站设施.
 */
interface PlatformAdapter : AutoCloseable {
    val platform: String
    fun start(runtime: AdapterRuntime)
    override fun close()
}

/** 不可卸载适配器插件提供的平台桥工厂. */
fun interface PlatformAdapterProvider {
    fun create(): PlatformAdapter
}

/** 宿主为单个适配器插件提供的受信运行时. */
interface AdapterRuntime {
    val hostInstanceId: HostInstanceId
    val ingress: HostIngress

    /**
     * 为一个已通过平台鉴权的 Bot 创建宿主连接.
     *
     * 宿主生成新的 connectionId; 同 Bot 的新挂接会立即围栏旧连接. 返回对象的
     * [BotAttachment.resumeHint] 仅在宿主仍保留完全相同的 (installationEpoch, streamId)
     * 视图时非空.
     */
    fun attachBot(spec: BotAttachmentSpec, actions: BotActionEndpoint): BotAttachment
}

/** 挂接时声明的 Bot 身份、观察流与能力. */
data class BotAttachmentSpec(
    val botId: BotId,
    val installationEpoch: InstallationEpoch,
    val streamId: StreamId,
    val capabilities: BotCapabilities = BotCapabilities(),
    val displayName: String? = null,
)

/** 宿主对某个 Bot 连接的受围栏句柄. 所有方法均可在任意线程调用. */
interface BotAttachment {
    val connectionId: ConnectionId
    val resumeHint: ResumeCursor?
    val installationEpoch: InstallationEpoch
    val streamId: StreamId
    val botId: BotId

    fun installSnapshot(snapshot: BotSnapshot, mode: SnapshotMode): Admission
    fun submit(observation: BotObservedEnvelope): Admission
    fun activate(): Admission
    fun detach(reason: DetachReason)

    /**
     * 当前围栏失效原因; 未被顶替/撤销/要求重同步时为 null.
     * 新挂接替换旧连接后, 旧 attachment 会立即返回 SUPERSEDED.
     */
    fun invalidation(): DetachReason?

    /** 注册一次性的围栏失效通知; 已失效时立即同步回调. 返回的句柄用于取消监听. */
    fun addInvalidationListener(listener: (DetachReason) -> Unit): AutoCloseable
}

enum class SnapshotMode { INITIAL, RESYNC }

/** 宿主对快照安装、事件提交、激活请求的稳定结论. */
sealed interface Admission {
    data object Accepted : Admission
    data object AcceptedDuplicate : Admission
    data object Busy : Admission
    data object InProgress : Admission
    data class SequenceGap(val expectedSeq: Long, val actualSeq: Long) : Admission
    data object ResyncRequired : Admission
    data object StaleConnection : Admission
    data class InvalidObservation(val reason: ObservationRejection) : Admission
}

/** 永久性校验失败的原因码; 流应停在毒事件处并等待显式重同步. */
enum class ObservationRejection {
    MALFORMED,
    OBSERVER_MISMATCH,
    STREAM_MISMATCH,
    INSTALLATION_MISMATCH,
    INVALID_SEQUENCE,
    SNAPSHOT_NOT_ALLOWED,
    SNAPSHOT_INVALID,
    VISIBILITY_VIOLATION,
    INVALID_TRANSITION,
    NOT_READY,
}

/** 连接解除原因; 也是 BotOfflineEvent 的稳定原因类别. */
enum class DetachReason {
    NORMAL,
    SUPERSEDED,
    BRIDGE_CLOSED,
    BOT_REVOKED,
    ACCOUNT_REMOVED,
    HOST_SHUTDOWN,
    RESYNC_REQUIRED,
    PROTOCOL_ERROR,
    UNHEALTHY,
}

/** 供适配器监听的围栏失效集合; 线程安全且不会漏掉与 fire 并发的登记. */
class InvalidationListeners(private val reasonProvider: () -> DetachReason?) {
    private val lock = Any()
    private val listeners = LinkedHashMap<Any, (DetachReason) -> Unit>()

    fun add(listener: (DetachReason) -> Unit): AutoCloseable {
        val key = Any()
        val immediate = synchronized(lock) {
            val reason = reasonProvider()
            if (reason != null) {
                reason
            } else {
                listeners[key] = listener
                null
            }
        }
        if (immediate != null) {
            runCatching { listener(immediate) }
            return AutoCloseable { }
        }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) synchronized(lock) { listeners.remove(key) }
        }
    }

    fun fire(reason: DetachReason) {
        val snapshot = synchronized(lock) {
            listeners.values.toList().also { listeners.clear() }
        }
        snapshot.forEach { listener -> runCatching { listener(reason) } }
    }
}
