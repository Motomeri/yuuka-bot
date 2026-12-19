package io.github.motomeri.yuukabot.host

import io.github.motomeri.yuukabot.api.adapter.AdapterCapabilities
import io.github.motomeri.yuukabot.api.adapter.AdapterHost
import io.github.motomeri.yuukabot.api.adapter.BotAdapter
import io.github.motomeri.yuukabot.api.bot.BotBus
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.SendCheck
import io.github.motomeri.yuukabot.api.bot.SendResult
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.BotOfflineEvent
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.bot.AdapterOwner
import io.github.motomeri.yuukabot.core.bot.BotConnection
import io.github.motomeri.yuukabot.core.bot.BotConnectionFactory
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 只使用公共契约与受信连接工厂的参考适配器集成测试.
 *
 * 该测试位于 host, 不引用 core 的注册表, 管线或任何 internal 实现, 用来固定未来插件管理器
 * 可消费的窄接入边界.
 */
@SpringBootTest(
    properties = ["yuuka.auth.token=test-only-token"],
    classes = [
        YuukaBotApplication::class,
        YuukaBotApplicationTests.ProbeConfiguration::class,
    ],
)
class BotConnectionFactoryIntegrationTests {

    @Autowired
    private lateinit var connectionFactory: BotConnectionFactory

    @Autowired
    private lateinit var eventBus: EventBus

    @Autowired
    private lateinit var botBus: BotBus

    @Test
    fun `参考适配器可通过受信工厂注册发布发送并完成关闭后接管`() {
        val owner = AdapterOwner.loadedPlugin("reference-adapter")
        val botId = BotId.parse("qq:50001")
        val target = MessageTarget.Private(UserId.parse("qq:42"))
        val receivedEvents = CopyOnWriteArrayList<MessageEvent>()
        val onlineEvents = CopyOnWriteArrayList<BotOnlineEvent>()
        val offlineEvents = CopyOnWriteArrayList<BotOfflineEvent>()
        val messageReceived = CountDownLatch(1)
        val subscriptions = listOf(
            eventBus.subscribe(MessageEvent::class.java) { event ->
                receivedEvents += event
                messageReceived.countDown()
            },
            eventBus.subscribe(BotOnlineEvent::class.java) { onlineEvents += it },
            eventBus.subscribe(BotOfflineEvent::class.java) { offlineEvents += it },
        )
        var firstConnection: BotConnection? = null
        var replacementConnection: BotConnection? = null

        try {
            val firstAdapter = ReferenceAdapter()
            firstConnection = connectionFactory.open(owner, firstAdapter)
            firstAdapter.start(firstConnection)
            firstConnection.registerBot(botId, "Reference")

            val firstInfo = assertNotNull(botBus.bot(botId))
            assertEquals(owner.pluginId, firstInfo.adapterPluginId)
            assertEquals(firstConnection.connectionId, firstInfo.connectionId)
            awaitTrue { onlineEvents.any { it.botId == botId } }

            val inbound = MessageEvent(
                sourceBotId = botId,
                target = target,
                message = Message.text("ping"),
                messageId = MessageId.parse("qq:in-1"),
                senderId = UserId.parse("qq:42"),
                senderName = "Reference user",
            )
            firstAdapter.host!!.publish(inbound)
            assertTrue(messageReceived.await(5, TimeUnit.SECONDS), "入站事件应进入事件总线")
            assertEquals(listOf(inbound), receivedEvents)

            val sendResult = botBus.sendVia(botId, target, Message.text("pong"))
            assertEquals(
                SendResult.Sent(MessageId.parse("qq:reference-out")),
                sendResult,
            )
            assertEquals(listOf(Message.text("pong")), firstAdapter.sentMessages)

            firstConnection.close()
            firstAdapter.close()
            assertTrue(firstAdapter.closed)
            assertNull(botBus.bot(botId))
            awaitTrue { offlineEvents.any { it.botId == botId && it.reason == "connection closed" } }
            firstConnection.registerBot(botId, "Closed old connection")
            firstConnection.publish(
                inbound.copy(messageId = MessageId.parse("qq:in-closed")),
            )
            assertNull(botBus.bot(botId))
            assertEquals(1, receivedEvents.size)

            val replacementAdapter = ReferenceAdapter()
            replacementConnection = connectionFactory.open(owner, replacementAdapter)
            replacementAdapter.start(replacementConnection)
            replacementConnection.registerBot(botId, "Reference replacement")

            val replacementInfo = assertNotNull(botBus.bot(botId))
            assertEquals(replacementConnection.connectionId, replacementInfo.connectionId)
            assertEquals(owner.pluginId, replacementInfo.adapterPluginId)
            assertTrue(replacementInfo.online)
        } finally {
            firstConnection?.close()
            replacementConnection?.close()
            subscriptions.forEach { it.close() }
        }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition(), "asynchronous event was not delivered before timeout")
    }

    private class ReferenceAdapter : BotAdapter {

        override val platform: String = "qq"

        override val capabilities: AdapterCapabilities = AdapterCapabilities(
            supportedSegments = setOf(CommonSegmentTypes.TEXT),
            maxTextLength = 200,
        )

        var host: AdapterHost? = null
            private set

        val sentMessages = CopyOnWriteArrayList<Message>()
        var closed: Boolean = false
            private set

        override fun start(host: AdapterHost) {
            this.host = host
        }

        override fun checkSend(botId: BotId, target: MessageTarget): SendCheck =
            SendCheck.Allowed

        override fun send(
            botId: BotId,
            target: MessageTarget,
            message: Message,
        ): SendResult {
            sentMessages += message
            return SendResult.Sent(MessageId.parse("qq:reference-out"))
        }

        override fun close() {
            closed = true
        }
    }
}
