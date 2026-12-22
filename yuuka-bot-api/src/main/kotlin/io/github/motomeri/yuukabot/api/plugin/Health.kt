package io.github.motomeri.yuukabot.api.plugin

/**
 * 插件向宿主贡献健康信息的 SPI.
 *
 * 实现作为插件子容器中的 Spring Bean 被收集, 调用不得阻塞或执行耗时 I/O.
 */
fun interface HealthContributor {
    /**
     * 返回该贡献者的当前健康状态.
     *
     * @return 不可变的状态快照.
     */
    fun health(): HealthStatus
}

/**
 * 单个健康贡献者的检查结果.
 *
 * @property healthy 是否健康.
 * @property message 可选的简短说明.
 * @property details 附加诊断键值, 不得包含密钥.
 */
data class HealthStatus(
    val healthy: Boolean,
    val message: String? = null,
    val details: Map<String, String> = emptyMap(),
)
