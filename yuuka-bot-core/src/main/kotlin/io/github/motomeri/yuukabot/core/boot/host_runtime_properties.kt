package io.github.motomeri.yuukabot.core.boot

/**
 * 宿主路径解析后注入 Spring Environment 的属性名.
 *
 * 组件与测试通过这些属性读取解析结果, 不各自重复实现目录优先级.
 */
internal object HostRuntimeProperties {
    const val HOME = "yuuka.runtime.home"
    const val LOGS_DIRECTORY = "yuuka.runtime.logsDirectory"
    const val CONFIG_DIRECTORY = "yuuka.runtime.configDirectory"
    const val PLUGINS_DIRECTORY = "yuuka.runtime.pluginsDirectory"
    const val DATA_DIRECTORY = "yuuka.runtime.dataDirectory"
    const val AUTH_TOKEN_ENV = "yuuka.auth.token-env"
    const val AUTH_TOKEN = "yuuka.auth.token"
    const val AUTH_COOKIE_SECURE = "yuuka.auth.cookie-secure"
    const val AUTH_TOKEN_GENERATED = "yuuka.auth.token-generated"
    const val CONSOLE_ENABLED = "yuuka.console.enabled"
}
