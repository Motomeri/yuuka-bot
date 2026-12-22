package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Instant
import java.util.Arrays

/** 宿主本次进程启动的不可伪造标识. */
@JvmInline value class HostInstanceId(val value: String) { override fun toString() = value }
@JvmInline value class ConnectionId(val value: String) { override fun toString() = value }
@JvmInline value class InstallationEpoch(val value: String) { override fun toString() = value }
@JvmInline value class StreamId(val value: String) { override fun toString() = value }
@JvmInline value class CommandId(val value: String) { override fun toString() = value }
@JvmInline value class LogicalEventId(val value: String) { override fun toString() = value }
@JvmInline value class DeliveryId(val value: String) { override fun toString() = value }
@JvmInline value class BotMediaHandle(val token: String) { override fun toString() = token }

data class FriendRequestId(val value: String) { override fun toString() = value }

data class ResumeCursor(
    val installationEpoch: InstallationEpoch,
    val streamId: StreamId,
    val lastAcceptedSeq: Long,
)

data class ActionTicket(
    val hostInstanceId: HostInstanceId,
    val botId: BotId,
    val installationEpoch: InstallationEpoch,
    val streamId: StreamId,
    val commandId: CommandId,
)

enum class BotActionError {
    NO_CANDIDATE,
    NOT_AUTHORIZED,
    NOT_MEMBER,
    NOT_FRIEND,
    MUTED,
    ALL_MUTED,
    NOT_FOUND,
    INVALID_STATE,
    VALIDATION_FAILED,
    CONFLICT,
    LIMIT_EXCEEDED,
    IDEMPOTENCY_CONFLICT,
    IDEMPOTENCY_EXPIRED,
    STALE_SESSION,
    BOT_NOT_ACTIVE,
    BOT_NOT_READY,
    IN_PROGRESS,
    STORAGE_FULL,
    PROTOCOL_ERROR,
    TICKET_STALE,
    OUTCOME_UNKNOWN,
}

sealed interface BotActionValue {
    data class MessageSent(val messageId: MessageId?, val conversationSeq: Long) : BotActionValue
    data class Recalled(val messageId: MessageId?) : BotActionValue
    data class ImageUploaded(val media: BotMediaHandle) : BotActionValue
    data class GroupCreated(val groupId: GroupId) : BotActionValue
    data class GroupChanged(val groupId: GroupId) : BotActionValue
    data class FriendRequestCreated(val requestId: FriendRequestId) : BotActionValue
    data class FriendRequestResolved(val requestId: FriendRequestId) : BotActionValue
    data class FriendshipChanged(val peerUserId: UserId) : BotActionValue
    data object Empty : BotActionValue
}

sealed interface BotActionResult {
    val ticket: ActionTicket

    data class Success(
        override val ticket: ActionTicket,
        val value: BotActionValue,
        val commitRev: Long,
    ) : BotActionResult

    data class Rejected(
        override val ticket: ActionTicket,
        val code: BotActionError,
        val detail: String? = null,
    ) : BotActionResult

    data class Unavailable(
        override val ticket: ActionTicket,
        val code: BotActionError,
        val retryable: Boolean = true,
        val detail: String? = null,
    ) : BotActionResult

    data class OutcomeUnknown(
        override val ticket: ActionTicket,
        val detail: String? = null,
    ) : BotActionResult
}

class ImageUpload(
    val bytes: ByteArray,
    val fileName: String? = null,
    val mimeType: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ImageUpload && bytes.contentEquals(other.bytes) &&
            fileName == other.fileName && mimeType == other.mimeType
    override fun hashCode(): Int = 31 * (31 * bytes.contentHashCode() + (fileName?.hashCode() ?: 0)) + (mimeType?.hashCode() ?: 0)
}

sealed interface UnboundSegment {
    data class Text(val text: String) : UnboundSegment
    data class At(val userId: UserId, val displayName: String? = null) : UnboundSegment
    class InlineImage(val bytes: ByteArray, val alt: String? = null) : UnboundSegment {
        override fun equals(other: Any?): Boolean =
            this === other || other is InlineImage && bytes.contentEquals(other.bytes) && alt == other.alt
        override fun hashCode(): Int = 31 * bytes.contentHashCode() + (alt?.hashCode() ?: 0)
    }
}

sealed interface BotOutboundSegment {
    data class Text(val text: String) : BotOutboundSegment
    data class At(val userId: UserId, val displayName: String? = null) : BotOutboundSegment
    class InlineImage(val bytes: ByteArray, val alt: String? = null) : BotOutboundSegment {
        override fun equals(other: Any?): Boolean =
            this === other || other is InlineImage && bytes.contentEquals(other.bytes) && alt == other.alt
        override fun hashCode(): Int = 31 * bytes.contentHashCode() + (alt?.hashCode() ?: 0)
    }
    data class BoundImage(val handle: BotMediaHandle, val alt: String? = null) : BotOutboundSegment
}

/** 未绑定到任何具体 Bot 或流的出站消息; 仅用于 [BotRouting.sendAuto]. */
class UnboundOutboundMessage(segments: List<UnboundSegment>) {
    val segments: List<UnboundSegment> = java.util.Collections.unmodifiableList(ArrayList(segments))
    init {
        require(this.segments.isNotEmpty()) { "UnboundOutboundMessage requires at least one segment" }
    }
    operator fun component1(): List<UnboundSegment> = segments
    override fun equals(other: Any?): Boolean = this === other || other is UnboundOutboundMessage && segments == other.segments
    override fun hashCode(): Int = segments.hashCode()
    override fun toString(): String = "UnboundOutboundMessage(segments=$segments)"

