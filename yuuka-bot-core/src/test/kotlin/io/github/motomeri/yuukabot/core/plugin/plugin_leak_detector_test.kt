package io.github.motomeri.yuukabot.core.plugin

import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PluginLeakDetectorTest {

    @Test
    fun `存活平台线程的上下文类加载器触发可归因泄漏告警`() {
        val pluginLoader = object : ClassLoader(javaClass.classLoader) {}
        val scheduler = PluginSchedulerImpl("leak-unit").also { it.close() }
        val leakedThread = Thread(
            {
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            },
            "unit-leaked-worker",
        ).apply {
            isDaemon = true
            contextClassLoader = pluginLoader
            start()
        }
        val warnings = CopyOnWriteArrayList<String>()
        val notified = CountDownLatch(1)
        val detector = PluginLeakDetector(
            checkDelays = listOf(Duration.ofMillis(80)),
            grepHint = false,
            onWarning = { pluginId, message ->
                warnings += "$pluginId:$message"
                notified.countDown()
            },
        )
        try {
            detector.watch("leak-unit", pluginLoader, scheduler)
            assertTrue(notified.await(3, TimeUnit.SECONDS), "应在延迟检查中发现存活线程")
            val warning = warnings.single()
            assertTrue(warning.contains("plugin class loader was not reclaimed"), warning)
            assertTrue(warning.contains("unit-leaked-worker"), warning)
            assertTrue(warning.contains("platform thread"), warning)
        } finally {
            leakedThread.interrupt()
            leakedThread.join(1_000)
            detector.close()
        }
    }

    @Test
    fun `延迟检查参数必须包含正的延迟`() {
        assertFailsWith<IllegalArgumentException> {
            PluginLeakDetector(checkDelays = emptyList(), onWarning = { _, _ -> })
        }
        assertFailsWith<IllegalArgumentException> {
            PluginLeakDetector(checkDelays = listOf(Duration.ZERO), onWarning = { _, _ -> })
        }
    }
}
