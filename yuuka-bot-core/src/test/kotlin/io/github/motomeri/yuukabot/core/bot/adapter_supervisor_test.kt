package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.AdapterHost
import io.github.motomeri.yuukabot.api.adapter.AdapterProvider
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdapterSupervisorTest {

    @Test
    fun `启动提供者会注册 Bot 停止会关闭适配器连接并释放租约`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(factory(registry), registry)
        val adapter = FakeAdapter()

        supervisor.start("it-adapter", mapOf("provider" to AdapterProvider { adapter }))

        assertEquals(1, supervisor.activeCount("it-adapter"))
        assertNotNull(adapter.host)
        assertEquals(listOf(TEST_BOT), registry.onlineBotInfos("test").map { it.botId })
        val blocked = registry.openConnection("other-adapter", FakeAdapter()) { }
        blocked.registerBot(TEST_BOT, "Other")
        assertTrue(
            registry.onlineBotInfos("test").none { it.adapterPluginId == "other-adapter" },
            "租约未释放前其它插件不能抢占 BotId",
        )
        blocked.close()

        supervisor.stop("it-adapter")

        assertTrue(adapter.closed)
        assertEquals(0, supervisor.activeCount("it-adapter"))
        assertTrue(registry.onlineBotInfos("test").isEmpty())
        val replacement = registry.openConnection("other-adapter", FakeAdapter()) { }
        replacement.registerBot(TEST_BOT, "Replacement")
        assertEquals("other-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        replacement.close()
    }

    @Test
    fun `任一提供者启动失败时逆序清理并释放已注册 Bot 的租约`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(factory(registry), registry)
        val first = FakeAdapter()
        val failing = FakeAdapter(failStart = true)
        val providers = linkedMapOf(
            "first" to AdapterProvider { first },
            "failing" to AdapterProvider { failing },
            "never" to AdapterProvider { error("must not be created after failure") },
        )

        assertFailsWith<IllegalStateException> {
            supervisor.start("it-adapter", providers)
        }

        assertTrue(first.closed, "已成功启动的前序适配器也必须关闭")
        assertTrue(failing.closed, "启动失败的适配器本身也必须关闭")
        assertEquals(0, supervisor.activeCount("it-adapter"))
        assertTrue(registry.onlineBotInfos("test").isEmpty())
        val replacement = registry.openConnection("other-adapter", FakeAdapter()) { }
        replacement.registerBot(TEST_BOT, "Replacement")
        assertEquals("other-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        replacement.close()
    }

    @Test
    fun `关闭抛 AssertionError 不阻止连接关闭与租约释放`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(factory(registry), registry)
        val adapter = FakeAdapter(failClose = true)
        supervisor.start("it-adapter", mapOf("provider" to AdapterProvider { adapter }))

        supervisor.stop("it-adapter")

        assertTrue(registry.onlineBotInfos("test").isEmpty())
        val replacement = registry.openConnection("other-adapter", FakeAdapter()) { }
        replacement.registerBot(TEST_BOT, "Replacement")
        assertEquals("other-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        replacement.close()
    }

    @Test
    fun `适配器启动超时被隔离并关闭适配器与连接释放租约`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(
            factory(registry),
            registry,
            startTimeout = Duration.ofMillis(100),
        )
        val adapter = FakeAdapter(blockStartUntilClose = true)

        val error = assertFailsWith<IllegalStateException> {
            supervisor.start("it-adapter", mapOf("slow" to AdapterProvider { adapter }))
        }

        assertTrue(error.message!!.contains("timed out"))
        assertTrue(adapter.closed, "超时后必须尝试关闭适配器以解除阻塞")
        assertEquals(0, supervisor.activeCount("it-adapter"))
        val replacement = registry.openConnection("other-adapter", FakeAdapter()) { }
        replacement.registerBot(TEST_BOT, "Replacement")
        assertEquals("other-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        replacement.close()
    }

    @Test
    fun `适配器 close 永不返回时有界等待并照常关闭连接与释放租约`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(
            factory(registry),
            registry,
            closeTimeout = Duration.ofMillis(120),
        )
        val adapter = FakeAdapter(blockCloseUntilReleased = true)
        supervisor.start("it-adapter", mapOf("provider" to AdapterProvider { adapter }))
        val startedAt = System.nanoTime()

        supervisor.stop("it-adapter")

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue(elapsedMs < 1_000, "close 不得把生命周期锁拖到无界: ${elapsedMs}ms")
        assertEquals(0, supervisor.activeCount("it-adapter"))
        assertTrue(registry.onlineBotInfos("test").isEmpty())
        val replacement = registry.openConnection("other-adapter", FakeAdapter()) { }
        replacement.registerBot(TEST_BOT, "Replacement")
        assertEquals("other-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        replacement.close()
        adapter.releaseBlockedClose()
    }

    @Test
    fun `忽略中断且 close 不解除阻塞的启动线程仍被隔离直到实际退出`() {
        val registry = BotRegistry(EventBusImpl())
        val supervisor = AdapterSupervisor(
            factory(registry),
            registry,
            startTimeout = Duration.ofMillis(80),
            closeTimeout = Duration.ofMillis(120),
            startCancellationGrace = Duration.ofMillis(50),
        )
        val adapter = FakeAdapter(ignoreInterruptStart = true)

        val error = assertFailsWith<IllegalStateException> {
            supervisor.start("it-adapter", mapOf("stubborn" to AdapterProvider { adapter }))
        }

        assertTrue(error.message!!.contains("quarantined"))
        assertTrue(adapter.closed)
        assertTrue(supervisor.quarantinedStartCount() >= 1, "仍需监督尚未退出的启动线程")
        assertTrue(registry.onlineBotInfos("test").isEmpty())
        adapter.releaseBlockedStart()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (supervisor.quarantinedStartCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(0, supervisor.quarantinedStartCount(), "启动线程迟到退出后监督应收敛")
        assertTrue(registry.onlineBotInfos("test").isEmpty(), "迟到注册必须被已关闭连接拒绝")
    }

    @Test
    fun `零宽限与调用线程预中断的顽固启动仍进入隔离监督`() {
        for (preInterrupt in listOf(false, true)) {
            val registry = BotRegistry(EventBusImpl())
            val supervisor = AdapterSupervisor(
                factory(registry), registry,
                startTimeout = Duration.ofMillis(60),
                closeTimeout = Duration.ofMillis(100),
                startCancellationGrace = Duration.ZERO,
            )
            val adapter = FakeAdapter(ignoreInterruptStart = true)
            if (preInterrupt) Thread.currentThread().interrupt()
            try {
                if (preInterrupt) {
                    assertFailsWith<InterruptedException> {
                        supervisor.start("it-adapter", mapOf("stubborn" to AdapterProvider { adapter }))
                    }
                    assertTrue(Thread.interrupted(), "抛出前必须恢复调用线程中断标志")
                } else {
                    assertFailsWith<IllegalStateException> {
                        supervisor.start("it-adapter", mapOf("stubborn" to AdapterProvider { adapter }))
                    }
                }
                assertTrue(supervisor.quarantinedStartCount() >= 1)
                adapter.releaseBlockedStart()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (supervisor.quarantinedStartCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
                assertEquals(0, supervisor.quarantinedStartCount())
            } finally {
                Thread.interrupted()
                adapter.releaseBlockedStart()
                adapter.releaseBlockedClose()
            }
        }
    }

    private fun factory(registry: BotRegistry): BotConnectionFactory = object : BotConnectionFactory {
        override fun open(owner: AdapterOwner, adapter: BotAdapter): BotConnection =
            registry.openConnection(owner.pluginId, adapter) { }
    }

    private class FakeAdapter(
        private val failStart: Boolean = false,
        private val failClose: Boolean = false,
        private val blockStartUntilClose: Boolean = false,
        private val blockCloseUntilReleased: Boolean = false,
        private val ignoreInterruptStart: Boolean = false,
    ) : BotAdapter {
        override val platform: String = "test"
        override val capabilities: AdapterCapabilities = AdapterCapabilities(emptySet())
        var closed = false
        var host: AdapterHost? = null
        private val release = CountDownLatch(1)
        private val releaseClose = CountDownLatch(1)
        private val releaseStubbornStart = CountDownLatch(1)

        override fun start(host: AdapterHost) {
            this.host = host
            if (ignoreInterruptStart) {
                while (releaseStubbornStart.count > 0) {
                    try {
                        releaseStubbornStart.await()
                    } catch (_: InterruptedException) {
                        // 故意忽略中断且不依赖 close, 模拟不配合的平台 SDK.
                    }
                }
                host.registerBot(TEST_BOT, "Late Bot")
                return
            }
            if (blockStartUntilClose) {
                release.await(2, java.util.concurrent.TimeUnit.SECONDS)
                return
            }
            host.registerBot(TEST_BOT, "Test Bot")
            if (failStart) throw IllegalStateException("adapter start failed")
        }

        override fun checkSend(botId: BotId, target: MessageTarget): SendCheck = SendCheck.Allowed

        override fun send(botId: BotId, target: MessageTarget, message: Message): SendResult =
            SendResult.Sent(null)

        override fun close() {
            closed = true
            release.countDown()
            if (blockCloseUntilReleased) {
                while (releaseClose.count > 0) {
                    try {
                        releaseClose.await()
                    } catch (_: InterruptedException) {
                        // 模拟 close 自身无限阻塞, 由监督者的有界等待隔离.
                    }
                }
            }
            if (failClose) throw AssertionError("adapter close failed")
            host?.unregisterBot(TEST_BOT)
        }

        fun releaseBlockedClose() = releaseClose.countDown()

        fun releaseBlockedStart() = releaseStubbornStart.countDown()
    }

    private companion object {
        private val TEST_BOT: BotId = BotId.parse("test:1001")
    }
}
