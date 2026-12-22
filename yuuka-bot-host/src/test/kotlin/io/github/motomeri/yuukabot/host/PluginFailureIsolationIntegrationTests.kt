package io.github.motomeri.yuukabot.host

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "yuuka.paths.plugins=review-failure/plugins",
        "yuuka.paths.config=review-failure/config",
        "yuuka.paths.data=review-failure/data",
        "yuuka.auth.token=failure-token",
    ],
)
@AutoConfigureMockMvc
class PluginFailureIsolationIntegrationTests {

    @Autowired
    private lateinit var mockMvc: MockMvc

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `构造器与启动失败可清理卸载并立即发布依赖失败快照`() {
        assertEquals("FAILED", view("it-bad-ctor")["state"].asString())
        assertEquals("FAILED", view("it-bad-start")["state"].asString())
        assertEquals("STARTED", view("it-bad-stop")["state"].asString())
        assertTrue(view("it-bad-ctor")["failureReason"].asString().contains("constructor boom"))

        assertTrue(unload("it-bad-ctor").contains("it-bad-ctor"))
        assertEquals("UNLOADED", view("it-bad-ctor")["state"].asString())

        val pluginsDirectory = testHome().resolve("review-failure/plugins")
        TestPluginBundles.buildBadDependentJar(pluginsDirectory)
        assertEquals(listOf("it-bad-dependent"), strings(admin(post("/api/v1/plugins/rescan"))["discovered"]))
        val loadResponse = mockMvc.perform(authed(post("/api/v1/plugins/it-bad-dependent/load")))
            .andReturn().response
        assertEquals(409, loadResponse.status)
        assertEquals("PLUGIN_DEPENDENCY_NOT_READY", mapper.readTree(loadResponse.contentAsString)["code"].asString())
        val dependent = view("it-bad-dependent")
        assertEquals("FAILED", dependent["state"].asString(), "失败响应后的 GET 必须立即看到最新快照")
        assertEquals("DEPENDENCY", dependent["failureStage"].asString())
        assertTrue(dependent["failureReason"].asString().contains("it-bad-start"))

        assertTrue(unload("it-bad-dependent").contains("it-bad-dependent"))
        assertTrue(unload("it-bad-start").contains("it-bad-start"))
        assertTrue(unload("it-bad-stop").contains("it-bad-stop"))
        assertEquals("UNLOADED", view("it-bad-dependent")["state"].asString())
        assertEquals("UNLOADED", view("it-bad-start")["state"].asString())
        assertEquals("UNLOADED", view("it-bad-stop")["state"].asString())
        val log = Files.readString(testHome().resolve("logs/yuuka-bot.log"))
        assertTrue(log.contains("Plugin onStop hook failed: id=it-bad-stop"), "onStop 的 AssertionError 应被隔离记录")
    }

    private fun admin(builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder): JsonNode {
        val response = mockMvc.perform(builder.header(HttpHeaders.AUTHORIZATION, "Bearer failure-token"))
            .andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return mapper.readTree(response.contentAsString)
    }

    private fun authed(builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder) =
        builder.header(HttpHeaders.AUTHORIZATION, "Bearer failure-token")

    private fun view(id: String): JsonNode = admin(get("/api/v1/plugins/$id"))

    private fun unload(id: String): List<String> {
        val response = admin(post("/api/v1/plugins/$id/unload"))
        return strings(response["unloaded"])
    }

    private fun strings(node: JsonNode): List<String> {
        val array = node as tools.jackson.databind.node.ArrayNode
        return (0 until array.size()).map { array.get(it).asString() }
    }

    private fun testHome(): Path = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun buildBadPlugins(registry: DynamicPropertyRegistry) {
            val home = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()
            TestPluginBundles.buildBadPlugins(home.resolve("review-failure/plugins"))
        }
    }
}
