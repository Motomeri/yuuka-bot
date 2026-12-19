package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendFailure
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget
import org.slf4j.LoggerFactory
import kotlin.random.Random

/**
 * Bot 出站分流与发送编排.
 *
 * 随机路由先按目标类型确定候选范围, 逐个执行适配器预检, 再按消息段能力过滤, 最后在
 * 剩余候选中均匀随机选择一个发送. 指定 Bot 路由绕过随机与群成员观察, 但仍校验平台,
 * 能力与适配器预检. 显式预检拒绝保留 [SendCheck.Denied.reason], 预检抛出异常时映射为
 * [SendFailure.PLATFORM_ERROR] 并保留异常原因; 存在其它允许候选时忽略故障候选.
 * 预检不是最终事实; 适配器发送结果原样返回, 宿主不重试或回退.
 *
 * @param botRegistry 提供在线 Bot 与适配器引用快照.
 * @param membership 群聊与频道的 Bot 观察.
 * @param random 随机源, 默认共享随机源, 测试可注入确定种子.
 */
internal class SendRouter(
    private val botRegistry: BotRegistry,
    private val membership: ConversationMembership,
    private val random: Random = Random.Default,
) {

    /**
     * 为任意目标按分流规则随机选择一个可发送 Bot.
     *
     * @param target 接收消息的会话.
     * @param message 要发送的消息.
     * @return 适配器最终结果或宿主在调用适配器发送前的失败结果.
     */
    fun send(target: MessageTarget, message: Message): SendResult {
        val candidates = when (val selection = selectCandidates(target)) {
            is CandidateSelection.Ready -> selection.bindings
            is CandidateSelection.Failed -> return failedBeforeSend(target, selection.failure)
        }

        val checkResults = candidates.map { binding ->
            binding to checkSend(binding, target)
        }
        val allowed = checkResults
            .filter { (_, check) -> check is PrecheckOutcome.Allowed }
            .map { (binding, _) -> binding }
        if (allowed.isEmpty()) {
            val precheckFailure = checkResults.firstNotNullOfOrNull { (_, check) ->
                (check as? PrecheckOutcome.Thrown)?.error
            }
            if (precheckFailure != null) {
                return failedBeforeSend(
                    target = target,
                    reason = SendFailure.PLATFORM_ERROR,
                    detail = precheckFailure.message ?: precheckFailure.javaClass.simpleName,
                    cause = precheckFailure,
                )
            }
            val firstDenied = checkNotNull(
                checkResults.firstNotNullOfOrNull { (_, check) ->
                    (check as? PrecheckOutcome.Denied)?.check
                },
            )
            return failedBeforeSend(
                target = target,
                reason = firstDenied.reason,
                detail = firstDenied.message,
            )
        }

        val compatible = allowed.filter { supports(it.info.capabilities, message) }
        if (compatible.isEmpty()) {
            return failedBeforeSend(
                target = target,
                reason = SendFailure.UNSUPPORTED_SEGMENT,
                detail = unsupportedTypes(allowed.first().info.capabilities, message).joinToString(),
            )
        }

        val selected = compatible[random.nextInt(compatible.size)]
        return dispatch(selected, target, message)
    }

    /**
     * 通过指定 Bot 发送, 不执行随机选择或跨候选回退.
     *
     * @param botId 执行发送的 Bot 标识.
     * @param target 接收消息的会话.
     * @param message 要发送的消息.
     * @return 适配器最终结果或宿主在调用适配器发送前的失败结果.
     */
    fun sendVia(botId: BotId, target: MessageTarget, message: Message): SendResult {
        val binding = botRegistry.binding(botId)
        if (binding == null || !binding.info.online) {
            return failedBeforeSend(
                target = target,
                reason = SendFailure.BOT_OFFLINE,
                botId = botId,
            )
        }
        if (target.platform != binding.info.platform) {
            return failedBeforeSend(
                target = target,
                reason = SendFailure.INVALID_TARGET,
                botId = botId,
                detail = "Target platform '${target.platform}' does not match Bot platform " +
                    "'${binding.info.platform}'",
            )
        }

        val capabilities = binding.info.capabilities
        if (!supports(capabilities, message)) {
            return failedBeforeSend(
                target = target,
                reason = SendFailure.UNSUPPORTED_SEGMENT,
                botId = botId,
                detail = unsupportedTypes(capabilities, message).joinToString(),
            )
        }

        return when (val outcome = checkSend(binding, target)) {
            PrecheckOutcome.Allowed -> dispatch(binding, target, message)
            is PrecheckOutcome.Denied -> failedBeforeSend(
                target = target,
                reason = outcome.check.reason,
                botId = botId,
                detail = outcome.check.message,
            )

            is PrecheckOutcome.Thrown -> failedBeforeSend(
                target = target,
                reason = SendFailure.PLATFORM_ERROR,
                botId = botId,
                detail = outcome.error.message ?: outcome.error.javaClass.simpleName,
                cause = outcome.error,
            )
        }
    }

    private fun selectCandidates(target: MessageTarget): CandidateSelection {
        return when (target) {
            is MessageTarget.Private -> {
                val online = botRegistry.onlineBindings(target.platform)
                if (online.isEmpty()) {
                    CandidateSelection.Failed(CandidateFailure(SendFailure.BOT_OFFLINE))
                } else {
                    CandidateSelection.Ready(online)
                }
            }

            is MessageTarget.Group, is MessageTarget.Channel -> {
                val observed = membership.bots(target)
                if (observed.isEmpty()) {
                    CandidateSelection.Failed(CandidateFailure(SendFailure.INVALID_TARGET))
                } else {
                    val candidates = observed.mapNotNull { botId ->
                        val binding = botRegistry.binding(botId) ?: return@mapNotNull null
                        binding.takeIf {
                            it.info.online && it.info.platform == target.platform
                        }
                    }
                    if (candidates.isEmpty()) {
                        CandidateSelection.Failed(
                            CandidateFailure(
                                SendFailure.NOT_SENDABLE,
                                "Observed Bots are offline or no longer registered",
                            ),
                        )
                    } else {
                        CandidateSelection.Ready(candidates)
                    }
                }
            }
        }
    }

    private fun checkSend(binding: BotBinding, target: MessageTarget): PrecheckOutcome {
        return try {
            when (val check = binding.adapter.checkSend(binding.info.botId, target)) {
                SendCheck.Allowed -> PrecheckOutcome.Allowed
                is SendCheck.Denied -> PrecheckOutcome.Denied(check)
            }
        } catch (error: Exception) {
            logger.warn(
                "Adapter send precheck threw, botId={}, target={}, reason={}",
                binding.info.botId,
                target,
                error.message ?: error.javaClass.simpleName,
                error,
            )
            PrecheckOutcome.Thrown(error)
        }
    }

    private fun dispatch(
        binding: BotBinding,
        target: MessageTarget,
        message: Message,
    ): SendResult {
        val botId = binding.info.botId
        if (botRegistry.binding(botId)?.info?.online != true) {
            return failedBeforeSend(
                target = target,
                reason = SendFailure.BOT_OFFLINE,
                botId = botId,
            )
        }

        val result = try {
            binding.adapter.send(botId, target, message)
        } catch (error: Exception) {
            logger.error(
                "Adapter send threw, botId={}, target={}",
                botId,
                target,
                error,
            )
            return SendResult.Failed(
                reason = SendFailure.PLATFORM_ERROR,
                message = error.message,
                cause = error,
            )
        }

        when (result) {
            is SendResult.Sent -> logger.debug(
                "Bot send succeeded, botId={}, target={}, messageId={}",
                botId,
                target,
                result.messageId,
            )

            is SendResult.PartiallySent -> logger.warn(
                "Bot send partially succeeded, botId={}, target={}, sentSegments={}, failedSegments={}, reason={}",
                botId,
                target,
                result.sent.size,
                result.failed.size,
                result.reason,
            )

            is SendResult.Failed -> {
                if (result.cause != null) {
                    logger.warn(
                        "Bot send failed, botId={}, target={}, reason={}, detail={}",
                        botId,
                        target,
                        result.reason,
                        result.message,
                        result.cause,
                    )
                } else {
                    logger.warn(
                        "Bot send failed, botId={}, target={}, reason={}, detail={}",
                        botId,
                        target,
                        result.reason,
                        result.message,
                    )
                }
            }
        }
        return result
    }

    private fun supports(capabilities: AdapterCapabilities, message: Message): Boolean =
        message.segments.all { segment ->
            segment.typeId in capabilities.supportedSegments
        }

    private fun unsupportedTypes(
        capabilities: AdapterCapabilities,
        message: Message,
    ): List<String> = message.segments
        .asSequence()
        .map { it.typeId }
        .filterNot { it in capabilities.supportedSegments }
        .distinct()
        .map { it.toString() }
        .toList()

    private fun failedBeforeSend(
        target: MessageTarget,
        reason: SendFailure,
        botId: BotId? = null,
        detail: String? = null,
        cause: Throwable? = null,
    ): SendResult.Failed {
        if (cause != null) {
            logger.warn(
                "Bot send rejected before adapter dispatch, botId={}, target={}, reason={}, detail={}",
                botId,
                target,
                reason,
                detail,
                cause,
            )
        } else {
            logger.warn(
                "Bot send rejected before adapter dispatch, botId={}, target={}, reason={}, detail={}",
                botId,
                target,
                reason,
                detail,
            )
        }
        return SendResult.Failed(reason = reason, message = detail, cause = cause)
    }

    private fun failedBeforeSend(
        target: MessageTarget,
        failure: CandidateFailure,
    ): SendResult.Failed = failedBeforeSend(
        target = target,
        reason = failure.reason,
        detail = failure.detail,
    )

    private data class CandidateFailure(
        val reason: SendFailure,
        val detail: String? = null,
    )

    private sealed interface CandidateSelection {
        data class Ready(val bindings: List<BotBinding>) : CandidateSelection

        data class Failed(val failure: CandidateFailure) : CandidateSelection
    }

    private sealed interface PrecheckOutcome {
        data object Allowed : PrecheckOutcome

        data class Denied(val check: SendCheck.Denied) : PrecheckOutcome

        data class Thrown(val error: Exception) : PrecheckOutcome
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(SendRouter::class.java)
    }
}
