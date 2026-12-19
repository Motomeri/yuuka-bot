package io.github.motomeri.yuukabot.core.event

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.EventListener
import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EventBusImplTest {

    private val bus = EventBusImpl()

    @Test
    fun `监听器按优先级降序且同级保持订阅顺序执行`() {
        val calls = mutableListOf<String>()

        bus.subscribe(HostReadyEvent::class.java, -1) { calls += "low" }
        bus.subscribe(HostReadyEvent::class.java, 10) { calls += "high-first" }
        bus.subscribe(HostReadyEvent::class.java, 10) { calls += "high-second" }
        bus.subscribe(HostReadyEvent::class.java) { calls += "default" }

        bus.publish(HostReadyEvent())

        assertEquals(
            listOf("high-first", "high-second", "default", "low"),
            calls,
        )
    }

    @Test
    fun `只向类型兼容的监听器分发`() {
        val hostReadyCalls = AtomicInteger()
        val allEvents = mutableListOf<BotEvent>()
        val otherTypeCalls = AtomicInteger()

        bus.subscribe(HostReadyEvent::class.java) { hostReadyCalls.incrementAndGet() }
        bus.subscribe(BotEvent::class.java) { allEvents += it }
        bus.subscribe(OtherEvent::class.java) { otherTypeCalls.incrementAndGet() }

        val ready = HostReadyEvent()
        bus.publish(ready)

        assertEquals(1, hostReadyCalls.get())
        assertEquals(listOf<BotEvent>(ready), allEvents)
        assertEquals(0, otherTypeCalls.get())
    }

    @Test
    fun `重复订阅同一监听器会分别收到事件`() {
        val calls = AtomicInteger()
        val listener = EventListener<HostReadyEvent> { calls.incrementAndGet() }

        bus.subscribe(HostReadyEvent::class.java, listener = listener)
        bus.subscribe(HostReadyEvent::class.java, listener = listener)
        bus.publish(HostReadyEvent())

        assertEquals(2, calls.get())
    }

    @Test
    fun `单个监听器异常被隔离且后续监听器继续执行`() {
        val calls = mutableListOf<String>()

        bus.subscribe(HostReadyEvent::class.java, 100) {
            calls += "throwing"
            throw IllegalStateException("listener failed")
        }
        bus.subscribe(BotEvent::class.java, 50) { calls += "global" }
        bus.subscribe(HostReadyEvent::class.java) { calls += "normal" }

        bus.publish(HostReadyEvent())

        assertEquals(listOf("throwing", "global", "normal"), calls)
    }

    @Test
    fun `监听器抛出 Error 会向上传播且后续监听器不执行`() {
        val calls = mutableListOf<String>()
        bus.subscribe(HostReadyEvent::class.java, 10) {
            calls += "fatal"
            throw AssertionError("fatal listener error")
        }
        bus.subscribe(HostReadyEvent::class.java) { calls += "after" }

        val error = assertFailsWith<AssertionError> {
            bus.publish(HostReadyEvent())
        }

        assertEquals("fatal listener error", error.message)
        assertEquals(listOf("fatal"), calls)
    }

    @Test
    fun `监听器中断会恢复中断标志并结束本次分发`() {
        val calls = mutableListOf<String>()
        bus.subscribe(HostReadyEvent::class.java, 10) {
            calls += "interrupted"
            throw InterruptedException("listener interrupted")
        }
        bus.subscribe(HostReadyEvent::class.java) { calls += "after" }

        try {
            bus.publish(HostReadyEvent())

            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("interrupted"), calls)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `取消订阅立即生效且重复关闭无害`() {
        val calls = AtomicInteger()
        val subscription = bus.subscribe(HostReadyEvent::class.java) {
            calls.incrementAndGet()
        }

        bus.publish(HostReadyEvent())
        subscription.close()
        subscription.close()
        bus.publish(HostReadyEvent())

        assertEquals(1, calls.get())
    }

    @Test
    fun `分发期间取消尚未执行的监听器会阻止本次投递`() {
        val calls = mutableListOf<String>()
        lateinit var second: io.github.motomeri.yuukabot.api.event.Subscription

        bus.subscribe(HostReadyEvent::class.java, 10) {
            calls += "first"
            second.close()
        }
        second = bus.subscribe(HostReadyEvent::class.java) { calls += "second" }
        bus.subscribe(HostReadyEvent::class.java, -10) { calls += "third" }

        bus.publish(HostReadyEvent())

        assertEquals(listOf("first", "third"), calls)
    }

    @Test
    fun `分发期间新增的订阅仅接收后续事件`() {
        val calls = AtomicInteger()
        var subscribed = false

        bus.subscribe(HostReadyEvent::class.java, 10) {
            if (!subscribed) {
                subscribed = true
                bus.subscribe(HostReadyEvent::class.java) { calls.incrementAndGet() }
            }
        }

        bus.publish(HostReadyEvent())
        assertEquals(0, calls.get())

        bus.publish(HostReadyEvent())
        assertEquals(1, calls.get())
    }

    @Test
    fun `并发发布不会丢失或重复调用监听器`() {
        val publisherCount = 8
        val eventsPerPublisher = 250
        val expected = publisherCount * eventsPerPublisher
        val received = AtomicInteger()
        val pool = Executors.newFixedThreadPool(publisherCount)
        val ready = CountDownLatch(publisherCount)
        val start = CountDownLatch(1)

        bus.subscribe(HostReadyEvent::class.java) { received.incrementAndGet() }

        repeat(publisherCount) {
            pool.execute {
                ready.countDown()
                start.await()
                repeat(eventsPerPublisher) {
                    bus.publish(HostReadyEvent())
                }
            }
        }

        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(expected, received.get())
    }

    private data class OtherEvent(
        override val typeId: NamespacedIdentifier =
            NamespacedIdentifier("test", "other"),
        override val occurredAt: Instant = Instant.EPOCH,
    ) : BotEvent
}
