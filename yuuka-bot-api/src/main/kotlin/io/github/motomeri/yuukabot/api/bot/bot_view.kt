package io.github.motomeri.yuukabot.api.bot

import java.time.Instant

enum class GroupRole { OWNER, ADMIN, MEMBER }

sealed interface MuteState {
    data object Unmuted : MuteState
    data object Permanent : MuteState
    data class Until(val expiresAt: Instant) : MuteState
}

enum class FriendRequestStatus { ACCEPTED, REJECTED, CANCELED }

data class FriendRequestView(
    val requestId: FriendRequestId,
    val fromUserId: UserId,
    val toUserId: UserId,
    val message: String? = null,
    val createdAt: Instant = Instant.EPOCH,
)

data class GroupMemberView(
    val userId: UserId,
    val role: GroupRole,
    val muteState: MuteState = MuteState.Unmuted,
    val displayName: String? = null,
)

/**
 * 一个群的不可变投影.
 *
 * 完整快照中 ownerId 必非空; 仅由本人入群事件构造的局部视图可能暂时没有 owner 信息.
 */
data class GroupView(
    val groupId: GroupId,
    val name: String,
    val ownerId: UserId? = null,
    val allMuted: Boolean = false,
    val members: List<GroupMemberView> = emptyList(),
)

/** 平台提交的一致快照 (R,S); 不含其他群、其他用户的私聊或历史消息. */
data class BotSnapshot(
    val botId: BotId,
    val asOfRev: Long,
    val asOfSeq: Long,
    val displayName: String,
    val friends: Set<UserId> = emptySet(),
    val pendingFriendRequests: List<FriendRequestView> = emptyList(),
    val groups: List<GroupView> = emptyList(),
)

/** 宿主从快照与后续事件物化出的只读 Bot 视图. */
data class BotView(
    val botId: BotId,
    val displayName: String,
    val installationEpoch: InstallationEpoch,
    val streamId: StreamId,
    val asOfRev: Long,
    val lastAcceptedSeq: Long,
    val friends: Set<UserId> = emptySet(),
    val pendingFriendRequests: List<FriendRequestView> = emptyList(),
    val groups: List<GroupView> = emptyList(),
) {
    val asOfSeq: Long get() = lastAcceptedSeq
}
