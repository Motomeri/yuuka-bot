package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginLifecycleCoordinator
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets

/**
 * 宿主统一认证、CSRF 与路径策略过滤器.
 *
 * 策略是**默认拒绝**: 仅精确公开 `/api/v1/health`、`/console/login` 与插件已声明的
 * `publicPaths`, 其余所有路径都必须通过 Bearer 或会话认证. 含百分号编码、分号、反斜杠、
 * 重复斜杠或点段的原始 URI 直接 400 拒绝, 使过滤器与 Spring MVC 的路径解释不存在歧义.
 * 有效凭证不受失败限流影响; 只有缺失/错误凭证才计数并触发 429.
 *
 * @param authService 密钥、会话与限流服务.
 * @param coordinator 插件路由公开白名单查询.
 * @param securitySettings 控制台开关与 Cookie Secure 配置.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
internal class HostAuthFilter(
    private val authService: HostAuthService,
    private val coordinator: PluginLifecycleCoordinator,
    private val securitySettings: HostSecuritySettings,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val path = canonicalPath(request)
        if (path == null) {
            log.warn("Rejected ambiguous request path: rawPath={}", request.requestURI)
            writeProblem(
                response,
                request,
                400,
                "INVALID_REQUEST",
                "Request path contains ambiguous encoding or segments",
            )
            return
        }
        if (!securitySettings.consoleEnabled && isConsolePath(path)) {
            writeProblem(
                response,
                request,
                404,
                "CONSOLE_DISABLED",
                "Console endpoints are disabled",
            )
            return
        }
        if (isPublic(path, request.method)) {
            filterChain.doFilter(request, response)
            return
        }

        val ip = request.remoteAddr ?: "unknown"
        val authorization = request.getHeader(HttpHeaders.AUTHORIZATION)
        val bearer = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substring(7)
        val sessionCookie = request.cookies?.firstOrNull { it.name == HostAuthCookies.SESSION }?.value
        val session: HostSession?
        val authenticatedViaBearer: Boolean
        var refreshCookies = false
        if (authorization != null) {
            if (bearer == null || !authService.authenticateToken(bearer)) {
                rejectAuthentication(request, response, ip, path, "Invalid Bearer token")
                return
            }
            authenticatedViaBearer = true
            session = null
        } else if (sessionCookie != null) {
            val validation = authService.validateSessionForRequest(sessionCookie)
            if (validation == null) {
                rejectAuthentication(request, response, ip, path, "Session is missing or expired")
                return
            }
            session = validation.session
            refreshCookies = validation.refreshCookies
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
            if (refreshCookies) {
                HostAuthCookieSupport.activeCookies(
                    session.id,
                    session.csrfToken,
                    secure = securitySettings.cookieSecure || request.isSecure,
                ).forEach { cookie -> response.addHeader(HttpHeaders.SET_COOKIE, cookie) }
            }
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

    private fun isConsolePath(path: String): Boolean =
        path == "/console" || path.startsWith("/console/")

    private fun isUnsafe(method: String): Boolean =
        method !in setOf("GET", "HEAD", "OPTIONS", "TRACE")

    /**
     * 返回拒绝歧义路径后的唯一规范路径; 无法安全解释时返回 null.
     *
     * 不接受百分号编码、矩阵参数分隔符、反斜杠、控制字符、重复斜杠或 `.`/`..` 段,
     * 因而不会出现"过滤器看到的前缀"与"Spring MVC 解码后映射"不同的情况.
     */
    private fun canonicalPath(request: HttpServletRequest): String? {
        val raw = request.requestURI ?: return null
        if (!raw.startsWith('/')) return null
        val context = request.contextPath.orEmpty()
        if (context.isNotEmpty() && raw != context && !raw.startsWith("$context/")) return null
        val withoutContext = if (context.isNotEmpty()) raw.removePrefix(context) else raw
        val path = withoutContext.ifEmpty { "/" }
        if (path.any { character ->
                character.code < 0x20 || character.code == 0x7f ||
                    character == '\\' || character == ';' || character == '%'
            }
        ) {
            return null
        }
        if (path.contains("//")) return null
        if (path.split('/').any { it == "." || it == ".." }) return null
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
