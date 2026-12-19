package io.github.motomeri.yuukabot.host

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实嵌入式 Tomcat 原始请求行回归, 不经过 MockMvc 的路径便利处理.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "yuuka.paths.plugins=review-web/plugins",
        "yuuka.paths.config=review-web/config",
        "yuuka.paths.data=review-web/data",
        "yuuka.auth.token=web-regression-token",
    ],
)
class WebSecurityContainerIntegrationTests {

    @Value("\${local.server.port}")
    private var port: Int = 0

    @Test
    fun `真实容器对编码与歧义路径拒绝且不能绕过受保护端点`() {
        assertEquals(200, raw("GET", "/api/v1/health").first)
        assertEquals(401, raw("GET", "/api/v1/plugins").first)

        val attacks = listOf(
            "GET" to "/%61pi/v1/plugins",
            "GET" to "/api/v1/%70lugins",
            "POST" to "/%61pi/v1/shutdown",
            "PUT" to "/%61pi/v1/config/plugins/example-e",
            "POST" to "/api/v1/plugins/%65xample-e/reload",
            "GET" to "/plugin-web/%65xample-e/private",
            "GET" to "//api/v1/plugins",
            "GET" to "/api/v1/plugins;bypass",
            "GET" to "/api/v1/plugins\\..\\health",
            "GET" to "/api/v1/%2e%2e/health",
        )
        for ((method, path) in attacks) {
            val (status, response) = raw(method, path)
            assertTrue(status != 200 && status != 202 && status != 204, "$method $path => $status\n$response")
        }
        assertEquals(200, raw("GET", "/api/v1/health").first, "攻击请求不得关闭或破坏宿主")
    }

    private fun raw(method: String, path: String): Pair<Int, String> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val request = "$method $path HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$port\r\n" +
                "Connection: close\r\n" +
                "Content-Length: 0\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
            socket.getOutputStream().flush()
            val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            val statusLine = response.lineSequence().firstOrNull()
                ?: error("No response for $method $path")
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                ?: error("Invalid status line: $statusLine")
            return status to response
        }
    }
}
