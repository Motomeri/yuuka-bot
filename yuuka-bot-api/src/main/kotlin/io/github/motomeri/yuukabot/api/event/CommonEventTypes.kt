package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/** 宿主与 API 预置事件使用的类型 ID. */
object CommonEventTypes {
    val MESSAGE_RECEIVED: NamespacedIdentifier = NamespacedIdentifier("common", "message.received")
    val MESSAGE_RECALLED: NamespacedIdentifier = NamespacedIdentifier("common", "message.recalled")
    val GROUP_CREATED: NamespacedIdentifier = NamespacedIdentifier("common", "group.created")
    val GROUP_MEMBER_JOINED: NamespacedIdentifier = NamespacedIdentifier("common", "group.member.joined")
    val GROUP_MEMBER_LEFT: NamespacedIdentifier = NamespacedIdentifier("common", "group.member.left")
    val GROUP_MEMBER_ROLE_CHANGED: NamespacedIdentifier =
        NamespacedIdentifier("common", "group.member.role.changed")
    val GROUP_OWNERSHIP_TRANSFERRED: NamespacedIdentifier =
        NamespacedIdentifier("common", "group.ownership.transferred")
    val GROUP_MEMBER_MUTE_CHANGED: NamespacedIdentifier =
        NamespacedIdentifier("common", "group.member.mute.changed")
    val GROUP_ALL_MUTED_CHANGED: NamespacedIdentifier =
        NamespacedIdentifier("common", "group.all_muted.changed")
    val GROUP_METADATA_CHANGED: NamespacedIdentifier =
        NamespacedIdentifier("common", "group.metadata.changed")
    val GROUP_DISSOLVED: NamespacedIdentifier = NamespacedIdentifier("common", "group.dissolved")
    val FRIEND_REQUEST_CREATED: NamespacedIdentifier =
        NamespacedIdentifier("common", "friend.request.created")
    val FRIEND_REQUEST_RESOLVED: NamespacedIdentifier =
        NamespacedIdentifier("common", "friend.request.resolved")
    val FRIENDSHIP_ESTABLISHED: NamespacedIdentifier =
        NamespacedIdentifier("common", "friendship.established")
    val FRIENDSHIP_REMOVED: NamespacedIdentifier =
        NamespacedIdentifier("common", "friendship.removed")
    val BOT_ONLINE: NamespacedIdentifier = NamespacedIdentifier("common", "bot.online")
    val BOT_OFFLINE: NamespacedIdentifier = NamespacedIdentifier("common", "bot.offline")
    val BOT_STATE_RESYNCHRONIZED: NamespacedIdentifier =
        NamespacedIdentifier("common", "bot.state.resynchronized")
    val HOST_READY: NamespacedIdentifier = NamespacedIdentifier("common", "host.ready")
    val CONFIG_CHANGED: NamespacedIdentifier = NamespacedIdentifier("common", "config.changed")
}
