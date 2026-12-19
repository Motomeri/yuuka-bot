package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginOperationException
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HostShutdownServiceTest {

    @Test
    fun `关闭先取得 draining 准入再异步执行且重复请求被拒绝`() {
        val closed = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        val service = HostShutdownService(
            beginDraining = { true },
            closeAction = {
                closeCalls.incrementAndGet()
                closed.countDown()
            },
        )

        service.requestShutdown()
        assertTrue(closed.await(2, TimeUnit.SECONDS), "关闭动作应在独立线程执行")
        assertEquals(1, closeCalls.get())
        val repeated = assertFailsWith<PluginOperationException> { service.requestShutdown() }
        assertEquals("PLUGIN_BUSY", repeated.code)
        assertEquals(1, closeCalls.get(), "重复请求不得再次关闭")
    }

    @Test
    fun `协调器忙碌时关闭请求返回忙碌且不调度关闭线程`() {
        val service = HostShutdownService(beginDraining = { false }, closeAction = { error("must not close") })

        val error = assertFailsWith<PluginOperationException> { service.requestShutdown() }

        assertEquals("PLUGIN_BUSY", error.code)
        assertTrue(error.retryAfter)
    }
}
