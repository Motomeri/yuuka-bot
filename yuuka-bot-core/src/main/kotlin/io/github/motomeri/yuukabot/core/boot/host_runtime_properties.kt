package io.github.motomeri.yuukabot.core.boot

/**
 * 宿主路径解析后注入 Spring Environment 的属性名.
 *
 * 组件与测试通过这些属性读取解析结果, 不各自重复实现目录优先级.
 */
internal object HostRuntimeProperties {
    const val HOME = "yuuka.runtime.home"
    const val LOGS_DIRECTORY = "yuuka.runtime.logsDirectory"
}
