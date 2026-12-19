package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PluginServicesTest {

    @Test
    fun `作用域事件总线让全局事件只到一次且私有事件不泄露`() {
        val global = EventBusImpl()
        val scoped = ScopedEventBus(global, EventBusImpl())
        val scopedCount = AtomicInteger()
        val externalCount = AtomicInteger()
        val externalSubscription = global.subscribe(HostReadyEvent::class.java) { externalCount.incrementAndGet() }
        val scopedSubscription = scoped.subscribe(HostReadyEvent::class.java) { scopedCount.incrementAndGet() }

        scoped.publish(HostReadyEvent())
        assertEquals(1, scopedCount.get())
        assertEquals(1, externalCount.get())

        scoped.publishPrivate(HostReadyEvent())
        assertEquals(2, scopedCount.get())
        assertEquals(1, externalCount.get())

        scopedSubscription.close()
        scopedSubscription.close()
        scoped.publish(HostReadyEvent())
        scoped.publishPrivate(HostReadyEvent())
        assertEquals(2, scopedCount.get())
        assertEquals(2, externalCount.get())
        externalSubscription.close()
    }

    @Test
    fun `调度器支持返回值、同键串行、周期任务与关闭后拒绝`() {
        val scheduler = PluginSchedulerImpl("scheduler-unit")
        try {
            val submitted = scheduler.submit { 42 }
            assertEquals(42, submitted.get(2, TimeUnit.SECONDS))

            val executed = CountDownLatch(1)
            scheduler.execute { executed.countDown() }
            assertTrue(executed.await(2, TimeUnit.SECONDS))

            val order = Collections.synchronizedList(mutableListOf<Int>())
            val serialDone = CountDownLatch(100)
            for (index in 0 until 100) {
                scheduler.executeSerial("ordered-key") {
                    order += index
                    serialDone.countDown()
                }
            }
            assertTrue(serialDone.await(5, TimeUnit.SECONDS))
            assertEquals((0 until 100).toList(), order.toList())

            val periodicTicks = AtomicInteger()
            val ticks = CountDownLatch(3)
            val subscription = scheduler.scheduleAtFixedRate(
                Duration.ZERO,
                Duration.ofMillis(10),
            ) {
                periodicTicks.incrementAndGet()
                ticks.countDown()
            }
            assertTrue(ticks.await(3, TimeUnit.SECONDS))
            subscription.close()
            subscription.close()
            assertTrue(periodicTicks.get() >= 3)
        } finally {
            scheduler.close()
            scheduler.close()
        }

        assertFailsWith<RejectedExecutionException> { scheduler.execute { } }
        assertFailsWith<RejectedExecutionException> { scheduler.submit { 1 } }
        assertFailsWith<RejectedExecutionException> {
            scheduler.scheduleAtFixedRate(Duration.ZERO, Duration.ofMillis(10)) { }
        }
    }

    @Test
    fun `调度器参数校验周期必须为正`() {
        val scheduler = PluginSchedulerImpl("scheduler-validation")
        try {
            assertFailsWith<IllegalArgumentException> {
                scheduler.scheduleAtFixedRate(Duration.ZERO, Duration.ZERO) { }
            }
            assertFailsWith<IllegalArgumentException> {
                scheduler.scheduleAtFixedRate(Duration.ofMillis(-1), Duration.ofMillis(1)) { }
            }
        } finally {
            scheduler.close()
        }
    }
}
