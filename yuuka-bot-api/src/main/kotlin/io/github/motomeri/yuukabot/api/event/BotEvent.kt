package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import java.time.Instant

/**
 * 进程内广播事件的最小契约.
 *
 * 宿主和 API 预置事件使用 `common` 命名空间. 插件可以直接定义新子类并在约定命名空间下
 * 声明类型 ID, 无需向宿主注册; 分发按事件的具体运行时类匹配.
 */
interface BotEvent {

    /** 事件类型 ID, 用于标识, 审计与跨进程边界预留, 不参与监听器匹配. */
    val typeId: NamespacedIdentifier

    /** 事件创建或宿主接收到事件的时间. */
    val occurredAt: Instant
}
