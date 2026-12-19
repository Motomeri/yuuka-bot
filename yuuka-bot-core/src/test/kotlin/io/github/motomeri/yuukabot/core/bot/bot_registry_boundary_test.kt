package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.EventListener
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.event.Subscription
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BotRegistryBoundaryTest {

    @Test
    fun `并发注册与关闭时上线和离线事件保持状态转换顺序`() {
        val bus = BlockingOnlineEventBus()
        val registry = BotRegistry(bus)
        val connection = registry.openConnection("it-adapter", DummyAdapter()) { }
        val registerThread = Thread.ofPlatform().start { connection.registerBot(TEST_BOT, "Bot") }
        assertTrue(bus.onlineEntered.await(2, TimeUnit.SECONDS))
        val closeThread = Thread.ofPlatform().start { connection.close() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (registry.onlineBotInfos("test").isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(registry.onlineBotInfos("test").isEmpty(), "关闭应先原子移除绑定")
        assertEquals(listOf<Class<*>>(BotOnlineEvent::class.java), bus.published.map { it.javaClass })
        bus.releaseOnline.countDown()
        registerThread.join(2_000)
        closeThread.join(2_000)
        assertFalse(registerThread.isAlive || closeThread.isAlive)
        assertEquals(
            listOf<Class<*>>(BotOnlineEvent::class.java, BotOfflineEvent::class.java),
            bus.published.map { it.javaClass },
        )
    }

    @Test
    fun `旧连接发布与租约回收原子串行且接管后的旧事件被拒绝`() {
        val registry = BotRegistry(EventBusImpl())
        val oldPublishEntered = CountDownLatch(1)
        val releaseOldPublish = CountDownLatch(1)
        val oldPublishCalls = java.util.concurrent.atomic.AtomicInteger()
        val old = registry.openConnection("old-adapter", DummyAdapter()) {
            oldPublishCalls.incrementAndGet()
            oldPublishEntered.countDown()
            releaseOldPublish.await(2, TimeUnit.SECONDS)
        }
        old.registerBot(TEST_BOT, "Old")
        val event = MessageEvent(
            sourceBotId = TEST_BOT,
            target = MessageTarget.Private(UserId.parse("test:42")),
            message = Message(listOf(TextSegment("hello"))),
            messageId = null,
            senderId = UserId.parse("test:99"),
            senderName = "Sender",
        )
        val publisher = Thread.ofPlatform().start { old.publish(event) }
        assertTrue(oldPublishEntered.await(2, TimeUnit.SECONDS))
        val closer = Thread.ofPlatform().start { registry.releasePlugin("old-adapter") }
        Thread.sleep(100)
        assertTrue(closer.isAlive, "租约回收必须等待已通过归属检查的旧连接入队完成")
        releaseOldPublish.countDown()
        publisher.join(2_000)
        closer.join(2_000)
        assertEquals(1, oldPublishCalls.get())

        val replacement = registry.openConnection("new-adapter", DummyAdapter()) { }
        replacement.registerBot(TEST_BOT, "New")
        assertEquals("new-adapter", registry.onlineBotInfos("test").single().adapterPluginId)
        old.publish(event)
        assertEquals(1, oldPublishCalls.get(), "关闭/接管后的旧连接发布必须被拒绝")
        replacement.close()
    }

    private class BlockingOnlineEventBus : EventBus {
        private val delegate = EventBusImpl()
        val published = CopyOnWriteArrayList<BotEvent>()
        val onlineEntered = CountDownLatch(1)
        val releaseOnline = CountDownLatch(1)
        private val blocked = AtomicBoolean(false)

        override fun <T : BotEvent> subscribe(
            type: Class<T>,
            priority: Int,
            listener: EventListener<T>,
        ): Subscription = delegate.subscribe(type, priority, listener)

        override fun publish(event: BotEvent) {
            published += event
            if (event is BotOnlineEvent && blocked.compareAndSet(false, true)) {
                onlineEntered.countDown()
                releaseOnline.await(2, TimeUnit.SECONDS)
            }
            delegate.publish(event)
        }
    }

    private class DummyAdapter : BotAdapter {
        override val platform: String = "test"
        override val capabilities: AdapterCapabilities = AdapterCapabilities(emptySet())
        override fun start(host: io.github.motomeri.yuukabot.api.adapter.AdapterHost) = Unit
        override fun checkSend(botId: BotId, target: MessageTarget): SendCheck = SendCheck.Allowed
        override fun send(botId: BotId, target: MessageTarget, message: Message): SendResult =
            SendResult.Sent(null)
        override fun close() = Unit
    }

    private companion object {
        private val TEST_BOT: BotId = BotId.parse("test:1001")
    }
}