    companion object {
        fun text(text: String): UnboundOutboundMessage = UnboundOutboundMessage(listOf(UnboundSegment.Text(text)))
        fun of(vararg segments: UnboundSegment): UnboundOutboundMessage = UnboundOutboundMessage(segments.toList())
    }
}

/** 显式 Bot 发送可含本 Bot 已暂存的媒体句柄. */
class BotOutboundMessage private constructor(val segments: List<BotOutboundSegment>) {
    init {
        require(segments.isNotEmpty()) { "BotOutboundMessage requires at least one segment" }
    }
    operator fun component1(): List<BotOutboundSegment> = segments
    override fun equals(other: Any?): Boolean = this === other || other is BotOutboundMessage && segments == other.segments
    override fun hashCode(): Int = segments.hashCode()
    override fun toString(): String = "BotOutboundMessage(segments=$segments)"

    companion object {
        fun of(segments: List<BotOutboundSegment>): BotOutboundMessage {
            val copy = java.util.Collections.unmodifiableList(ArrayList(segments))
            return BotOutboundMessage(copy)
        }
        fun text(text: String): BotOutboundMessage = of(listOf(BotOutboundSegment.Text(text)))
        fun of(vararg segments: BotOutboundSegment): BotOutboundMessage = of(segments.toList())
        fun from(message: UnboundOutboundMessage): BotOutboundMessage = of(message.segments.map { segment ->
            when (segment) {
                is UnboundSegment.Text -> BotOutboundSegment.Text(segment.text)
                is UnboundSegment.At -> BotOutboundSegment.At(segment.userId, segment.displayName)
                is UnboundSegment.InlineImage -> BotOutboundSegment.InlineImage(segment.bytes, segment.alt)
            }
        })
    }
}

sealed interface GroupAction {
    data class Create(val name: String) : GroupAction
    data class Rename(val groupId: GroupId, val name: String) : GroupAction
    data class SetAllMuted(val groupId: GroupId, val muted: Boolean) : GroupAction
    data class InviteMember(val groupId: GroupId, val userId: UserId) : GroupAction
    data class Leave(val groupId: GroupId) : GroupAction
    data class KickMember(val groupId: GroupId, val userId: UserId) : GroupAction
    data class MuteMember(
        val groupId: GroupId,
        val userId: UserId,
        val until: Instant? = null,
        val permanent: Boolean = false,
    ) : GroupAction {
        init { require((until != null) xor permanent) { "mute requires exactly one of until or permanent" } }
    }
    data class UnmuteMember(val groupId: GroupId, val userId: UserId) : GroupAction
    data class GrantAdmin(val groupId: GroupId, val userId: UserId) : GroupAction
    data class RevokeAdmin(val groupId: GroupId, val userId: UserId) : GroupAction
    data class TransferOwnership(val groupId: GroupId, val newOwnerId: UserId) : GroupAction
    data class Dissolve(val groupId: GroupId) : GroupAction
}

sealed interface FriendAction {
    data class SendRequest(val toUserId: UserId, val message: String? = null) : FriendAction
    data class AcceptRequest(val requestId: FriendRequestId) : FriendAction
    data class RejectRequest(val requestId: FriendRequestId) : FriendAction
    data class CancelRequest(val requestId: FriendRequestId) : FriendAction
    data class Remove(val peerUserId: UserId) : FriendAction
}

sealed interface BotActionRequest {
    data class SendMessage(val target: MessageTarget, val message: BotOutboundMessage) : BotActionRequest
    data class RecallMessage(val target: MessageTarget, val messageId: MessageId) : BotActionRequest
    data class UploadImage(val image: ImageUpload) : BotActionRequest
    data class Group(val action: GroupAction) : BotActionRequest
    data class Friend(val action: FriendAction) : BotActionRequest
}

data class BotActionCommand(
    val ticket: ActionTicket,
    val request: BotActionRequest,
    val deadline: Instant,
)

/** 由适配器实现: 将宿主的类型化动作送到指定平台的当前 Bot 流并映射结果. */
interface BotActionEndpoint {
    fun execute(command: BotActionCommand): BotActionResult
}

interface BotOperations {
    /** 仅返回目录中当前连接已 ACTIVE 的该 Bot; 其它状态返回 null. */
    fun bot(botId: BotId): BotHandle?
}

interface BotHandle {
    val botId: BotId
    val connectionId: ConnectionId
    val installationEpoch: InstallationEpoch
    val streamId: StreamId
    fun send(target: MessageTarget, message: BotOutboundMessage): BotActionResult
    fun recall(target: MessageTarget, messageId: MessageId): BotActionResult
    fun uploadImage(image: ImageUpload): BotActionResult
    fun group(action: GroupAction): BotActionResult
    fun friend(action: FriendAction): BotActionResult
    /** 只以原 ticket 与完全相同的请求重试; 新意图不得复用旧 ticket. */
    fun retry(ticket: ActionTicket, request: BotActionRequest): BotActionResult
    /** 只查询已有回执/执行状态, 不创建或重放命令. */
    fun resolve(ticket: ActionTicket): BotActionResult?
}

interface BotRouting {
    /** 唯一不指定 Bot 的发送入口; 每次调用签发新意图, 失败不重抽、不换 Bot. */
    fun sendAuto(target: MessageTarget, message: UnboundOutboundMessage): RoutedSendResult
}

sealed interface RoutedSendResult {
    data class Selected(val ticket: ActionTicket, val result: BotActionResult) : RoutedSendResult {
        val chosenBotId: BotId get() = ticket.botId
    }
    data class NoCandidate(val code: BotActionError) : RoutedSendResult
}
