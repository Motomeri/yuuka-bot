package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.ObservationRejection
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotSnapshot
import io.github.motomeri.yuukabot.api.bot.BotView
import io.github.motomeri.yuukabot.api.bot.FriendRequestStatus
import io.github.motomeri.yuukabot.api.bot.FriendRequestView
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.GroupMemberView
import io.github.motomeri.yuukabot.api.bot.GroupRole
import io.github.motomeri.yuukabot.api.bot.GroupView
import io.github.motomeri.yuukabot.api.bot.InstallationEpoch
import io.github.motomeri.yuukabot.api.bot.MuteState
import io.github.motomeri.yuukabot.api.bot.StreamId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.ActorRef
import io.github.motomeri.yuukabot.api.event.BotObservedEnvelope
import io.github.motomeri.yuukabot.api.event.FriendRequestCreatedEvent
import io.github.motomeri.yuukabot.api.event.FriendRequestResolvedEvent
import io.github.motomeri.yuukabot.api.event.FriendshipEstablishedEvent
import io.github.motomeri.yuukabot.api.event.FriendshipRemovedEvent
import io.github.motomeri.yuukabot.api.event.GroupAllMutedChangedEvent
import io.github.motomeri.yuukabot.api.event.GroupCreatedEvent
import io.github.motomeri.yuukabot.api.event.GroupDissolvedEvent
import io.github.motomeri.yuukabot.api.event.GroupMemberJoinedEvent
import io.github.motomeri.yuukabot.api.event.GroupMemberLeftEvent
import io.github.motomeri.yuukabot.api.event.GroupMemberMuteChangedEvent
import io.github.motomeri.yuukabot.api.event.GroupMemberRoleChangedEvent
import io.github.motomeri.yuukabot.api.event.GroupMetadataChangedEvent
import io.github.motomeri.yuukabot.api.event.GroupOwnershipTransferredEvent
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.event.MessageRecalledEvent
import io.github.motomeri.yuukabot.api.event.SystemActorKind
import io.github.motomeri.yuukabot.api.message.MessageTarget

internal class ObservationRejected(val reason: ObservationRejection) : RuntimeException(null, null, false, false)

/**
 * 宿主对快照与观察副本的纯领域校验/迁移. 不修改老视图, 不保存任何消息历史.
 */
internal object BotStateMachine {

