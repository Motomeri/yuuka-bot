package io.github.motomeri.yuukabot.host

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotOperations
import io.github.motomeri.yuukabot.api.bot.BotCatalog
import io.github.motomeri.yuukabot.api.bot.BotViewQuery
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.HostReadyEvent
import io.github.motomeri.yuukabot.api.message.CommonSegmentTypes
import io.github.motomeri.yuukabot.api.message.MessageSegments
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.node.JsonNodeFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = ["yuuka.auth.token=test-only-token"],
    classes = [
        YuukaBotApplication::class,
        YuukaBotApplicationTests.ProbeConfiguration::class,
    ],
)
class YuukaBotApplicationTests {

    @Autowired
    private lateinit var context: ConfigurableApplicationContext

    @Autowired
    private lateinit var eventBus: EventBus

    @Autowired
    private lateinit var botCatalog: BotCatalog

    @Autowired
    private lateinit var botOperations: BotOperations

    @Autowired
    private lateinit var botView: BotViewQuery

    @Autowired
    private lateinit var messageSegments: MessageSegments

    @Autowired
    private lateinit var hostReadyProbe: HostReadyProbe

    @Test
    fun `上下文以 Servlet 方式启动并装配空转 Bot 后端`() {
        assertTrue(context.isActive)
        assertEquals(
            "servlet",
            context.environment.getProperty("spring.main.web-application-type"),
        )
        assertTrue(eventBus is EventBusImpl)
        assertNotNull(messageSegments)

        assertTrue(botCatalog.snapshot().isEmpty())
        assertNull(botCatalog.get(BotId.parse("qq:10001")))
        assertNull(botOperations.bot(BotId.parse("qq:10001")))
        assertNull(botView.view(BotId.parse("qq:10001")))

        val runtime = context.getBean("botRuntime")
        val running = runtime.javaClass.getMethod("isRunning").invoke(runtime) as Boolean
        assertTrue(running, "BotRuntime 应随 Spring 上下文自动启动")
    }

    @Test
    fun `应用就绪后宿主事件只广播一次`() {
        assertEquals(1, hostReadyProbe.events.size)
        assertEquals(HostReadyEvent::class.java, hostReadyProbe.events.single().javaClass)
    }

    @Test
    fun `宿主装配的消息段服务可解析内置段`() {
        val payload = JsonNodeFactory.instance.objectNode().put("text", "hello")

        val segment = messageSegments.parse(CommonSegmentTypes.TEXT, payload)

        assertEquals(TextSegment("hello"), segment)
    }

    @Test
    fun `实际启动日志写入配置的 HOME 日志目录`() {
        val home = Path.of(System.getProperty("yuuka.home"))
        val logFile = home.resolve("logs").resolve("yuuka-bot.log")

        assertTrue(Files.isRegularFile(logFile), "应创建 $logFile")
        assertTrue(
            home.resolve("logs").resolve("yuuka-bot.log").toAbsolutePath().normalize()
                .startsWith(home.toAbsolutePath().normalize()),
        )
        val content = Files.readString(logFile)
        assertTrue(content.contains("Bot runtime v2 started: activeBots=0"))
        assertTrue(content.contains("Host ready: publishing event"))
        assertTrue(content.contains("[pluginId=host]"))
        assertTrue(content.contains("INFO"))
    }

    @Configuration(proxyBeanMethods = false)
    class ProbeConfiguration {

        @Bean
        fun hostReadyProbe(eventBus: EventBus): HostReadyProbe {
            val probe = HostReadyProbe()
            eventBus.subscribe(HostReadyEvent::class.java) { event ->
                probe.events += event
            }
            return probe
        }
    }

    class HostReadyProbe {
        val events = CopyOnWriteArrayList<HostReadyEvent>()
    }
}
