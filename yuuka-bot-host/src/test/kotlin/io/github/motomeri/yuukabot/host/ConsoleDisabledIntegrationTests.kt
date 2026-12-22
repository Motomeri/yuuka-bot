package io.github.motomeri.yuukabot.host

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals

@SpringBootTest(
    properties = [
        "yuuka.paths.plugins=review-console-off/plugins",
        "yuuka.paths.config=review-console-off/config",
        "yuuka.paths.data=review-console-off/data",
        "yuuka.auth.token=console-token",
        "yuuka.console.enabled=false",
    ],
)
@AutoConfigureMockMvc
class ConsoleDisabledIntegrationTests {

    @Autowired
    private lateinit var mockMvc: MockMvc

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `关闭控制台后全部控制台入口返回 404 而管理 API 保持可用`() {
        for (path in listOf("/console", "/console/login", "/console/anything", "/console/logout")) {
            val response = mockMvc.perform(
                get(path).header(HttpHeaders.AUTHORIZATION, "Bearer console-token"),
            ).andReturn().response
            assertEquals(404, response.status, path)
            assertEquals("CONSOLE_DISABLED", mapper.readTree(response.contentAsString)["code"].asString())
            assertEquals("nosniff", response.getHeader("X-Content-Type-Options"))
        }
        val login = mockMvc.perform(
            post("/console/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"token":"console-token"}"""),
        ).andReturn().response
        assertEquals(404, login.status)
        assertEquals("CONSOLE_DISABLED", mapper.readTree(login.contentAsString)["code"].asString())

        val api = mockMvc.perform(
            get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer console-token"),
        ).andReturn().response
        assertEquals(200, api.status)
    }
}
