package io.github.motomeri.yuukabot.host

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 宿主真实 Spring Web + PF4J + Spring 子容器集成测试.
 *
 * 使用现场编译的 5 个薄 JAR 验证菱形依赖、热重载、认证与 CSRF、配置、批量操作、重扫和泄漏告警.
 * 独立运行目录位于测试 HOME 的 plugin-integration 子目录, 不依赖工作区示例插件产物.
 */
@SpringBootTest(
    properties = [
        "yuuka.paths.plugins=plugin-integration/plugins",
        "yuuka.paths.config=plugin-integration/config",
        "yuuka.paths.data=plugin-integration/data",
        "yuuka.auth.token=integration-secret",
    ],
)
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class PluginSystemHostIntegrationTests {

    @Autowired
    private lateinit var mockMvc: MockMvc

    private val mapper = JsonMapper.builder().build()
    private val auth = mapOf(HttpHeaders.AUTHORIZATION to "Bearer integration-secret")

    @Test
    @Order(1)
    fun `启动自动加载菱形依赖并拒绝不可卸载插件重载`() {
        val views = json(perform(get("/api/v1/plugins"), auth))
        assertEquals(
            mapOf(
                "it-a" to "STARTED",
                "it-b" to "STARTED",
                "it-c" to "STARTED",
                "it-d" to "STARTED",
                "it-e" to "STARTED",
            ),
            stringMap(views, "id", "state"),
        )
        assertEquals(2, dLogCount(), "D 启动时应恰有两行汇总日志")

        val rejected = mockMvc.perform(
            authed(post("/api/v1/plugins/it-a/reload")),
        ).andReturn().response
        assertEquals(409, rejected.status)
        val problem = mapper.readTree(rejected.contentAsString)
        assertEquals("PLUGIN_NOT_UNLOADABLE", problem["code"].asString())
        assertEquals("it-a", problem["pluginId"].asString())
        assertTrue(problem["detail"].asString().contains("it-a"))

        val reloadB = mockMvc.perform(authed(post("/api/v1/plugins/it-b/reload")))
            .andReturn().response
        assertEquals(200, reloadB.status)
        val report = mapper.readTree(reloadB.contentAsString)
        assertEquals(setOf("it-b", "it-d"), strings(report["reloaded"]).toSet())
        assertEquals(setOf("it-b", "it-d"), strings(report["unloaded"]).toSet())
        assertEquals(4, dLogCount(), "重载 B 后 D 应重新输出两行")
        assertEquals(
            setOf("STARTED"),
            views().map { it["state"].asString() }.toSet(),
            "重载失败不得破坏其它插件状态",
        )
    }

    @Test
    @Order(2)
    fun `健康检查公开且管理 API 支持 Bearer、会话、CSRF 与注销`() {
        val healthResponse = mockMvc.perform(get("/api/v1/health")).andReturn().response
        assertEquals(200, healthResponse.status)
        val health = mapper.readTree(healthResponse.contentAsString)
        assertEquals(setOf("status", "version", "uptimeSeconds"), health.propertyNames().toSet())
        assertEquals("UP", health["status"].asString())

        assertEquals(401, mockMvc.perform(get("/api/v1/plugins")).andReturn().response.status)
        assertEquals(
            401,
            mockMvc.perform(get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))
                .andReturn().response.status,
        )
        assertEquals(200, mockMvc.perform(get("/api/v1/plugins").headers(authHeaders())).andReturn().response.status)

        val login = mockMvc.perform(
            post("/console/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"token":"integration-secret"}"""),
        ).andReturn().response
        assertEquals(204, login.status)
        val setCookies = login.getHeaders(HttpHeaders.SET_COOKIE)
        val sessionValue = setCookies.first { it.startsWith("YUUKA_SESSION=") }
        val csrfValue = setCookies.first { it.startsWith("XSRF-TOKEN=") }
        assertTrue(sessionValue.contains("HttpOnly"))
        assertFalse(csrfValue.contains("HttpOnly"))
        val session = Cookie("YUUKA_SESSION", cookieValue(sessionValue))
        val csrf = cookieValue(csrfValue)

        assertEquals(
            200,
            mockMvc.perform(get("/api/v1/plugins").cookie(session)).andReturn().response.status,
        )
        val withoutCsrf = mockMvc.perform(post("/api/v1/plugins/it-d/reload").cookie(session))
            .andReturn().response
        assertEquals(403, withoutCsrf.status)
        assertEquals("CSRF_INVALID", mapper.readTree(withoutCsrf.contentAsString)["code"].asString())

        val before = dLogCount()
        val withCsrf = mockMvc.perform(
            post("/api/v1/plugins/it-d/reload")
                .cookie(session, Cookie("XSRF-TOKEN", csrf))
                .header("X-CSRF-Token", csrf),
        ).andReturn().response
        assertEquals(200, withCsrf.status)
        assertEquals(before + 2, dLogCount())

        val logout = mockMvc.perform(
            post("/console/logout")
                .cookie(session, Cookie("XSRF-TOKEN", csrf))
                .header("X-CSRF-Token", csrf),
        ).andReturn().response
        assertEquals(204, logout.status)
        assertEquals(
            401,
            mockMvc.perform(get("/api/v1/plugins").cookie(session)).andReturn().response.status,
        )
    }

    @Test
    @Order(3)
    fun `配置端点提供逐字段校验、原子写入与显式重载`() {
        val invalid = mockMvc.perform(
            authed(put("/api/v1/config/plugins/it-e"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"workerName":"configured","enabled":true,"unknownField":1}"""),
        ).andReturn().response
        assertEquals(422, invalid.status)
        val problem = mapper.readTree(invalid.contentAsString)
        assertEquals("CONFIG_INVALID", problem["code"].asString())
        assertTrue(problem["errors"][0]["path"].asString().contains("unknownField"))
        assertFalse(Files.exists(configFile("it-e.json")), "校验失败不得写入配置文件")

        val valid = mockMvc.perform(
            authed(put("/api/v1/config/plugins/it-e"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """{"workerName":"it-e-configured-worker","enabled":true,"tags":["gamma","delta"]}""",
                ),
        ).andReturn().response
        assertEquals(200, valid.status)
        assertEquals(true, mapper.readTree(valid.contentAsString)["written"].booleanValue())
        assertNotNull(pluginView("it-e")["startedAt"], "写入配置不应重启插件")

        val reload = mockMvc.perform(authed(post("/api/v1/config/reload"))).andReturn().response
        assertEquals(200, reload.status)
        val report = mapper.readTree(reload.contentAsString)
        assertEquals(1, report["revision"].longValue())
        assertEquals(listOf("it-e"), strings(report["changedPlugins"]))
        assertEquals(setOf("it-a", "it-b", "it-c", "it-d"), strings(report["unchangedPlugins"]).toSet())
        assertEquals("BOUND", pluginView("it-e")["configState"].asString())
    }

    @Test
    @Order(4)
    fun `批量重载卸载、递归加载与重扫发现新插件均可用`() {
        val reloadAll = json(perform(post("/api/v1/plugins/reload"), auth))
        assertTrue(strings(reloadAll["unloaded"]).containsAll(listOf("it-b", "it-c", "it-d", "it-e")))
        assertTrue(strings(reloadAll["reloaded"]).containsAll(listOf("it-b", "it-c", "it-d", "it-e")))
        assertEquals("plugin is not unloadable", reloadAll["skipped"]["it-a"].asString())
        assertTrue(views().all { it["state"].asString() == "STARTED" })

        val unloadAll = json(perform(post("/api/v1/plugins/unload"), auth))
        assertTrue(strings(unloadAll["unloaded"]).containsAll(listOf("it-b", "it-c", "it-d", "it-e")))
        assertEquals("plugin is not unloadable", unloadAll["skipped"]["it-a"].asString())
        assertEquals("STARTED", pluginView("it-a")["state"].asString())
        for (id in listOf("it-b", "it-c", "it-d", "it-e")) {
            assertEquals("UNLOADED", pluginView(id)["state"].asString(), id)
        }

        val loadD = json(perform(post("/api/v1/plugins/it-d/load"), auth))
        assertEquals(setOf("it-b", "it-c", "it-d"), strings(loadD["succeeded"]).toSet())
        assertTrue(loadD["failed"].isEmpty)
        assertEquals("STARTED", pluginView("it-d")["state"].asString())
        assertEquals("DISCOVERED", pluginView("it-e")["state"].asString())

        val pluginsDirectory = testHome().resolve("plugin-integration").resolve("plugins")
        TestPluginBundles.buildLateJar(pluginsDirectory)
        val rescan = json(perform(post("/api/v1/plugins/rescan"), auth))
        assertEquals(listOf("it-late"), strings(rescan["discovered"]))
        assertEquals("DISCOVERED", pluginView("it-late")["state"].asString())

        val loadedLate = json(perform(post("/api/v1/plugins/it-late/load"), auth))
        assertEquals(listOf("it-late"), strings(loadedLate["succeeded"]))
        assertEquals("STARTED", pluginView("it-late")["state"].asString())

        assertEquals(
            200,
            mockMvc.perform(get("/api/v1/plugins/it-late").headers(authHeaders())).andReturn().response.status,
        )
        val loadedE = json(perform(post("/api/v1/plugins/it-e/load"), auth))
        assertEquals(listOf("it-e"), strings(loadedE["succeeded"]))
        assertEquals("STARTED", pluginView("it-e")["state"].asString())
    }

    @Test
    @Order(5)
    fun `插件独立路由按公开白名单鉴权且 E 重载触发泄漏告警`() {
        val public = mockMvc.perform(get("/plugin-web/it-e/public")).andReturn().response
        assertEquals(200, public.status)
        assertEquals("it-public", public.contentAsString)

        assertEquals(401, mockMvc.perform(get("/plugin-web/it-e/private")).andReturn().response.status)
        val private = mockMvc.perform(get("/plugin-web/it-e/private").headers(authHeaders()))
            .andReturn().response
        assertEquals(200, private.status)
        assertEquals("it-private", private.contentAsString)

        val reload = mockMvc.perform(authed(post("/api/v1/plugins/it-e/reload"))).andReturn().response
        assertEquals(200, reload.status)
        val deadline = System.nanoTime() + java.time.Duration.ofSeconds(9).toNanos()
        var warnings: List<String> = emptyList()
        while (System.nanoTime() < deadline) {
            warnings = strings(pluginView("it-e")["leakWarnings"])
            if (warnings.any { it.contains("it-e-configured-worker") }) break
            Thread.sleep(200)
        }
        assertTrue(
            warnings.any {
                it.contains("not reclaimed") &&
                    it.contains("it-e-configured-worker") &&
                    it.contains("platform thread")
            },
            "泄漏检测应归因于被保留的插件工作线程, 当前告警=$warnings",
        )
        assertTrue(pluginView("it-e")["leakWarnings"].size() > 0)
    }

    private fun perform(builder: MockHttpServletRequestBuilder, headers: Map<String, String> = emptyMap()) =
        mockMvc.perform(builder.headers(org.springframework.http.HttpHeaders().apply {
            headers.forEach { (name, value) -> add(name, value) }
        })).andReturn().response

    private fun authed(builder: MockHttpServletRequestBuilder): MockHttpServletRequestBuilder =
        builder.header(HttpHeaders.AUTHORIZATION, "Bearer integration-secret")

    private fun authHeaders(): HttpHeaders = HttpHeaders().apply {
        add(HttpHeaders.AUTHORIZATION, "Bearer integration-secret")
    }

    private fun json(response: org.springframework.mock.web.MockHttpServletResponse): JsonNode {
        assertEquals(200, response.status, response.contentAsString)
        return mapper.readTree(response.contentAsString)
    }

    private fun views(): List<JsonNode> {
        val result = mapper.readTree(
            mockMvc.perform(get("/api/v1/plugins").headers(authHeaders()))
                .andReturn().response.contentAsString,
        )
        val array = result as ArrayNode
        return (0 until array.size()).map { array.get(it) }
    }

    private fun pluginView(id: String): JsonNode {
        val response = mockMvc.perform(get("/api/v1/plugins/$id").headers(authHeaders()))
            .andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return mapper.readTree(response.contentAsString)
    }

    private fun strings(node: JsonNode): List<String> {
        val array = node as ArrayNode
        return (0 until array.size()).map { array.get(it).asString() }
    }

    private fun stringMap(node: JsonNode, keyField: String, valueField: String): Map<String, String> {
        val array = node as ArrayNode
        return (0 until array.size()).associate { index ->
            val item = array.get(index)
            item[keyField].asString() to item[valueField].asString()
        }
    }

    private fun cookieValue(setCookie: String): String =
        setCookie.substringAfter('=').substringBefore(';')

    private fun testHome(): Path = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()

    private fun logFile(): Path = testHome().resolve("logs").resolve("yuuka-bot.log")

    private fun dLogCount(): Int =
        Files.readAllLines(logFile()).count { it.contains("IT D:") }

    private fun configFile(name: String): Path =
        testHome().resolve("plugin-integration/config/plugins").resolve(name)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun buildPlugins(registry: DynamicPropertyRegistry) {
            val home = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()
            TestPluginBundles.buildAll(home.resolve("plugin-integration/plugins"))
        }
    }
}
