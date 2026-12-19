package io.github.motomeri.yuukabot.api.adapter

import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendFailure
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget

/**
 * 平台适配器契约.
 *
 * 一个适配器实例由宿主通过 [AdapterProvider] 创建并启动, 对应一次适配器连接.
 * 适配器负责平台协议的收发改写与异常映射, 不得把平台 SDK 异常类型泄漏给公共 API.
 * 适配器属于不可卸载插件; 宿主停止适配器时调用 [close] 释放其资源.
 */
interface BotAdapter : AutoCloseable {

    /** 平台 ID 字符串, 同时是其 Bot, 用户, 会话与消息标识的命名空间. */
    val platform: String

    /** 当前适配器声明的消息能力, 启动期间应保持不变. */
    val capabilities: AdapterCapabilities

    /**
     * 启动适配器并连接平台.
     *
     * 适配器应在平台连接可用后, 使用宿主传入的 [AdapterHost] 注册每个在线 Bot 并发布入站消息.
     * 启动失败通过抛出异常向调用方报告, 由宿主记录并隔离.
     *
     * @param host 本次连接专属的宿主回调, 不得跨连接复用.
     */
    fun start(host: AdapterHost)

    /**
     * 尽力预检当前是否允许向目标发送消息.
     *
     * 被禁言, 被移出会话或无权限时返回 [SendCheck.Denied]; 预检结果不是最终发送事实,
     * [send] 的返回值仍具有最终效力. 实现不得抛出平台异常.
     *
     * @param botId 待发送的 Bot 标识.
     * @param target 接收消息的会话.
     * @return 允许发送或带失败原因与可选说明的拒绝结果.
     */
    fun checkSend(botId: BotId, target: MessageTarget): SendCheck

    /**
     * 通过指定 Bot 向目标会话发送消息.
     *
     * 宿主已经完成候选筛选和能力预检, 但适配器仍须安全处理不支持的段, 不得抛出异常.
     * 平台部分成功时返回 [SendResult.PartiallySent], 平台错误必须映射为 [SendFailure].
     *
     * @param botId 实际执行发送的 Bot 标识.
     * @param target 接收消息的会话.
     * @param message 已转换为平台无关模型的消息.
     * @return 成功, 部分成功或失败结果.
     */
    fun send(botId: BotId, target: MessageTarget, message: Message): SendResult

    /**
     * 关闭适配器并释放平台连接和自身资源.
     *
     * 关闭应注销本次连接的全部 Bot, 且可安全重复调用. 实现应自行处理关闭时的平台异常.
     */
    override fun close()
}

/**
 * 适配器连接成功后用于回传宿主操作的受限回调.
 *
 * 每个 [BotAdapter] 实例对应一个连接身份, 适配器不得保存或转交到其它连接.
 * 无效注册与无效发布由宿主拒绝并记录日志, 不应中断宿主或其它适配器.
 */
interface AdapterHost {

    /** 本次适配器连接的宿主侧唯一标识, 用于判定重连与跨连接冲突. */
    val connectionId: String

    /**
     * 注册一个平台 Bot 或更新同一连接上的重连状态.
     *
     * BotId 的命名空间必须等于适配器平台; 同一 BotId 已被另一连接占用时拒绝本次注册.
     * 当前连接重复注册视为重连, 保持 BotId 不变并更新在线状态与连接时间.
     *
     * @param botId 平台账号的稳定标识.
     * @param displayName 面向用户的 Bot 显示名, 不得为空.
     */
    fun registerBot(botId: BotId, displayName: String)

    /**
     * 注销当前连接注册过的 Bot.
     *
     * 只有注册该 Bot 的连接才能注销; 宿主标记其离线并发布离线事件.
     *
     * @param botId 要注销的 Bot 标识.
     */
    fun unregisterBot(botId: BotId)

    /**
     * 发布一条已由平台模型转换而来的入站消息事件.
     *
     * 宿主异步校验, 去重, 更新会话成员并按会话串行分发. 无效事件被拒绝并告警,
     * 调用本方法不应向适配器抛出业务异常.
     *
     * @param event 已转换完成的入站消息事件.
     */
    fun publish(event: MessageEvent)
}

/**
 * 适配器插件提供的创建入口.
 *
 * 宿主在启动不可卸载的适配器插件时调用 [create] 获得具体适配器; 本任务不提供任何真实实现.
 */
fun interface AdapterProvider {

    /**
     * 创建尚未启动的适配器实例.
     *
     * @return 与本次适配器连接绑定的新实例.
     */
    fun create(): BotAdapter
}
