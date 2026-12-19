package io.github.motomeri.yuukabot.api.bot

import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageSegment

/**
 * 适配器发送预检的结论.
 *
 * 预检是尽力而为的快速筛选, 不代替最终发送结果.
 */
sealed interface SendCheck {

    /** 当前观察下允许发送; 实际发送仍可能因平台状态变化而失败. */
    data object Allowed : SendCheck

    /**
     * 当前不可向目标发送.
     *
     * @property reason 映射到宿主模型的拒绝原因.
     * @property message 可选的平台侧说明, 供日志和业务提示, 不得包含敏感凭据.
     */
    data class Denied(
        val reason: SendFailure,
        val message: String? = null,
    ) : SendCheck
}

/**
 * Bot 发送操作的最终结果.
 *
 * 宿主不因失败自动重试, 也不在使用随机路由时回退其它 Bot; 是否重试由调用方决定.
 */
sealed interface SendResult {

    /**
     * 消息已成功发送.
     *
     * @property messageId 平台返回的消息标识; 平台不提供时为 null.
     */
    data class Sent(val messageId: MessageId?) : SendResult

    /**
     * 消息只有部分段发送成功.
     *
     * @property sent 平台已接受的段.
     * @property failed 未能发送的段.
     * @property reason 部分失败对应的宿主错误原因.
     */
    data class PartiallySent(
        val sent: List<MessageSegment>,
        val failed: List<MessageSegment>,
        val reason: SendFailure,
    ) : SendResult

    /**
     * 消息发送失败, 未产生可确认的成功段.
     *
     * @property reason 映射后的宿主错误原因.
     * @property message 可选的适配器错误摘要, 不得泄漏凭据.
     * @property cause 可选的底层异常, 仅用于宿主侧诊断, 不应包含平台 SDK 类型到业务逻辑.
     */
    data class Failed(
        val reason: SendFailure,
        val message: String? = null,
        val cause: Throwable? = null,
    ) : SendResult
}

/**
 * 适配器可向宿主报告的标准发送失败原因.
 *
 * 适配器必须把平台特有错误映射到这些原因; 每个值都表示无需宿主自行推断的明确语义.
 */
enum class SendFailure {
    /** 消息包含适配器不支持的段类型. */
    UNSUPPORTED_SEGMENT,

    /** 文本或消息长度超过平台限制. */
    TOO_LONG,

    /** 目标 Bot 不在线或无法连接平台. */
    BOT_OFFLINE,

    /** Bot 在线但当前被禁言, 移出会话或无发送权限. */
    NOT_SENDABLE,

    /** 平台限流, 调用方可在稍后自行重试. */
    RATE_LIMITED,

    /** 平台返回了其它错误. */
    PLATFORM_ERROR,

    /** 平台调用超时. */
    TIMEOUT,

    /** 会话目标不存在, 未观察到或有误. */
    INVALID_TARGET,
}
