package io.github.motomeri.yuukabot.api.message

import io.github.motomeri.yuukabot.api.bot.UserId
import tools.jackson.databind.node.ObjectNode

/**
 * 把字符串转换为通用文本段.
 *
 * @return 内容为当前字符串的 [TextSegment].
 */
fun String.toTextSegment(): TextSegment = TextSegment(this)

/**
 * 把用户标识转换为通用提及段.
 *
 * @param displayName 可选的显示名.
 * @return 指向当前用户的 [AtSegment].
 */
fun UserId.toAtSegment(displayName: String? = null): AtSegment =
    AtSegment(target = this, displayName = displayName)

/**
 * 把消息段编码为独立 JSON 信封.
 *
 * @return `{"type":"...","payload":{...}}` 形式的新对象.
 */
fun MessageSegment.toJson(): ObjectNode = MessageJson.encode(this)

/**
 * 使用宿主消息段服务解析单个信封.
 *
 * @param segments 宿主提供的解析服务.
 * @return 解析结果, 或信封结构非法时的 null.
 */
fun ObjectNode.toMessageSegment(segments: MessageSegments): MessageSegment? =
    segments.parse(this)

/**
 * 使用宿主消息段服务解析完整消息.
 *
 * @param segments 宿主提供的解析服务.
 * @return 至少含一个有效段的消息, 或没有可用段时的 null.
 */
fun ObjectNode.toMessage(segments: MessageSegments): Message? =
    segments.parseMessage(this)