    fun snapshotToView(
        snapshot: BotSnapshot,
        installationEpoch: InstallationEpoch,
        streamId: StreamId,
    ): BotView {
        val botId = snapshot.botId
        val platform = botId.value.namespace
        rejectUnless(snapshot.asOfRev >= 0 && snapshot.asOfSeq >= 0, ObservationRejection.SNAPSHOT_INVALID)
        rejectUnless(snapshot.displayName.isNotBlank(), ObservationRejection.SNAPSHOT_INVALID)
        rejectUnless(snapshot.friends.all { it.value.namespace == platform && it.value != botId.value }, ObservationRejection.SNAPSHOT_INVALID)
        rejectUnless(snapshot.pendingFriendRequests.map { it.requestId }.toSet().size == snapshot.pendingFriendRequests.size, ObservationRejection.SNAPSHOT_INVALID)
        snapshot.pendingFriendRequests.forEach { request ->
            rejectUnless(request.fromUserId.value.namespace == platform && request.toUserId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
            rejectUnless(request.fromUserId != request.toUserId, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(request.fromUserId.value == botId.value || request.toUserId.value == botId.value, ObservationRejection.VISIBILITY_VIOLATION)
        }
        val groupIds = snapshot.groups.map { it.groupId }.toSet()
        rejectUnless(groupIds.size == snapshot.groups.size, ObservationRejection.SNAPSHOT_INVALID)
        snapshot.groups.forEach { group ->
            rejectUnless(group.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
            rejectUnless(group.name.isNotBlank(), ObservationRejection.SNAPSHOT_INVALID)
            val ownerId = group.ownerId
            rejectUnless(ownerId != null && ownerId.value.namespace == platform, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(group.members.all { it.userId.value.namespace == platform }, ObservationRejection.VISIBILITY_VIOLATION)
            rejectUnless(group.members.map { it.userId }.toSet().size == group.members.size, ObservationRejection.SNAPSHOT_INVALID)
            val member = group.members.firstOrNull { it.userId == ownerId } ?: reject(ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(member.role == GroupRole.OWNER, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(member.muteState == MuteState.Unmuted, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(group.members.count { it.role == GroupRole.OWNER } == 1, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(group.members.any { it.userId.value == botId.value }, ObservationRejection.SNAPSHOT_INVALID)
        }
        return BotView(
            botId = botId,
            displayName = snapshot.displayName,
            installationEpoch = installationEpoch,
            streamId = streamId,
            asOfRev = snapshot.asOfRev,
            lastAcceptedSeq = snapshot.asOfSeq,
            friends = snapshot.friends.toSet(),
            pendingFriendRequests = snapshot.pendingFriendRequests.toList(),
            groups = snapshot.groups.toList(),
        )
    }

    fun apply(view: BotView, event: BotObservedEnvelope): BotView {
        rejectUnless(event.observerBotId == view.botId, ObservationRejection.OBSERVER_MISMATCH)
        return when (event) {
            is MessageEvent -> applyMessage(view, event)
            is MessageRecalledEvent -> applyRecall(view, event)
            is GroupCreatedEvent -> applyGroupCreated(view, event)
            is GroupMemberJoinedEvent -> applyMemberJoined(view, event)
            is GroupMemberLeftEvent -> applyMemberLeft(view, event)
            is GroupMemberRoleChangedEvent -> applyRoleChanged(view, event)
            is GroupOwnershipTransferredEvent -> applyOwnershipTransferred(view, event)
            is GroupMemberMuteChangedEvent -> applyMuteChanged(view, event)
            is GroupAllMutedChangedEvent -> applyAllMutedChanged(view, event)
            is GroupMetadataChangedEvent -> applyMetadataChanged(view, event)
            is GroupDissolvedEvent -> applyDissolved(view, event)
            is FriendRequestCreatedEvent -> applyFriendRequestCreated(view, event)
            is FriendRequestResolvedEvent -> applyFriendRequestResolved(view, event)
            is FriendshipEstablishedEvent -> applyFriendshipEstablished(view, event)
            is FriendshipRemovedEvent -> applyFriendshipRemoved(view, event)
            else -> reject(ObservationRejection.MALFORMED)
        }.copy(asOfRev = maxOf(view.asOfRev, event.commitRev), lastAcceptedSeq = event.seq)
    }

    private fun applyMessage(view: BotView, event: MessageEvent): BotView {
        val platform = platform(view)
        event.messageId?.let { it.value.namespace == platform || reject(ObservationRejection.VISIBILITY_VIOLATION) }
        rejectUnless(event.senderId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(event.message.segments.isNotEmpty(), ObservationRejection.MALFORMED)
        when (val target = event.target) {
            is MessageTarget.Group -> {
                rejectUnless(target.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
                val group = group(view, target.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(group.members.any { it.userId.value == view.botId.value }, ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(event.senderId.value != view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
            }
            is MessageTarget.Private -> {
                rejectUnless(target.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(target.userId.value != view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(event.senderId == target.userId, ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(view.friends.any { it.value == target.userId.value }, ObservationRejection.VISIBILITY_VIOLATION)
            }
            is MessageTarget.Channel -> reject(ObservationRejection.VISIBILITY_VIOLATION)
        }
        return view
    }

    private fun applyRecall(view: BotView, event: MessageRecalledEvent): BotView {
        val platform = platform(view)
        validateActor(event.operator, platform)
        rejectUnless(event.messageId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        when (val target = event.target) {
            is MessageTarget.Group -> {
                rejectUnless(target.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
                val group = group(view, target.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(group.members.any { it.userId.value == view.botId.value }, ObservationRejection.VISIBILITY_VIOLATION)
            }
            is MessageTarget.Private -> {
                rejectUnless(target.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
                rejectUnless(target.userId.value != view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
            }
            is MessageTarget.Channel -> reject(ObservationRejection.VISIBILITY_VIOLATION)
        }
        return view
    }

    private fun applyGroupCreated(view: BotView, event: GroupCreatedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform && event.ownerId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(event.name.isNotBlank(), ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.ownerId.value == view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(view.groups.none { it.groupId == event.groupId }, ObservationRejection.INVALID_TRANSITION)
        val group = GroupView(
            groupId = event.groupId,
            name = event.name,
            ownerId = event.ownerId,
            allMuted = false,
            members = listOf(GroupMemberView(event.ownerId, GroupRole.OWNER)),
        )
        return view.copy(groups = view.groups + group)
    }

    private fun applyMemberJoined(view: BotView, event: GroupMemberJoinedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform && event.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        val existing = group(view, event.groupId)
        if (existing == null) {
            rejectUnless(event.userId.value == view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
            val supplied = event.group
            val group = if (supplied != null) {
                rejectUnless(supplied.groupId == event.groupId, ObservationRejection.SNAPSHOT_INVALID)
                validatePartialGroup(supplied, view.botId, event.userId, platform)
                supplied
            } else {
                GroupView(
                    groupId = event.groupId,
                    name = event.groupId.value.id,
                    ownerId = null,
                    allMuted = false,
                    members = listOf(GroupMemberView(event.userId, GroupRole.MEMBER)),
                )
            }
            return view.copy(groups = view.groups + group)
        }
        rejectUnless(existing.members.any { it.userId.value == view.botId.value }, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(existing.members.none { it.userId == event.userId }, ObservationRejection.INVALID_TRANSITION)
        val updated = existing.copy(members = existing.members + GroupMemberView(event.userId, GroupRole.MEMBER))
        return view.replaceGroup(updated)
    }

    private fun validatePartialGroup(group: GroupView, botId: BotId, joinedUserId: UserId, platform: String) {
        rejectUnless(group.name.isNotBlank(), ObservationRejection.SNAPSHOT_INVALID)
        rejectUnless(group.members.all { it.userId.value.namespace == platform }, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(group.members.map { it.userId }.toSet().size == group.members.size, ObservationRejection.SNAPSHOT_INVALID)
        rejectUnless(group.members.any { it.userId.value == botId.value }, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(group.members.any { it.userId == joinedUserId }, ObservationRejection.SNAPSHOT_INVALID)
        val owners = group.members.filter { it.role == GroupRole.OWNER }
        if (group.ownerId != null) {
            rejectUnless(owners.size == 1 && owners.single().userId == group.ownerId, ObservationRejection.SNAPSHOT_INVALID)
            rejectUnless(owners.single().muteState == MuteState.Unmuted, ObservationRejection.SNAPSHOT_INVALID)
        } else {
            rejectUnless(owners.isEmpty(), ObservationRejection.SNAPSHOT_INVALID)
        }
    }

    private fun applyMemberLeft(view: BotView, event: GroupMemberLeftEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform && event.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        val target = group.members.firstOrNull { it.userId == event.userId } ?: reject(ObservationRejection.INVALID_TRANSITION)
        rejectUnless(target.role != GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        if (event.userId.value == view.botId.value) {
            return view.copy(groups = view.groups.filter { it.groupId != event.groupId })
        }
        return view.replaceGroup(group.copy(members = group.members.filter { it.userId != event.userId }))
    }

    private fun applyRoleChanged(view: BotView, event: GroupMemberRoleChangedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform && event.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        val member = group.members.firstOrNull { it.userId == event.userId } ?: reject(ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.from != GroupRole.OWNER && event.to != GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(member.role == event.from && event.from != event.to, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.to == GroupRole.ADMIN || event.to == GroupRole.MEMBER, ObservationRejection.INVALID_TRANSITION)
        return view.replaceGroup(group.copy(members = group.members.map {
            if (it.userId == event.userId) it.copy(role = event.to) else it
        }))
    }

    private fun applyOwnershipTransferred(view: BotView, event: GroupOwnershipTransferredEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(
            event.groupId.value.namespace == platform &&
                event.previousOwnerId.value.namespace == platform &&
                event.newOwnerId.value.namespace == platform,
            ObservationRejection.VISIBILITY_VIOLATION,
        )
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        val previous = group.members.firstOrNull { it.userId == event.previousOwnerId }
            ?: reject(ObservationRejection.INVALID_TRANSITION)
        rejectUnless(previous.role == GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        if (group.ownerId != null) rejectUnless(group.ownerId == event.previousOwnerId, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.previousOwnerId != event.newOwnerId, ObservationRejection.INVALID_TRANSITION)
        val next = group.members.firstOrNull { it.userId == event.newOwnerId }
            ?: reject(ObservationRejection.INVALID_TRANSITION)
        rejectUnless(next.role != GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        val updated = group.copy(
            ownerId = event.newOwnerId,
            members = group.members.map {
                when (it.userId) {
                    event.previousOwnerId -> it.copy(role = GroupRole.ADMIN)
                    event.newOwnerId -> it.copy(role = GroupRole.OWNER, muteState = MuteState.Unmuted)
                    else -> it
                }
            },
        )
        return view.replaceGroup(updated)
    }

    private fun applyMuteChanged(view: BotView, event: GroupMemberMuteChangedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform && event.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        val member = group.members.firstOrNull { it.userId == event.userId } ?: reject(ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.state != MuteState.Unmuted || member.role != GroupRole.OWNER || member.muteState == MuteState.Unmuted, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.state != MuteState.Permanent || member.role != GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(event.state !is MuteState.Until || member.role != GroupRole.OWNER, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(member.muteState != event.state, ObservationRejection.INVALID_TRANSITION)
        return view.replaceGroup(group.copy(members = group.members.map {
            if (it.userId == event.userId) it.copy(muteState = event.state) else it
        }))
    }

    private fun applyAllMutedChanged(view: BotView, event: GroupAllMutedChangedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(group.allMuted != event.muted, ObservationRejection.INVALID_TRANSITION)
        return view.replaceGroup(group.copy(allMuted = event.muted))
    }

    private fun applyMetadataChanged(view: BotView, event: GroupMetadataChangedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(event.name.isNotBlank(), ObservationRejection.INVALID_TRANSITION)
        val group = group(view, event.groupId) ?: reject(ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(group.name != event.name, ObservationRejection.INVALID_TRANSITION)
        return view.replaceGroup(group.copy(name = event.name))
    }

    private fun applyDissolved(view: BotView, event: GroupDissolvedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.groupId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(view.groups.any { it.groupId == event.groupId }, ObservationRejection.VISIBILITY_VIOLATION)
        return view.copy(groups = view.groups.filter { it.groupId != event.groupId })
    }

    private fun applyFriendRequestCreated(view: BotView, event: FriendRequestCreatedEvent): BotView {
        val platform = platform(view)
        rejectUnless(event.fromUserId.value.namespace == platform && event.toUserId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(event.fromUserId != event.toUserId, ObservationRejection.INVALID_TRANSITION)
        val involved = event.fromUserId.value == view.botId.value || event.toUserId.value == view.botId.value
        rejectUnless(involved, ObservationRejection.VISIBILITY_VIOLATION)
        val other = if (event.fromUserId.value == view.botId.value) event.toUserId else event.fromUserId
        rejectUnless(view.friends.none { it.value == other.value }, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(view.pendingFriendRequests.none { it.requestId == event.requestId }, ObservationRejection.INVALID_TRANSITION)
        rejectUnless(view.pendingFriendRequests.none {
            (it.fromUserId == event.fromUserId && it.toUserId == event.toUserId) ||
                (it.fromUserId == event.toUserId && it.toUserId == event.fromUserId)
        }, ObservationRejection.INVALID_TRANSITION)
        val request = FriendRequestView(event.requestId, event.fromUserId, event.toUserId, event.message, event.occurredAt)
        return view.copy(pendingFriendRequests = view.pendingFriendRequests + request)
    }

    private fun applyFriendRequestResolved(view: BotView, event: FriendRequestResolvedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        val request = view.pendingFriendRequests.firstOrNull { it.requestId == event.requestId }
            ?: reject(ObservationRejection.INVALID_TRANSITION)
        val actor = event.actor
        if (actor is ActorRef.User) {
            when (event.status) {
                FriendRequestStatus.ACCEPTED, FriendRequestStatus.REJECTED ->
                    rejectUnless(actor.userId == request.toUserId, ObservationRejection.VISIBILITY_VIOLATION)
                FriendRequestStatus.CANCELED ->
                    rejectUnless(actor.userId == request.fromUserId, ObservationRejection.VISIBILITY_VIOLATION)
            }
        }
        return view.copy(pendingFriendRequests = view.pendingFriendRequests.filterNot { it.requestId == event.requestId })
    }

    private fun applyFriendshipEstablished(view: BotView, event: FriendshipEstablishedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.peerUserId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(event.peerUserId.value != view.botId.value, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(view.friends.none { it.value == event.peerUserId.value }, ObservationRejection.INVALID_TRANSITION)
        val pending = view.pendingFriendRequests.filterNot { request ->
            event.requestId != null && request.requestId == event.requestId &&
                (request.fromUserId.value == view.botId.value || request.toUserId.value == view.botId.value) &&
                (request.fromUserId.value == event.peerUserId.value || request.toUserId.value == event.peerUserId.value)
        }
        return view.copy(friends = view.friends + event.peerUserId, pendingFriendRequests = pending)
    }

    private fun applyFriendshipRemoved(view: BotView, event: FriendshipRemovedEvent): BotView {
        val platform = platform(view)
        validateActor(event.actor, platform)
        rejectUnless(event.peerUserId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
        rejectUnless(view.friends.any { it.value == event.peerUserId.value }, ObservationRejection.INVALID_TRANSITION)
        return view.copy(friends = view.friends.filterNot { it.value == event.peerUserId.value }.toSet())
    }

    private fun validateActor(actor: ActorRef, platform: String) {
        when (actor) {
            is ActorRef.User -> rejectUnless(actor.userId.value.namespace == platform, ObservationRejection.VISIBILITY_VIOLATION)
            ActorRef.Admin -> Unit
            is ActorRef.System -> rejectUnless(actor.kind == SystemActorKind.MUTE_EXPIRED, ObservationRejection.MALFORMED)
        }
    }

    private fun platform(view: BotView): String = view.botId.value.namespace

    private fun group(view: BotView, groupId: GroupId): GroupView? =
        view.groups.firstOrNull { it.groupId == groupId }

    private fun BotView.replaceGroup(group: GroupView): BotView =
        copy(groups = groups.map { if (it.groupId == group.groupId) group else it })

    private fun reject(reason: ObservationRejection): Nothing = throw ObservationRejected(reason)

    private fun rejectUnless(condition: Boolean, reason: ObservationRejection) {
        if (!condition) reject(reason)
    }
}
