package io.github.motomeri.yuukabot.sdk.plugin

/**
 * 插件配置文件的只读通用 JSON 视图.
 *
 * 未声明 `config.class` 或需要读取原始字段时使用; 返回值均已深冻结.
 */
interface ConfigView {
    /**
     * 按 RFC 6901 JSON Pointer 读取配置值.
     *
     * @param jsonPointer 以 `/` 开头的指针; 空串表示根对象.
     * @return 不可变的值; 路径不存在时为 null.
     */
    fun get(jsonPointer: String): Any?

    /**
     * 返回根 JSON 对象的不可变深冻结视图.
     *
     * @return 根对象映射, 不随之后的重载原地变化.
     */
    fun asMap(): Map<String, Any?>
}
