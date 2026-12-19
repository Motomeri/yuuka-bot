package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginLifecycleCoordinator
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets

/**
 * 宿主统一认证与 CSRF 过滤器.
 *
 * 匹配顺序固定为公开路径 → 认证 → CSRF. `/api/v1/health`、登录提交与已声明的插件
 * `publicPaths` 公开; 其余管理 API 与插件路由必须携带有效 Bearer 或会话 Cookie.
 * 会话发起的状态变更请求还必须同时提供与 Cookie 匹配的 `X-CSRF-Token`.
 *
 * @param authService 密钥、会话与限流服务.
 * @param coordinator 插件路由公开白名单查询.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
internal class HostAuthFilter(
    private val authService: HostAuthService,
    private val coordinator: PluginLifecycleCoordinator,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val path = normalizedPath(request)
        if (isPublic(path, request.method)) {
            filterChain.doFilter(request, response)
            return
        }
        if (!isProtected(path)) {
            filterChain.doFilter(request, response)
            return
        }

        val ip = request.remoteAddr ?: "unknown"
        if (authService.isRateLimited(ip)) {
            log.warn("Authentication rate limited: ip={}, path={}", ip, path)
            writeProblem(
                response,
                request,
                429,
                "AUTH_RATE_LIMITED",
                "Too many failed authentication attempts; retry later",
                mapOf(HttpHeaders.RETRY_AFTER to "60"),
            )
            return
        }

        val authorization = request.getHeader(HttpHeaders.AUTHORIZATION)
        val bearer = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
        val sessionCookie = request.cookies?.firstOrNull { it.name == HostAuthCookies.SESSION }?.value
        val session: HostSession?
        val authenticatedViaBearer: Boolean
        if (authorization != null) {
            if (bearer == null || !authService.authenticateToken(bearer)) {
                rejectAuthentication(request, response, ip, path, "Invalid Bearer token")
                return
            }
            authenticatedViaBearer = true
            session = null
        } else if (sessionCookie != null) {
            session = authService.validateSession(sessionCookie)
            if (session == null) {
                rejectAuthentication(request, response, ip, path, "Session is missing or expired")
                return
            }
            authenticatedViaBearer = false
        } else {
            rejectAuthentication(request, response, ip, path, "Authentication is required")
            return
        }

        if (!authenticatedViaBearer && session != null && isUnsafe(request.method)) {
            val headerToken = request.getHeader(HostAuthCookies.CSRF_HEADER)
            val cookieToken = request.cookies?.firstOrNull { it.name == HostAuthCookies.CSRF }?.value
            if (cookieToken != session.csrfToken || !authService.csrfMatches(session.csrfToken, headerToken)) {
                writeProblem(
                    response,
                    request,
                    403,
                    "CSRF_INVALID",
                    "CSRF token is missing or does not match the active session",
                )
                return
            }
        }
        if (session != null) {
            request.setAttribute(ATTRIBUTE_SESSION_ID, session.id)
        }
        request.setAttribute(ATTRIBUTE_AUTH_MODE, if (authenticatedViaBearer) "bearer" else "session")
        filterChain.doFilter(request, response)
    }

    private fun rejectAuthentication(
        request: HttpServletRequest,
        response: HttpServletResponse,
        ip: String,
        path: String,
        reason: String,
    ) {
        authService.recordFailure(ip)
        log.warn("Authentication failed: ip={}, path={}, reason={}", ip, path, reason)
        writeProblem(
            response,
            request,
            401,
            "AUTH_REQUIRED",
            "Authentication is required",
            mapOf(HttpHeaders.WWW_AUTHENTICATE to "Bearer"),
        )
    }

    private fun isPublic(path: String, method: String): Boolean {
        if (path == "/api/v1/health" && (method == "GET" || method == "HEAD")) return true
        if (path == "/console/login") return true
        if (path.startsWith("/plugin-web/")) {
            val remainder = path.removePrefix("/plugin-web/")
            val pluginId = remainder.substringBefore('/')
            if (pluginId.isNotEmpty() && coordinator.isPublicPluginPath(pluginId, path)) return true
        }
        return false
    }

    private fun isProtected(path: String): Boolean =
        path.startsWith("/api/") || path.startsWith("/plugin-web/") ||
            path == "/console/logout" || path.startsWith("/console/")

    private fun isUnsafe(method: String): Boolean =
        method !in setOf("GET", "HEAD", "OPTIONS", "TRACE")

    private fun normalizedPath(request: HttpServletRequest): String {
        val uri = request.requestURI ?: "/"
        val context = request.contextPath.orEmpty()
        val path = if (context.isNotEmpty() && uri.startsWith(context)) uri.removePrefix(context) else uri
        return if (path.length > 1 && path.endsWith('/')) path.dropLast(1) else path
    }

    private fun writeProblem(
        response: HttpServletResponse,
        request: HttpServletRequest,
        status: Int,
        code: String,
        detail: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        response.status = status
        response.characterEncoding = StandardCharsets.UTF_8.name()
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        extraHeaders.forEach(response::setHeader)
        val body = linkedMapOf<String, Any?>(
            "type" to "about:blank",
            "title" to code,
            "status" to status,
            "detail" to detail,
            "instance" to request.requestURI,
            "code" to code,
            "errors" to emptyList<Any>(),
        )
        response.writer.use { writer -> writer.write(mapper.writeValueAsString(body)) }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(HostAuthFilter::class.java)
        private val mapper = JsonMapper.builder().build()
        const val ATTRIBUTE_AUTH_MODE = "yuuka.auth.mode"
        const val ATTRIBUTE_SESSION_ID = "yuuka.auth.sessionId"
    }
}
