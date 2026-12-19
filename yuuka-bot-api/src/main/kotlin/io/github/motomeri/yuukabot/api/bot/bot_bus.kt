package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget

/**
 * 插件让 Bot 执行行为的唯一入口.
 *
 * 插件通过构造注入获得宿主实现, 不得直接持有适配器. 发送方法同步阻塞至适配器返回,
 * 且不会在宿主层自动重试或跨候选回退.
 */
interface BotBus {

    /**
     * 查询当前在线的 Bot.
     *
     * @return 在线 Bot 的信息快照列表; 没有 Bot 时为空.
     */
    fun bots(): List<BotInfo>

    /**
     * 按稳定标识查询在线 Bot.
     *
     * @param botId 要查询的 Bot 标识.
     * @return 在线 Bot 的信息快照; 未注册或已离线时为 null.
     */
    fun bot(botId: BotId): BotInfo?

    /**
     * 查询在线 Bot 的适配器消息能力.
     *
     * @param botId 要查询的 Bot 标识.
     * @return 该 Bot 当前连接声明的能力; 未注册或已离线时为 null.
     */
    fun capabilities(botId: BotId): AdapterCapabilities?

    /**
     * 按出站分流规则随机选择一个可发送的 Bot 发送.
     *
     * 私聊从同平台在线且预检允许的 Bot 中选择; 群聊与频道仅从该会话中被观察到的在线 Bot 中
     * 选择. 候选为空, 预检拒绝, 能力不支持或适配器失败时返回对应失败结果, 不自动重试.
     * 预检显式拒绝时失败原因沿用 `SendCheck.Denied.reason`; 预检抛出异常时返回
     * `Failed(PLATFORM_ERROR)` 并在 `cause` 保留异常. 存在其它可发送候选时忽略故障候选.
     *
     * @param target 接收消息的会话.
     * @param message 要发送的消息.
     * @return 适配器返回的最终发送结果或宿主预检失败结果.
     */
    fun send(target: MessageTarget, message: Message): SendResult

    /**
     * 绕过随机选择, 通过指定 Bot 发送.
     *
     * 仍执行相同的在线, 可发送性与消息段能力预检, 不在失败后切换其它 Bot. 预检显式拒绝
     * 保留其具体原因; 预检抛出异常时返回 `Failed(PLATFORM_ERROR)` 并保留 `cause`.
     *
     * @param botId 执行发送的 Bot 标识.
     * @param target 接收消息的会话.
     * @param message 要发送的消息.
     * @return 适配器返回的最终发送结果或宿主预检失败结果.
     */
    fun sendVia(botId: BotId, target: MessageTarget, message: Message): SendResult
}
