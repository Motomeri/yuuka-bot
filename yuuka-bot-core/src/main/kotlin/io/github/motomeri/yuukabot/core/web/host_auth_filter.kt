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
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.charset.CodingErrorAction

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
        if (session != null && refreshCookies &&
            response.getHeaders(HttpHeaders.SET_COOKIE).any { it.startsWith("${HostAuthCookies.SESSION}=${session.id}") }
        ) {
            // 只有 CSRF 已通过且下游没有重置该 Set-Cookie 才提交刷新额度.
            authService.markCookiesIssued(session)
        }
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
     * 严格百分号解码一次并返回与 MVC 同形的路径; 非法编码或歧义分隔符返回 null.
     *
     * 中文/空格等合法 UTF-8 编码允许通过; 编码的斜杠、反斜杠、控制字符、分号与解码后
     * 的 `.`/`..` 段仍拒绝. 不删除尾部斜杠, 使公开白名单与 MVC 实际匹配一致.
     */
    private fun canonicalPath(request: HttpServletRequest): String? {
        val raw = request.requestURI ?: return null
        if (!raw.startsWith('/')) return null
        val context = request.contextPath.orEmpty()
        if (context.isNotEmpty() && raw != context && !raw.startsWith("$context/")) return null
        val withoutContext = if (context.isNotEmpty()) raw.removePrefix(context) else raw
        val path = withoutContext.ifEmpty { "/" }
        if (path.any { it.code < 0x20 || it.code == 0x7f || it == '\\' || it == ';' }) return null
        if (path.contains("//")) return null
        val decoded = decodePercentEncodedOnce(path) ?: return null
        if (decoded.any { it.code < 0x20 || it.code == 0x7f || it == '\\' || it == ';' || it == '?' || it == '#' }) {
            return null
        }
        if (decoded.contains("//")) return null
        if (decoded.split('/').any { it == "." || it == ".." }) return null
        return decoded
    }

    private fun decodePercentEncodedOnce(raw: String): String? {
        val output = StringBuilder()
        var index = 0
        while (index < raw.length) {
            val character = raw[index]
            if (character != '%') {
                output.append(character)
                index++
                continue
            }
            val bytes = ByteArrayOutputStream()
            while (index < raw.length && raw[index] == '%') {
                if (index + 2 >= raw.length) return null
                val high = raw[index + 1].digitToIntOrNull(16) ?: return null
                val low = raw[index + 2].digitToIntOrNull(16) ?: return null
                val value = (high shl 4) or low
                // 编码分隔符或控制字符属于路径歧义载体, 解码前直接拒绝.
                if (value == 0x2f || value == 0x5c || value == 0x3b || value < 0x20 || value == 0x7f) {
                    return null
                }
                bytes.write(value)
                index += 3
            }
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = try {
                decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                return null
            }
            output.append(decoded)
        }
        return output.toString()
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
