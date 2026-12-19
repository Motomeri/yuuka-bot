package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.event.MessageEvent
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一次适配器连接对应的宿主侧回调.
 *
 * 由 [BotRegistry.openConnection] 创建并绑定唯一连接身份. 回调方法不向适配器抛出业务异常:
 * 无效注册, 越权注销, 非本连接 Bot 的发布和关闭后的调用只记录告警后被忽略.
 * 连接关闭只撤销宿主记录并停止接收, 不负责调用适配器的 [BotAdapter.close].
 *
 * @property adapterPluginId 拥有该连接的适配器插件 ID.
 * @property connectionId 宿主生成的本次连接唯一标识.
 */
internal class AdapterConnection(
    private val registry: BotRegistry,
    internal val adapterPluginId: String,
    override val connectionId: String,
    internal val adapter: BotAdapter,
    private val eventPublisher: (MessageEvent) -> Unit,
) : BotConnection {

    internal val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()

    override fun registerBot(botId: BotId, displayName: String) {
        registry.registerBot(this, botId, displayName)
    }

    override fun unregisterBot(botId: BotId) {
        registry.unregisterBot(this, botId)
    }

    override fun publish(event: MessageEvent) {
        // 与 close 使用同一连接生命周期锁: 归属检查与入队要么完整发生在关闭前,
        // 要么关闭后直接拒绝, 不会在租约回收/新连接接管后把旧连接消息写入管线.
        synchronized(lifecycleLock) {
            if (closed.get()) {
                logger.warn(
                    "Ignoring message from closed adapter connection, connectionId={}, botId={}",
                    connectionId,
                    event.sourceBotId,
                )
                return
            }

            if (!registry.isOwnedBy(event.sourceBotId, adapterPluginId, connectionId)) {
                logger.warn(
                    "Rejected message from a bot not owned by this connection, connectionId={}, botId={}",
                    connectionId,
                    event.sourceBotId,
                )
                return
            }

            try {
                eventPublisher(event)
            } catch (error: Exception) {
                logger.error(
                    "Unexpected failure while submitting inbound message, connectionId={}, botId={}",
                    connectionId,
                    event.sourceBotId,
                    error,
                )
            }
        }
    }

    /**
     * 关闭连接并注销其全部在线 Bot.
     *
     * 重复关闭是无害的, 只有第一次关闭会发布离线事件.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            synchronized(lifecycleLock) { registry.closeConnection(this) }
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(AdapterConnection::class.java)
    }
}
