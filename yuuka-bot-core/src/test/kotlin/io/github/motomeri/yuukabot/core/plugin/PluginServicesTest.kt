package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.sdk.web.PluginWebRoutes
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun `作用域关闭自动注销全局事件订阅且关闭后的新订阅立即失效`() {
        val global = EventBusImpl()
        val registry = PluginExtensionRegistry(global, PluginWebRegistry())
        val scope = registry.open("sub-unit", "/", emptyList(), javaClass.classLoader)
        val before = AtomicInteger()
        scope.eventBus.subscribe(HostReadyEvent::class.java) { before.incrementAndGet() }

        global.publish(HostReadyEvent())
        assertEquals(1, before.get())
        registry.revoke("sub-unit")
        global.publish(HostReadyEvent())
        assertEquals(1, before.get(), "卸载后旧监听器不得再收到全局事件")

        val afterClose = AtomicInteger()
        val late = scope.eventBus.subscribe(HostReadyEvent::class.java) { afterClose.incrementAndGet() }
        global.publish(HostReadyEvent())
        assertEquals(0, afterClose.get(), "作用域关闭后登记的新订阅必须立即关闭")
        late.close()
    }

    @Test
    fun `作用域 quiesce 阻止新监听回调并等待已开始的同步回调`() {
        val global = EventBusImpl()
        val registry = PluginExtensionRegistry(global, PluginWebRegistry())
        val scope = registry.open("event-quiesce", "/", emptyList(), javaClass.classLoader)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        try {
            scope.eventBus.subscribe(HostReadyEvent::class.java) {
                calls.incrementAndGet()
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            val publisher = Thread.ofPlatform().start { global.publish(HostReadyEvent()) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val quiesceDone = CountDownLatch(1)
            val warnings = java.util.concurrent.atomic.AtomicReference<List<String>>()
            Thread.ofPlatform().start {
                warnings.set(scope.quiesce(Duration.ofMillis(800)))
                quiesceDone.countDown()
            }
            assertTrue(!quiesceDone.await(100, TimeUnit.MILLISECONDS), "旧回调未返回不得判定空闲")
            global.publish(HostReadyEvent())
            assertEquals(1, calls.get(), "quiesce 后新事件不得再进入旧插件监听器")
            release.countDown()
            publisher.join(1_000)
            assertTrue(quiesceDone.await(2, TimeUnit.SECONDS))
            assertTrue(warnings.get().isEmpty(), "回调退出后 quiesce 应成功: ${warnings.get()}")
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            registry.revoke("event-quiesce")
        }
    }

    @Test
    fun `同键队列在准入时占名且 quiesce 等待所有已受理任务完成`() {
        val scheduler = PluginSchedulerImpl("serial-quiesce")
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val completed = AtomicInteger()
        val allCompleted = CountDownLatch(3)
        try {
            repeat(3) { index ->
                scheduler.executeSerial("same-key") {
                    if (index == 0) {
                        firstStarted.countDown()
                        releaseFirst.await(2, TimeUnit.SECONDS)
                    }
                    completed.incrementAndGet()
                    allCompleted.countDown()
                }
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            assertEquals(3, scheduler.activeTaskCount, "排队中的已受理任务也必须计入在途")
            scheduler.beginQuiesce()
            val returned = CountDownLatch(1)
            val idleResult = AtomicBoolean(false)
            val waiter = Thread.ofPlatform().name("quiesce-waiter").start {
                idleResult.set(scheduler.awaitIdle(Duration.ofMillis(200)))
                returned.countDown()
            }
            assertTrue(!returned.await(100, TimeUnit.MILLISECONDS), "首个任务未完成前不得判定空闲")
            releaseFirst.countDown()
            assertTrue(allCompleted.await(2, TimeUnit.SECONDS), "已受理的排队任务应全部执行")
            assertTrue(returned.await(2, TimeUnit.SECONDS))
            waiter.join(1_000)
            assertTrue(idleResult.get())
            assertEquals(3, completed.get())
            assertFailsWith<RejectedExecutionException> {
                scheduler.executeSerial("same-key") { }
            }
        } finally {
            releaseFirst.countDown()
            scheduler.close()
        }
    }

    @Test
    fun `首任务运行期间提交同键任务仍严格串行且 Error 后队列恢复`() {
        val scheduler = PluginSchedulerImpl("serial-regression")
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        try {
            scheduler.executeSerial("same") {
                firstStarted.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            scheduler.executeSerial("same") { secondEntered.countDown() }
            assertFalse(secondEntered.await(100, TimeUnit.MILLISECONDS), "首任务未结束不得并发进入同键任务")
            releaseFirst.countDown()
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            assertTrue(scheduler.awaitIdle(Duration.ofSeconds(1)))

            val afterError = CountDownLatch(1)
            scheduler.executeSerial("error-key") { throw AssertionError("serial error") }
            scheduler.executeSerial("error-key") { afterError.countDown() }
            assertTrue(afterError.await(2, TimeUnit.SECONDS), "AssertionError 后已排队任务必须继续")
            assertTrue(scheduler.awaitIdle(Duration.ofSeconds(1)))
        } finally {
            releaseFirst.countDown()
            scheduler.close()
        }
    }

    @Test
    fun `运行中 cancel 快速中断任务且自取消不提前释放名额`() {
        val scheduler = PluginSchedulerImpl("cancel-running")
        val entered = CountDownLatch(1)
        val interruptSeen = CountDownLatch(1)
        val release = AtomicBoolean(false)
        try {
            val future = scheduler.submit {
                entered.countDown()
                while (!release.get()) {
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        interruptSeen.countDown()
                    }
                }
                Unit
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(future.cancel(false), "运行中 cancel(false) 不得报告成功")
            val cancelStart = System.nanoTime()
            assertTrue(future.cancel(true))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart) < 500)
            assertTrue(interruptSeen.await(2, TimeUnit.SECONDS), "运行中任务必须收到 interrupt")
            assertEquals(1, scheduler.activeTaskCount, "任务未退出前名额仍须保留")
            release.set(true)
            assertTrue(scheduler.awaitIdle(Duration.ofSeconds(1)))
            assertEquals(0, scheduler.activeTaskCount)

            val selfEntered = CountDownLatch(1)
            val startGate = CountDownLatch(1)
            val selfRelease = AtomicBoolean(false)
            lateinit var selfFuture: java.util.concurrent.Future<*>
            selfFuture = scheduler.submit {
                startGate.await(2, TimeUnit.SECONDS)
                selfEntered.countDown()
                selfFuture.cancel(true)
                while (!selfRelease.get()) {
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        // 自取消后任务继续运行, 证明 ticket 不可提前归零.
                    }
                }
                Unit
            }
            startGate.countDown()
            assertTrue(selfEntered.await(2, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertEquals(1, scheduler.activeTaskCount, "自取消后仍在运行时名额必须为 1")
            selfRelease.set(true)
            assertTrue(scheduler.awaitIdle(Duration.ofSeconds(1)))
        } finally {
            release.set(true)
            scheduler.close()
        }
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

    @Test
    fun `排队中的 submit 被取消时释放准入名额`() {
        val blockingExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread.ofPlatform().daemon(true).name("scheduler-test-worker").unstarted(runnable)
        }
        val scheduler = PluginSchedulerImpl("cancel-unit", blockingExecutor)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        try {
            val first = scheduler.submit {
                firstStarted.countDown()
                releaseFirst.await(2, TimeUnit.SECONDS)
                1
            }
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            val cancelled = scheduler.submit { 2 }
            assertTrue(cancelled.cancel(false))
            Thread.sleep(50)
            assertEquals(1, scheduler.activeTaskCount, "取消未开始的排队任务后只能剩首个运行任务")
            releaseFirst.countDown()
            first.get(2, TimeUnit.SECONDS)
            assertTrue(scheduler.awaitIdle(Duration.ofSeconds(1)))
            assertEquals(0, scheduler.activeTaskCount)
        } finally {
            releaseFirst.countDown()
            scheduler.close()
        }
    }
}
