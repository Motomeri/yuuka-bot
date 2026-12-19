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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "yuuka.paths.plugins=review-hardening/plugins",
        "yuuka.paths.config=review-hardening/config",
        "yuuka.paths.data=review-hardening/data",
        "yuuka.auth.token=hardening-token",
    ],
)
@AutoConfigureMockMvc
class SecurityHardeningIntegrationTests {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Test
    fun `默认拒绝并先验凭证再限流且正常与失败响应均带安全头`() {
        val health = mockMvc.perform(get("/api/v1/health")).andReturn().response
        assertEquals(200, health.status)
        assertSecurityHeaders(health.getHeaderValue("X-Content-Type-Options").toString(), health.getHeaderValue("X-Frame-Options").toString(), health.getHeaderValue("Content-Security-Policy").toString())

        val unknown = mockMvc.perform(get("/not-a-public-route")).andReturn().response
        assertEquals(401, unknown.status, "未在公开白名单的路径也必须认证")
        assertEquals("nosniff", unknown.getHeader("X-Content-Type-Options"))
        assertEquals("SAMEORIGIN", unknown.getHeader("X-Frame-Options"))
        assertEquals("frame-ancestors 'self'", unknown.getHeader("Content-Security-Policy"))

        // 前面一次未认证的未知路径已经计入 1 次失败, 再记录 4 次即达到窗口上限.
        repeat(4) { index ->
            val wrong = mockMvc.perform(
                get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer wrong-$index"),
            ).andReturn().response
            assertEquals(401, wrong.status, "第 ${index + 1} 次错误凭证仍返回 401")
        }
        val limited = mockMvc.perform(
            get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer wrong-after-limit"),
        ).andReturn().response
        assertEquals(429, limited.status)
        assertEquals("60", limited.getHeader(HttpHeaders.RETRY_AFTER))
        assertEquals("nosniff", limited.getHeader("X-Content-Type-Options"))

        val validBearer = mockMvc.perform(
            get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer hardening-token"),
        ).andReturn().response
        assertEquals(200, validBearer.status, "合法 Bearer 不受失败次数限流影响")

        val login = mockMvc.perform(
            post("/console/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"token":"hardening-token"}"""),
        ).andReturn().response
        assertEquals(204, login.status, "限流窗口内正确密钥仍可登录并清除失败计数")
        val setCookies = login.getHeaders(HttpHeaders.SET_COOKIE)
        assertTrue(setCookies.all { !it.contains("Secure") }, "默认回环 HTTP 不强制 Secure 属性")
        val sessionValue = setCookies.first { it.startsWith("YUUKA_SESSION=") }.substringAfter('=').substringBefore(';')
        val sessionCookie = jakarta.servlet.http.Cookie("YUUKA_SESSION", sessionValue)
        val sessionResponse = mockMvc.perform(get("/api/v1/plugins").cookie(sessionCookie)).andReturn().response
        assertEquals(200, sessionResponse.status)

        val afterLogin = mockMvc.perform(
            get("/api/v1/plugins").header(HttpHeaders.AUTHORIZATION, "Bearer wrong-after-reset"),
        ).andReturn().response
        assertEquals(401, afterLogin.status, "成功登录应清除此前失败计数")
        assertEquals("nosniff", afterLogin.getHeader("X-Content-Type-Options"))
    }

    private fun assertSecurityHeaders(nosniff: String?, frame: String?, csp: String?) {
        assertEquals("nosniff", nosniff)
        assertEquals("SAMEORIGIN", frame)
        assertEquals("frame-ancestors 'self'", csp)
        assertFalse(csp.isNullOrBlank())
    }
}
