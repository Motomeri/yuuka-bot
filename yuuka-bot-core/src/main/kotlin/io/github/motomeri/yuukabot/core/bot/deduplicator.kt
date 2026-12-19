package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.message.MessageFingerprint
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 入站消息去重器.
 *
 * 稳定消息 ID 存在时使用 `target + messageId`; 缺失时使用 `target + 内容 SHA-256`.
 * 在同一个锁保护的临界区内通过 [ConcurrentHashMap.putIfAbsent] 完成"检查并写入",
 * 已存在且未过期的键为重复, 已过期待原子替换后才算新消息. 首次登记会返回一个
 * [Claim] 凭证; 入站管线在无法成功接纳事件时调用 [release] 仅撤销该次登记, 使合法重试
 * 不被误判为重复. 凭证绑定过期时间, 不会误删窗口过期后新登记的记录.
 *
 * 记录采用访问顺序 [LinkedHashMap] 做真实 LRU 淘汰, 容量超限时移除最久未被访问的键;
 * 过期项在操作计数达到 [cleanupInterval] 时批量清除. 锁只保护内存索引, 不跨消息处理
 * 或适配器调用, 不阻塞事件监听器.
 *
 * @param window 去重窗口长度, 必须为正, 默认 30 秒.
 * @param capacity 最大跟踪键数量, 必须为正, 默认 10 000.
 * @param clock 用于记录过期时间的时间源.
 * @param cleanupInterval 每多少次去重检查执行一次过期全量清理, 必须为正.
 * @throws IllegalArgumentException 任一数值参数不符合范围时抛出.
 */
internal class Deduplicator(
    private val window: Duration = Duration.ofSeconds(30),
    private val capacity: Int = 10_000,
    private val clock: Clock = Clock.systemUTC(),
    private val cleanupInterval: Int = 256,
) {

    init {
        require(!window.isZero && !window.isNegative) {
            "Deduplication window must be positive"
        }
        require(capacity > 0) {
            "Deduplication capacity must be positive"
        }
        require(cleanupInterval > 0) {
            "Deduplication cleanup interval must be positive"
        }
    }

    private val lock = ReentrantLock()
    private val entries = ConcurrentHashMap<DedupKey, Instant>()
    private val recency = LinkedHashMap<DedupKey, Unit>(16, 0.75f, true)
    private val duplicateCounter = AtomicLong()
    private var checksSinceCleanup = 0

    /** 被判定为重复并丢弃的事件数量. */
    val duplicateCount: Long get() = duplicateCounter.get()

    /**
     * 尝试取得事件的新消息登记凭证.
     *
     * @param event 已通过入口校验的入站消息事件.
     * @return 首次出现或已过期的登记凭证; 窗口内已有相同键时为 null.
     */
    fun claim(event: MessageEvent): Claim? {
        val key = keyOf(event)
        val now = clock.instant()
        val expiresAt = now.plus(window)

        val duplicate = lock.withLock {
            checkLocked(key, now, expiresAt)
        }
        if (!duplicate) {
            return Claim(key, expiresAt)
        }

        val count = duplicateCounter.incrementAndGet()
        logger.info(
            "Dropped duplicate message, target={}, key={}, duplicateCount={}",
            event.target,
            key.token,
            count,
        )

        return null
    }

    /**
     * 检查事件是否重复, 并在非重复时以原子操作登记.
     *
     * @param event 已通过入口校验的入站消息事件.
     * @return 窗口内已有相同去重键时为 true; 首次出现或已过期为 false.
     */
    fun isDuplicate(event: MessageEvent): Boolean = claim(event) == null

    /**
     * 撤销一次尚未完成的去重登记.
     *
     * 只有索引中仍保存着该凭证对应的过期时间时才移除, 因此不会误删已被删淘汰或被后续
     * 新登记替换的记录. 撤销成功后同一去重键可在窗口内重新登记.
     *
     * @param claim 由 [claim] 返回的登记凭证.
     * @return 本次调用确实撤销了一条记录时为 true; 记录已不存在或属于更新的登记时为 false.
     */
    fun release(claim: Claim): Boolean {
        val released = lock.withLock {
            val removed = entries.remove(claim.key, claim.expiresAt)
            if (removed) {
                recency.remove(claim.key)
            }
            removed
        }
        if (released) {
            logger.debug(
                "Rolled back deduplication claim, target={}, key={}",
                claim.key.target,
                claim.key.token,
            )
        }
        return released
    }

    /**
     * 立即清理全部已过期记录.
     *
     * @return 本次清理掉的键数量.
     */
    fun purgeExpired(): Int {
        val now = clock.instant()
        return lock.withLock {
            removeExpiredLocked(now)
        }
    }

    /** 当前索引大小, 包含尚未清理但已过期的键. */
    fun trackedSize(): Int = lock.withLock { entries.size }

    private fun checkLocked(key: DedupKey, now: Instant, expiresAt: Instant): Boolean {
        checksSinceCleanup += 1
        if (checksSinceCleanup >= cleanupInterval) {
            checksSinceCleanup = 0
            removeExpiredLocked(now)
        }

        while (true) {
            val previous = entries.putIfAbsent(key, expiresAt)
            if (previous == null) {
                recency[key] = Unit
                evictOverflowLocked()
                return false
            }
            if (previous.isAfter(now)) {
                // 读取访问顺序映射会把该键移动到最近使用端, 这就是 LRU 的 access.
                recency[key] = Unit
                return true
            }
            if (entries.replace(key, previous, expiresAt)) {
                recency[key] = Unit
                evictOverflowLocked()
                return false
            }
        }
    }

    private fun removeExpiredLocked(now: Instant): Int {
        val expiredKeys = entries.asSequence()
            .filter { (_, expiresAt) -> !expiresAt.isAfter(now) }
            .map { it.key }
            .toList()
        expiredKeys.forEach { key ->
            entries.remove(key)
            recency.remove(key)
        }
        return expiredKeys.size
    }

    private fun evictOverflowLocked() {
        while (recency.size > capacity) {
            val leastRecentlyUsed = recency.keys.firstOrNull() ?: return
            recency.remove(leastRecentlyUsed)
            entries.remove(leastRecentlyUsed)
        }
    }

    private fun keyOf(event: MessageEvent): DedupKey {
        val token = event.messageId?.let { messageId ->
            "id:$messageId"
        } ?: run {
            "hash:${MessageFingerprint.sha256(event.message)}"
        }
        return DedupKey(target = event.target, token = token)
    }

    /**
     * 一次成功登记的凭证, 只用于入站接纳失败时精确回滚.
     *
     * @property key 对应的目标与消息标识或内容哈希.
     * @property expiresAt 本次登记写入的过期时间, 用于条件删除.
     */
    class Claim internal constructor(
        internal val key: DedupKey,
        internal val expiresAt: Instant,
    )

    internal data class DedupKey(
        val target: MessageTarget,
        val token: String,
    )

    private companion object {
        private val logger = LoggerFactory.getLogger(Deduplicator::class.java)
    }
}
