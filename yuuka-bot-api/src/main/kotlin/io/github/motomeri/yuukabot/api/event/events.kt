package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.ConnectionId
import io.github.motomeri.yuukabot.api.bot.DeliveryId
import io.github.motomeri.yuukabot.api.bot.FriendRequestId
import io.github.motomeri.yuukabot.api.bot.FriendRequestStatus
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.GroupMemberView
import io.github.motomeri.yuukabot.api.bot.GroupRole
import io.github.motomeri.yuukabot.api.bot.GroupView
import io.github.motomeri.yuukabot.api.bot.InstallationEpoch
import io.github.motomeri.yuukabot.api.bot.LogicalEventId
import io.github.motomeri.yuukabot.api.bot.MuteState
import io.github.motomeri.yuukabot.api.bot.StreamId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Instant

/**
 * 平台观察事件的共同信封.
 *
 * 同一逻辑事实的多个 Bot 副本共享 logicalEventId 与 commitRev; 各副本有独立的
 * observerBotId、deliveryId 与 seq. 生命周期事件不实现本接口, 天然唯一.
 */
interface BotObservedEnvelope : BotEvent {
    val logicalEventId: LogicalEventId
    val observerBotId: BotId
    val deliveryId: DeliveryId
    val installationEpoch: InstallationEpoch
    val streamId: StreamId
    val seq: Long
    val commitRev: Long
    override val occurredAt: Instant
}

data class MessageEvent(
    override val observerBotId: BotId,
    val target: MessageTarget,
    val messageId: MessageId?,
    val senderId: UserId,
    val senderName: String?,
    val message: Message,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
    val attributes: Map<String, String> = emptyMap(),
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.MESSAGE_RECEIVED
    val platform: String get() = observerBotId.value.namespace
}

data class MessageRecalledEvent(
    override val observerBotId: BotId,
    val target: MessageTarget,
    val messageId: MessageId,
    val operator: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.MESSAGE_RECALLED
}

data class GroupCreatedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val ownerId: UserId,
    val name: String,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_CREATED
    val ownerMember: GroupMemberView get() = GroupMemberView(ownerId, GroupRole.OWNER)
}

data class GroupMemberJoinedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val userId: UserId,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
    /** 新加入的 Bot 之前不在该群时, 平台可附带当前群投影; 仅用于填补该副本缺失的基线. */
    val group: GroupView? = null,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_MEMBER_JOINED
}

enum class GroupMemberLeftReason { LEFT, KICKED, ACCOUNT_REMOVED }

data class GroupMemberLeftEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val userId: UserId,
    val actor: ActorRef,
    val reason: GroupMemberLeftReason,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_MEMBER_LEFT
}

data class GroupMemberRoleChangedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val userId: UserId,
    val from: GroupRole,
    val to: GroupRole,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_MEMBER_ROLE_CHANGED
}

data class GroupOwnershipTransferredEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val previousOwnerId: UserId,
    val newOwnerId: UserId,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_OWNERSHIP_TRANSFERRED
}

data class GroupMemberMuteChangedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val userId: UserId,
    val state: MuteState,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_MEMBER_MUTE_CHANGED
}

data class GroupAllMutedChangedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val muted: Boolean,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_ALL_MUTED_CHANGED
}

data class GroupMetadataChangedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val name: String,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_METADATA_CHANGED
}

data class GroupDissolvedEvent(
    override val observerBotId: BotId,
    val groupId: GroupId,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.GROUP_DISSOLVED
}

data class FriendRequestCreatedEvent(
    override val observerBotId: BotId,
    val requestId: FriendRequestId,
    val fromUserId: UserId,
    val toUserId: UserId,
    val message: String?,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.FRIEND_REQUEST_CREATED
}

data class FriendRequestResolvedEvent(
    override val observerBotId: BotId,
    val requestId: FriendRequestId,
    val status: FriendRequestStatus,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.FRIEND_REQUEST_RESOLVED
}

data class FriendshipEstablishedEvent(
    override val observerBotId: BotId,
    val peerUserId: UserId,
    val actor: ActorRef,
    val requestId: FriendRequestId?,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.FRIENDSHIP_ESTABLISHED
}

data class FriendshipRemovedEvent(
    override val observerBotId: BotId,
    val peerUserId: UserId,
    val actor: ActorRef,
    override val logicalEventId: LogicalEventId,
    override val deliveryId: DeliveryId,
    override val installationEpoch: InstallationEpoch,
    override val streamId: StreamId,
    override val seq: Long,
    override val commitRev: Long,
    override val occurredAt: Instant,
) : BotObservedEnvelope {
    override val typeId get() = CommonEventTypes.FRIENDSHIP_REMOVED
}

data class HostReadyEvent(
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {
    override val typeId get() = CommonEventTypes.HOST_READY
}

data class BotOnlineEvent(
    val botId: BotId,
    val connectionId: ConnectionId,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {
    override val typeId get() = CommonEventTypes.BOT_ONLINE
}

data class BotOfflineEvent(
    val botId: BotId,
    val connectionId: ConnectionId? = null,
    val reason: String,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {
    override val typeId get() = CommonEventTypes.BOT_OFFLINE
}

data class BotStateResynchronizedEvent(
    val botId: BotId,
    val streamId: StreamId,
    val asOfSeq: Long,
    val reason: String,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {
    override val typeId get() = CommonEventTypes.BOT_STATE_RESYNCHRONIZED
}
