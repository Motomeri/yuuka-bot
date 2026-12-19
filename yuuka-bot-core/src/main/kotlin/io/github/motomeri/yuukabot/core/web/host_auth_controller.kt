package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginOperationException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * 仅提供会话登录与注销的无页面端点.
 *
 * 控制面板页面不在本任务范围内; 这里只实现供管理 API 与插件路由使用的内存会话及 CSRF
 * Cookie 下发. 密钥错误计入认证失败限流, 且错误响应不包含候选密钥.
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class HostAuthController(
    private val authService: HostAuthService,
) {
    /**
     * 用管理密钥换取会话与 CSRF Cookie.
     *
     * 支持 JSON `{"token":"..."}` 与表单 `token=...`.
     */
    @PostMapping("/console/login")
    fun login(request: HttpServletRequest): ResponseEntity<Void> {
        val ip = request.remoteAddr ?: "unknown"
        if (authService.isRateLimited(ip)) {
            throw PluginOperationException(
                "AUTH_RATE_LIMITED",
                "Too many failed authentication attempts; retry later",
                retryAfter = true,
            )
        }
        val token = readToken(request)
        if (token.isNullOrEmpty() || !authService.authenticateToken(token)) {
            authService.recordFailure(ip)
            throw PluginOperationException("AUTH_REQUIRED", "Invalid management token")
        }
        authService.clearFailures(ip)
        val session = authService.createSession()
        val cookies = listOf(
            ResponseCookie.from(HostAuthCookies.SESSION, session.id)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(SESSION_IDLE)
                .build()
                .toString(),
            ResponseCookie.from(HostAuthCookies.CSRF, session.csrfToken)
                .httpOnly(false)
                .sameSite("Lax")
                .path("/")
                .maxAge(SESSION_IDLE)
                .build()
                .toString(),
        )
        val builder = ResponseEntity.noContent()
        cookies.forEach { builder.header(HttpHeaders.SET_COOKIE, it) }
        return builder.build()
    }

    /** 注销当前会话并清除 Cookie; Bearer 请求无需注销且仍返回成功. */
    @PostMapping("/console/logout")
    fun logout(request: HttpServletRequest): ResponseEntity<Void> {
        val sessionId = request.cookies?.firstOrNull { it.name == HostAuthCookies.SESSION }?.value
        if (sessionId != null) authService.logout(sessionId)
        val expired = listOf(
            ResponseCookie.from(HostAuthCookies.SESSION, "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ZERO)
                .build()
                .toString(),
            ResponseCookie.from(HostAuthCookies.CSRF, "")
                .httpOnly(false)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ZERO)
                .build()
                .toString(),
        )
        val builder = ResponseEntity.noContent()
        expired.forEach { builder.header(HttpHeaders.SET_COOKIE, it) }
        return builder.build()
    }

    private fun readToken(request: HttpServletRequest): String? {
        val contentType = request.contentType.orEmpty()
        if (contentType.startsWith("application/x-www-form-urlencoded", ignoreCase = true)) {
            return request.getParameter("token")
        }
        return try {
            val root = mapper.readTree(request.inputStream)
            root?.get("token")?.takeIf { it.isString }?.asString()
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        private val mapper = JsonMapper.builder().build()
        private val SESSION_IDLE: Duration = Duration.ofMinutes(30)
    }
}
