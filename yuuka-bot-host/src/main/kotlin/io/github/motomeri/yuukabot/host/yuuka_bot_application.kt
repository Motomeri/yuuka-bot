package io.github.motomeri.yuukabot.host

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.event.ContextClosedEvent
import java.util.concurrent.CountDownLatch

/**
 * YuukaBot 宿主入口配置.
 *
 * 只扫描宿主与 core, 不引入插件加载器, Web 端点或控制面板.
 */
@SpringBootApplication(
    scanBasePackages = [
        "io.github.motomeri.yuukabot.core",
        "io.github.motomeri.yuukabot.host",
    ],
)
class YuukaBotApplication

/**
 * 启动非 Web 宿主并保持空转直到容器关闭.
 *
 * Spring Boot 会在启动完成后返回; 主线程在此等待上下文关闭事件, 使没有网络端点和适配器
 * 的进程仍可存活. 容器关闭后主线程返回, JVM 可正常退出.
 *
 * @param args Spring Boot 命令行参数.
 */
fun main(args: Array<String>) {
    val context = runApplication<YuukaBotApplication>(*args)
    val shutdownRequested = CountDownLatch(1)
    context.addApplicationListener { event ->
        if (event is ContextClosedEvent) {
            shutdownRequested.countDown()
        }
    }

    if (!context.isActive) {
        shutdownRequested.countDown()
    }

    try {
        shutdownRequested.await()
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        context.close()
    }
}
