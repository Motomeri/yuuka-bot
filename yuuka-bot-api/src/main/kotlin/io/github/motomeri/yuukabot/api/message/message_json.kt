package io.github.motomeri.yuukabot.api.message

import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * 消息模型的规范 JSON 编码器.
 *
 * 单段编码为 `{"type":"...","payload":{...}}`, 整条消息编码为
 * `{"segments":[...]}`. 编码只依赖 [MessageSegment.payload], 因此自定义段同样适用.
 * 解码由宿主提供的 [MessageSegments] 服务完成.
 */
object MessageJson {

    /**
     * 把单个消息段编码为独立信封.
     *
     * @param segment 待编码消息段.
     * @return 与消息段不共享可变节点的新信封.
     */
    fun encode(segment: MessageSegment): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { envelope ->
            envelope.put("type", segment.typeId.toString())
            envelope.set("payload", segment.payload())
        }

    /**
     * 把完整消息编码为独立 JSON 对象.
     *
     * @param message 消息段非空的消息.
     * @return 与消息不共享可变节点的新对象.
     */
    fun encode(message: Message): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { envelope ->
            val array = envelope.putArray("segments")
            message.segments.forEach { segment ->
                array.add(encode(segment))
            }
        }
}
