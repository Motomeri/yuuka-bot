package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.bot.BotBus
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotInfo
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget

/**
 * 公共 [BotBus] 契约的宿主实现.
 *
 * 查询方法只返回在线 Bot 的不可变快照, 不泄漏适配器引用; 发送委托给分流器.
 *
 * @param botRegistry 查询在线 Bot 的注册表.
 * @param sendRouter 出站路由与适配器调用编排.
 */
internal class BotBusImpl(
    private val botRegistry: BotRegistry,
    private val sendRouter: SendRouter,
) : BotBus {

    override fun bots(): List<BotInfo> = botRegistry.onlineBotInfos()

    override fun bot(botId: BotId): BotInfo? =
        botRegistry.binding(botId)?.info?.takeIf { it.online }

    override fun capabilities(botId: BotId): AdapterCapabilities? =
        bot(botId)?.capabilities

    override fun send(target: MessageTarget, message: Message): SendResult =
        sendRouter.send(target, message)

    override fun sendVia(
        botId: BotId,
        target: MessageTarget,
        message: Message,
    ): SendResult = sendRouter.sendVia(botId, target, message)
}
