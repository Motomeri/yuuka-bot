package io.github.motomeri.yuukabot.api.adapter

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/**
 * 适配器/平台声明的能力.
 *
 * 能力用于宿主提前排除明显不支持的 Bot 或内容; 它不替代平台提交时的权限与状态检查.
 */
data class BotCapabilities(
    val supportedSegments: Set<NamespacedIdentifier> = emptySet(),
    val actions: Set<BotActionKind> = emptySet(),
    val stableMessageId: Boolean = true,
    val maxTextLength: Int? = null,
    val maxSegments: Int? = null,
    val maxImagesPerMessage: Int? = null,
    val maxImageBytes: Long? = null,
    val supportsRecall: Boolean = false,
)

/** Bot 动作种类; 与 [io.github.motomeri.yuukabot.api.bot.BotActionRequest] 的具体类型对应. */
enum class BotActionKind {
    SEND_MESSAGE,
    RECALL_MESSAGE,
    UPLOAD_IMAGE,
    CREATE_GROUP,
    RENAME_GROUP,
    SET_ALL_MUTED,
    INVITE_MEMBER,
    LEAVE_GROUP,
    KICK_MEMBER,
    MUTE_MEMBER,
    UNMUTE_MEMBER,
    GRANT_ADMIN,
    REVOKE_ADMIN,
    TRANSFER_OWNERSHIP,
    DISSOLVE_GROUP,
    SEND_FRIEND_REQUEST,
    ACCEPT_FRIEND_REQUEST,
    REJECT_FRIEND_REQUEST,
    CANCEL_FRIEND_REQUEST,
    REMOVE_FRIEND,
}
