package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.testsupport.FakeBotAdapter
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BotRegistryTest {

    private val clock = MutableClock()
    private val eventBus = EventBusImpl()
    private val registry = BotRegistry(eventBus, clock)
    private val onlineEvents = mutableListOf<BotOnlineEvent>()
    private val offlineEvents = mutableListOf<BotOfflineEvent>()

    private val alice = BotId.parse("qq:10001")
    private val bob = BotId.parse("qq:10002")

    init {
        eventBus.subscribe(BotOnlineEvent::class.java) { onlineEvents += it }
        eventBus.subscribe(BotOfflineEvent::class.java) { offlineEvents += it }
    }

    @Test
    fun `新连接注册 Bot 时记录完整元数据并发布上线事件`() {
        val adapter = FakeBotAdapter()
        val connection = registry.openConnection("adapter-qq", adapter) {}

        connection.registerBot(alice, "Yuuka")

        val info = assertNotNull(registry.binding(alice)).info
        assertEquals(alice, info.botId)
        assertEquals("qq", info.platform)
        assertEquals("Yuuka", info.displayName)
        assertTrue(info.online)
        assertEquals("adapter-qq", info.adapterPluginId)
        assertEquals(connection.connectionId, info.connectionId)
        assertEquals(adapter.capabilities, info.capabilities)
        assertEquals(clock.instant(), info.connectedAt)
        assertEquals(listOf(BotOnlineEvent(alice, clock.instant())), onlineEvents)
        assertTrue(offlineEvents.isEmpty())
    }

    @Test
    fun `同一身份重连更新名称能力与连接时间但保持 BotId`() {
        val adapter = FakeBotAdapter()
        val connection = registry.openConnection("adapter-qq", adapter) {}
        connection.registerBot(alice, "Old")
        val firstConnectedAt = clock.instant()

        clock.advance(Duration.ofSeconds(30))
        val newCapabilities = AdapterCapabilities(setOf(NamespacedIdentifier("common", "text")))
        adapter.capabilities = newCapabilities
        connection.registerBot(alice, "New")

        val info = assertNotNull(registry.binding(alice)).info
        assertEquals(alice, info.botId)
        assertEquals("New", info.displayName)
        assertEquals(newCapabilities, info.capabilities)
        assertEquals(firstConnectedAt.plusSeconds(30), info.connectedAt)
        assertEquals(1, onlineEvents.size)
        assertTrue(offlineEvents.isEmpty())
    }

    @Test
    fun `注册时保存独立的能力集合快照`() {
        val adapter = FakeBotAdapter()
        val connection = registry.openConnection("adapter-qq", adapter) {}
        val mutableSegments = mutableSetOf<NamespacedIdentifier>(
            NamespacedIdentifier("common", "text"),
        )
        adapter.capabilities = AdapterCapabilities(supportedSegments = mutableSegments)
        connection.registerBot(alice, "Yuuka")

        mutableSegments += NamespacedIdentifier("common", "at")

        val snapshot = assertNotNull(registry.binding(alice)).info.capabilities
        assertEquals(setOf(NamespacedIdentifier("common", "text")), snapshot.supportedSegments)
    }

    @Test
    fun `注销把 Bot 标记离线并发布事件后同一身份可重连`() {
        val adapter = FakeBotAdapter()
        val connection = registry.openConnection("adapter-qq", adapter) {}
        connection.registerBot(alice, "Yuuka")
        clock.advance(Duration.ofSeconds(5))

        connection.unregisterBot(alice)

        val offlineInfo = assertNotNull(registry.binding(alice)).info
        assertFalse(offlineInfo.online)
        assertEquals(1, offlineEvents.size)
        assertEquals(alice, offlineEvents.single().botId)
        assertNull(offlineEvents.single().reason)
        assertEquals(clock.instant(), offlineEvents.single().occurredAt)
        assertTrue(registry.onlineBotInfos().isEmpty())

        clock.advance(Duration.ofSeconds(5))
        connection.registerBot(alice, "Yuuka")

        val onlineInfo = assertNotNull(registry.binding(alice)).info
        assertTrue(onlineInfo.online)
        assertEquals(clock.instant(), onlineInfo.connectedAt)
        assertEquals(2, onlineEvents.size)
        assertEquals(clock.instant(), onlineEvents.last().occurredAt)

        connection.unregisterBot(alice)
        connection.unregisterBot(alice)
        assertEquals(2, offlineEvents.size)
    }

    @Test
    fun `不同连接或适配器注册同一 BotId 时拒绝后来者并保持原注册`() {
        val originalAdapter = FakeBotAdapter()
        val original = registry.openConnection("adapter-qq", originalAdapter) {}
        original.registerBot(alice, "Original")

        val otherAdapter = FakeBotAdapter()
        val otherConnection = registry.openConnection("adapter-qq", otherAdapter) {}
        otherConnection.registerBot(alice, "Intruder")
        val otherPluginConnection = registry.openConnection("another-plugin", otherAdapter) {}
        otherPluginConnection.registerBot(alice, "Intruder")

        val info = assertNotNull(registry.binding(alice)).info
        assertEquals("Original", info.displayName)
        assertEquals(original.connectionId, info.connectionId)
        assertEquals("adapter-qq", info.adapterPluginId)
        assertEquals(1, onlineEvents.size)

        otherConnection.unregisterBot(alice)
        otherConnection.close()
        assertTrue(assertNotNull(registry.binding(alice)).info.online)
        assertFalse(registry.isOwnedBy(alice, "adapter-qq", otherConnection.connectionId))
        assertTrue(offlineEvents.isEmpty())
    }

    @Test
    fun `拒绝命名空间不匹配与空白显示名的注册`() {
        val adapter = FakeBotAdapter(platform = "qq")
        val connection = registry.openConnection("adapter-qq", adapter) {}

        connection.registerBot(BotId.parse("discord:10001"), "Wrong platform")
        connection.registerBot(alice, "   ")

        assertNull(registry.binding(BotId.parse("discord:10001")))
        assertNull(registry.binding(alice))
        assertTrue(onlineEvents.isEmpty())
    }

    @Test
    fun `无效的平台或插件 ID 不能建立连接`() {
        val adapter = FakeBotAdapter(platform = "INVALID")

        assertFailsWith<IllegalArgumentException> {
            registry.openConnection("adapter-qq", adapter) {}
        }
        assertFailsWith<IllegalArgumentException> {
            registry.openConnection(" ", FakeBotAdapter()) {}
        }
    }

    @Test
    fun `关闭连接注销该身份的全部 Bot 且仅第一次发布事件`() {
        val adapter = FakeBotAdapter()
        val connection = registry.openConnection("adapter-qq", adapter) {}
        connection.registerBot(alice, "Alice")
        connection.registerBot(bob, "Bob")
        clock.advance(Duration.ofSeconds(1))

        connection.close()
        val firstOffline = clock.instant()
        connection.close()

        assertEquals(2, offlineEvents.size)
        assertEquals(setOf(alice, bob), offlineEvents.map { it.botId }.toSet())
        assertTrue(offlineEvents.all { it.reason == "connection closed" })
        assertTrue(offlineEvents.all { it.occurredAt == firstOffline })
        assertTrue(registry.onlineBotInfos().isEmpty())
        assertTrue(registry.binding(alice)!!.info.online.not())

        connection.registerBot(alice, "Again")
        connection.unregisterBot(alice)
        assertTrue(offlineEvents.size == 2)
        assertFalse(registry.binding(alice)!!.info.online)
    }

    @Test
    fun `关闭连接只影响自己的 Bot 与其它连接互不干扰`() {
        val first = registry.openConnection("adapter-qq", FakeBotAdapter()) {}
        val second = registry.openConnection("adapter-qq", FakeBotAdapter()) {}
        first.registerBot(alice, "Alice")
        second.registerBot(bob, "Bob")

        first.close()

        assertFalse(registry.binding(alice)!!.info.online)
        assertTrue(registry.binding(bob)!!.info.online)
        assertEquals(listOf(bob), registry.onlineBotInfos().map { it.botId })
        assertEquals(listOf(bob), registry.onlineBotInfos("qq").map { it.botId })
        assertTrue(registry.onlineBotInfos("discord").isEmpty())
    }

    @Test
    fun `同一 BotId 并发注册只有第一个身份成功`() {
        val connectionA = registry.openConnection("adapter-qq", FakeBotAdapter()) {}
        val connectionB = registry.openConnection("adapter-qq", FakeBotAdapter()) {}
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        pool.execute {
            ready.countDown()
            start.await()
            connectionA.registerBot(alice, "A")
        }
        pool.execute {
            ready.countDown()
            start.await()
            connectionB.registerBot(alice, "B")
        }

        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        val winner = assertNotNull(registry.binding(alice)).info
        assertTrue(winner.connectionId == connectionA.connectionId || winner.connectionId == connectionB.connectionId)
        assertEquals(1, onlineEvents.size)
        assertEquals(1, registry.onlineBotInfos().size)
    }

    @Test
    fun `连接 ID 唯一且重连后保留原身份`() {
        val registry = BotRegistry(eventBus, clock)
        val adapter = FakeBotAdapter()
        val first = registry.openConnection("adapter-qq", adapter) {}
        val second = registry.openConnection("adapter-qq", adapter) {}

        assertNotEquals(first.connectionId, second.connectionId)
        first.registerBot(alice, "Alice")
        first.close()
        first.registerBot(alice, "Alice")

        assertEquals(first.connectionId, registry.binding(alice)!!.info.connectionId)
    }
}
