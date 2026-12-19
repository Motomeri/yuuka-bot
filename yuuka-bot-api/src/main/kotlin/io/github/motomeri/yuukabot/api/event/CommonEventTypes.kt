package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/**
 * 宿主与 API 预置事件使用的类型 ID.
 *
 * 插件自定义事件应使用自己的命名空间, 不得把 `common` 当作插件私有命名空间.
 */
object CommonEventTypes {
    val MESSAGE_RECEIVED: NamespacedIdentifier =
        NamespacedIdentifier("common", "message.received")
    val MESSAGE_RECALLED: NamespacedIdentifier =
        NamespacedIdentifier("common", "message.recalled")
    val BOT_ONLINE: NamespacedIdentifier = NamespacedIdentifier("common", "bot.online")
    val BOT_OFFLINE: NamespacedIdentifier = NamespacedIdentifier("common", "bot.offline")
    val HOST_READY: NamespacedIdentifier = NamespacedIdentifier("common", "host.ready")
    val CONFIG_CHANGED: NamespacedIdentifier =
        NamespacedIdentifier("common", "config.changed")
}
