package io.github.motomeri.yuukabot.host

import io.github.motomeri.yuukabot.api.bot.BotBus
import io.github.motomeri.yuukabot.api.bot.BotId
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@SpringBootTest(
    properties = [
        "yuuka.paths.plugins=review-adapter/plugins",
        "yuuka.paths.config=review-adapter/config",
        "yuuka.paths.data=review-adapter/data",
        "yuuka.auth.token=adapter-token",
    ],
)
class AdapterSupervisorIntegrationTests {

    @Autowired
    private lateinit var botBus: BotBus

    @Test
    fun `真实插件中的 AdapterProvider 被创建启动并通过连接注册 Bot`() {
        val bot = assertNotNull(botBus.bot(BotId.parse("test:2001")))
        assertEquals("it-adapter", bot.adapterPluginId)
        assertEquals("Adapter IT Bot", bot.displayName)
        assertEquals("test", bot.platform)
        assertEquals(1, botBus.bots().size)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun buildAdapter(registry: DynamicPropertyRegistry) {
            val home = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()
            TestPluginBundles.buildAdapterJar(home.resolve("review-adapter/plugins"))
        }
    }
}
