package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.bot.UserId

/** 公共事件的行为者: 聊天用户/Bot、平台管理员、或非人格化系统动因. */
sealed interface ActorRef {
    data class User(val userId: UserId) : ActorRef
    data object Admin : ActorRef
    data class System(val kind: SystemActorKind) : ActorRef
}

enum class SystemActorKind { MUTE_EXPIRED }
