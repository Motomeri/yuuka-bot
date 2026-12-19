package io.github.motomeri.yuukabot.core.testsupport

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.AdapterHost
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 可推进时间的测试时钟.
 *
 * @param current 初始时间.
 * @param zone 时区, 默认 UTC.
 */
internal class MutableClock(
    private var current: Instant = Instant.parse("2026-12-19T10:00:00Z"),
    private val zone: ZoneId = ZoneOffset.UTC,
) : Clock() {

    override fun instant(): Instant = current

    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableClock(current, zone)

    /** 把当前时间向未来推进给定时长. */
    fun advance(duration: Duration) {
        current = current.plus(duration)
    }

    /** 设置到指定的确定时间. */
    fun set(instant: Instant) {
        current = instant
    }
}

/**
 * 记录适配器调用并允许测试替换行为的内存适配器.
 *
 * 它只存在于测试源码, 不进入宿主运行时或公开 API.
 */
internal class FakeBotAdapter(
    override val platform: String = "qq",
    override var capabilities: AdapterCapabilities = AdapterCapabilities(
        supportedSegments = setOf(
            NamespacedIdentifier("common", "text"),
            NamespacedIdentifier("common", "at"),
            NamespacedIdentifier("common", "image"),
            NamespacedIdentifier("common", "reply"),
            NamespacedIdentifier("common", "face"),
            NamespacedIdentifier("common", "file"),
            NamespacedIdentifier("common", "video"),
        ),
    ),
) : BotAdapter {

    var host: AdapterHost? = null
        private set

    var checkSendHandler: (BotId, MessageTarget) -> SendCheck = { _, _ ->
        SendCheck.Allowed
    }

    var sendHandler: (BotId, MessageTarget, Message) -> SendResult = { _, _, _ ->
        SendResult.Sent(messageId = null)
    }

    val checkRequests = CopyOnWriteArrayList<CheckRequest>()
    val sendRequests = CopyOnWriteArrayList<SendRequest>()
    var startCount: Int = 0
        private set
    var closeCount: Int = 0
        private set

    override fun start(host: AdapterHost) {
        this.host = host
        startCount += 1
    }

    override fun checkSend(botId: BotId, target: MessageTarget): SendCheck {
        checkRequests += CheckRequest(botId, target)
        return checkSendHandler(botId, target)
    }

    override fun send(
        botId: BotId,
        target: MessageTarget,
        message: Message,
    ): SendResult {
        sendRequests += SendRequest(botId, target, message)
        return sendHandler(botId, target, message)
    }

    override fun close() {
        closeCount += 1
    }
}

internal data class CheckRequest(
    val botId: BotId,
    val target: MessageTarget,
)

internal data class SendRequest(
    val botId: BotId,
    val target: MessageTarget,
    val message: Message,
)
