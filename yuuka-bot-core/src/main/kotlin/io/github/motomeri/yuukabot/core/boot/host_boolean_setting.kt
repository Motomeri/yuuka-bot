package io.github.motomeri.yuukabot.core.boot

/**
 * 宿主安全布尔配置的统一严格解析.
 *
 * 接受 Spring 常用布尔字面量且忽略大小写/首尾空白; 空值或非法文本启动失败, 不静默回落
 * 到更宽松的默认值.
 */
internal object HostBooleanSetting {
    private val TRUE_VALUES = setOf("true", "on", "yes", "1")
    private val FALSE_VALUES = setOf("false", "off", "no", "0")

    fun parse(raw: String?, name: String, default: Boolean): Boolean {
        if (raw == null) return default
        return when (val normalized = raw.trim().lowercase()) {
            in TRUE_VALUES -> true
            in FALSE_VALUES -> false
            else -> throw IllegalStateException(
                "Invalid boolean value for $name: '$raw'; expected true/false/on/off/yes/no/1/0",
            )
        }
    }
}
