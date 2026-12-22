package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import tools.jackson.databind.node.ObjectNode

/**
 * 宿主提供的消息段解析服务.
 *
 * 所有实现都必须隔离未知类型与损坏 payload: 单段解析失败不能向调用方抛出异常.
 * 无法解析的内容回退为 [UnknownMessageSegment], 由调用方决定忽略或原样转发.
 */
interface MessageSegments {

    /**
     * 按类型 ID 解析单个 payload.
     *
     * 未知类型, 缺少 Codec 或解析失败时必须返回携带原类型与 payload 的
     * [UnknownMessageSegment] 并记录告警, 不抛出异常.
     *
     * @param typeId 消息段类型 ID.
     * @param payload 待解析的 JSON 对象, 实现不得修改调用方对象.
     * @return 具体消息段, 或携带原始内容的未知段.
     */
    fun parse(typeId: NamespacedIdentifier, payload: ObjectNode): MessageSegment

    /**
     * 解析 `{"type":"...","payload":{...}}` 形式的单个消息段信封.
     *
     * 信封本身不是对象, 缺少或错误类型的 `type`, 或 `payload` 不是对象时返回 null.
     * 信封合法但类型未知或 payload 内容无法解析时返回 [UnknownMessageSegment].
     *
     * @param envelope 待解析的信封节点.
     * @return 解析出的消息段, 或信封非法时的 null.
     */
    fun parse(envelope: ObjectNode): MessageSegment?

    /**
     * 解析 `{"segments":[ ... ]}` 形式的完整消息.
     *
     * 逐段校验并跳过损坏的段, 对每个损坏段记录告警. 空消息或所有段均损坏时返回 null.
     * 未知但结构合法的段保留为未知段, 不视为损坏.
     *
     * @param json 待解析的消息节点.
     * @return 至少含一个有效段的消息, 或没有可用段时的 null.
     */
    fun parseMessage(json: ObjectNode): Message?
}
