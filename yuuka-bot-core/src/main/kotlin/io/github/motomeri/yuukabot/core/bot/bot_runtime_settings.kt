package io.github.motomeri.yuukabot.core.bot

import java.time.Duration

/**
 * Bot 运行时可调常量.
 *
 * 默认值来自架构基线; 测试或未来配置系统可构造不同的不可变实例覆盖. 所有时长与容量在
 * 构造时校验, 避免错误配置到运行期才表现为线程或资源异常.
 *
 * @property deduplicationWindow 入站去重窗口, 默认 30 秒.
 * @property deduplicationCapacity 去重索引容量, 默认 10 000.
 * @property membershipTtl 会话成员观察有效期, 默认 10 分钟.
 * @property membershipCleanupInterval 定期清理过期观察的间隔, 默认 1 分钟.
 * @property conversationQueueCapacity 每会话等待队列容量, 默认 256.
 * @property shutdownDrainTimeout 停止时排空消息管线的最长等待, 默认 5 秒.
 */
internal data class BotRuntimeSettings(
    val deduplicationWindow: Duration = Duration.ofSeconds(30),
    val deduplicationCapacity: Int = 10_000,
    val membershipTtl: Duration = Duration.ofMinutes(10),
    val membershipCleanupInterval: Duration = Duration.ofMinutes(1),
    val conversationQueueCapacity: Int = 256,
    val shutdownDrainTimeout: Duration = Duration.ofSeconds(5),
) {

    init {
        require(!deduplicationWindow.isZero && !deduplicationWindow.isNegative) {
            "Deduplication window must be positive"
        }
        require(deduplicationCapacity > 0) {
            "Deduplication capacity must be positive"
        }
        require(!membershipTtl.isZero && !membershipTtl.isNegative) {
            "Membership TTL must be positive"
        }
        require(!membershipCleanupInterval.isZero && !membershipCleanupInterval.isNegative) {
            "Membership cleanup interval must be positive"
        }
        require(conversationQueueCapacity > 0) {
            "Conversation queue capacity must be positive"
        }
        require(!shutdownDrainTimeout.isNegative) {
            "Shutdown drain timeout must not be negative"
        }
    }
}
