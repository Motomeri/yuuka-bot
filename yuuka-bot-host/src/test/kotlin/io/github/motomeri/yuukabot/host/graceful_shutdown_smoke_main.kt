package io.github.motomeri.yuukabot.host

import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder

/**
 * 独立子进程使用的正常关闭冒烟入口.
 *
 * 启动真实宿主上下文, 在应用就绪后立即调用 `close`, 验证 Spring SmartLifecycle 能排空管线,
 * 停止后台清理任务并让 JVM 以退出码 0 结束. 该入口仅位于测试源码, 不进入可执行 JAR.
 */
object GracefulShutdownSmokeMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val context = SpringApplicationBuilder(YuukaBotApplication::class.java)
            .web(WebApplicationType.SERVLET)
            .properties(
                "server.port=0",
                "yuuka.auth.token=smoke-test-token",
            )
            .registerShutdownHook(false)
            .run(*args)
        context.close()
    }
}
