package io.github.motomeri.yuukabot.api.event

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Instant

/**
 * 适配器已将平台消息规范化后发布的入站消息事件.
 *
 * 去重键优先使用 `target + messageId`; 无法提供稳定消息 ID 时使用目标与规范化内容.
 *
 * @property sourceBotId 实际收到该消息的 Bot.
 * @property target 消息所在会话, 其平台必须与 sourceBotId 一致.
 * @property message 已解析为平台无关模型的消息内容.
 * @property messageId 平台消息 ID; 无法提供稳定 ID 时为 null.
 * @property senderId 发送者的用户标识.
 * @property senderName 可选的发送者显示名.
 * @property attributes 适配器附加的只读字符串元数据, 不参与核心路由.
 * @property occurredAt 事件发生时间, 缺省为创建事件时的当前时间.
 */
data class MessageEvent(
    val sourceBotId: BotId,
    val target: MessageTarget,
    val message: Message,
    val messageId: MessageId?,
    val senderId: UserId,
    val senderName: String?,
    val attributes: Map<String, String> = emptyMap(),
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {

    override val typeId get() = CommonEventTypes.MESSAGE_RECEIVED

    /** 消息所属平台, 由会话目标派生. */
    val platform: String get() = target.platform
}

/**
 * 一条已发送消息被撤回的事件.
 *
 * @property sourceBotId 观察到撤回事件的 Bot.
 * @property target 原消息所在会话.
 * @property messageId 被撤回消息的标识.
 * @property operatorId 执行撤回的用户; 系统撤回或未知时为 null.
 * @property occurredAt 事件发生时间, 缺省为创建事件时的当前时间.
 */
data class MessageRecalledEvent(
    val sourceBotId: BotId,
    val target: MessageTarget,
    val messageId: MessageId,
    val operatorId: UserId? = null,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {

    override val typeId get() = CommonEventTypes.MESSAGE_RECALLED
}

/**
 * 宿主启动完成并准备好接受业务事件时发布的就绪事件.
 *
 * @property occurredAt 就绪时间, 缺省为创建事件时的当前时间.
 */
data class HostReadyEvent(
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {

    override val typeId get() = CommonEventTypes.HOST_READY
}

/**
 * 一个 Bot 已成功注册为在线状态的事件.
 *
 * @property botId 上线 Bot 的稳定标识.
 * @property occurredAt 上线时间, 缺省为创建事件时的当前时间.
 */
data class BotOnlineEvent(
    val botId: BotId,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {

    override val typeId get() = CommonEventTypes.BOT_ONLINE
}

/**
 * 一个 Bot 已注销或连接断开的事件.
 *
 * @property botId 离线 Bot 的稳定标识.
 * @property reason 可选的适配器离线原因摘要, 不得包含密钥等敏感信息.
 * @property occurredAt 离线时间, 缺省为创建事件时的当前时间.
 */
data class BotOfflineEvent(
    val botId: BotId,
    val reason: String? = null,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {

    override val typeId get() = CommonEventTypes.BOT_OFFLINE
}
