package io.github.motomeri.yuukabot.api.adapter

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier

/**
 * 适配器声明的一组消息能力.
 *
 * 宿主在发送前使用这些声明做能力预检; 能力描述必须与适配器的实际转换行为一致.
 *
 * @property supportedSegments 适配器支持转换的消息段类型 ID 集合.
 * @property stableMessageId 平台是否能为每条消息提供稳定 ID; 为 false 时入站去重退化为内容哈希.
 * @property maxTextLength 单条纯文本的最大长度; null 表示适配器未声明限制.
 * @property supportsRecall 适配器是否支持撤回已发送消息.
 */
data class AdapterCapabilities(
    val supportedSegments: Set<NamespacedIdentifier>,
    val stableMessageId: Boolean = true,
    val maxTextLength: Int? = null,
    val supportsRecall: Boolean = false,
)
