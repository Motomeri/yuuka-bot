package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 会话中 Bot 存在情况的带过期时间观察记录.
 *
 * 只为群聊与频道维护观察, 私聊不需要成员分布. 每条观察在最后一次看到该 Bot 后经过
 * [ttl] 失效; 过期判断与读取在同一把锁内完成, 不向调用方返回已经失效的 Bot.
 * 定时清理由运行时调用 [purgeExpired], 读取时也会顺手清理已过期项以限制内存.
 *
 * @param ttl 单条观察的有效期, 必须为正.
 * @param clock 用于判定过期的时间源, 测试可注入可控时钟.
 * @throws IllegalArgumentException TTL 为零或负数时抛出.
 */
internal class ConversationMembership(
    private val ttl: Duration = Duration.ofMinutes(10),
    private val clock: Clock = Clock.systemUTC(),
) {

    init {
        require(!ttl.isZero && !ttl.isNegative) {
            "Membership TTL must be positive"
        }
    }

    private val lock = ReentrantLock()
    private val observations = LinkedHashMap<ObservationKey, Instant>()

    /**
     * 记录某 Bot 在目标会话中被观察到.
     *
     * 私聊目标直接忽略; 已存在的观察会从当前时间重新计算过期时间.
     *
     * @param target 消息所在会话.
     * @param botId 观察到该会话消息的 Bot.
     */
    fun observe(target: MessageTarget, botId: BotId) {
        if (!target.isSharedConversation()) {
            return
        }

        val expiresAt = clock.instant().plus(ttl)
        lock.withLock {
            observations[ObservationKey(target, botId)] = expiresAt
        }
    }

    /**
     * 查询目标会话中尚未过期的 Bot.
     *
     * @param target 群聊或频道目标.
     * @return 按首次观察顺序排列的 Bot 集合; 私聊或没有有效观察时为空.
     */
    fun bots(target: MessageTarget): Set<BotId> {
        if (!target.isSharedConversation()) {
            return emptySet()
        }

        val now = clock.instant()
        lock.withLock {
            removeExpiredLocked(now)
            return observations.keys
                .asSequence()
                .filter { it.target == target }
                .mapTo(LinkedHashSet()) { it.botId }
        }
    }

    /**
     * 清理所有已经过期的观察.
     *
     * @return 本次清理掉的观察数量.
     */
    fun purgeExpired(): Int {
        val now = clock.instant()
        return lock.withLock {
            removeExpiredLocked(now)
        }
    }

    /** 当前仍保留的观察条数, 包含尚未按时间清理但已经到期的记录. */
    fun trackedObservations(): Int = lock.withLock { observations.size }

    private fun removeExpiredLocked(now: Instant): Int {
        val expiredKeys = observations.asSequence()
            .filter { (_, expiresAt) -> !expiresAt.isAfter(now) }
            .map { it.key }
            .toList()
        expiredKeys.forEach { observations.remove(it) }
        return expiredKeys.size
    }

    private fun MessageTarget.isSharedConversation(): Boolean =
        this is MessageTarget.Group || this is MessageTarget.Channel

    private data class ObservationKey(
        val target: MessageTarget,
        val botId: BotId,
    )
}
