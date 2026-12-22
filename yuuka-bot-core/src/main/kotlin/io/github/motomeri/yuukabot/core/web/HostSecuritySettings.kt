package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.boot.HostRuntimeProperties
import io.github.motomeri.yuukabot.core.boot.HostBooleanSetting
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 宿主 Web 安全开关的只读视图.
 *
 * `console.enabled=false` 时所有 `/console` 入口在过滤器层统一关闭; `cookieSecure` 用于
 * HTTP 反向代理终止 TLS 的部署, 直接 TLS 连接则由 Servlet 的 `request.isSecure` 自动判定.
 *
 * @param environment 已注入宿主配置属性的环境.
 */
internal class HostSecuritySettings(environment: Environment) {
    val consoleEnabled: Boolean = HostBooleanSetting.parse(
        environment.getProperty(HostRuntimeProperties.CONSOLE_ENABLED),
        HostRuntimeProperties.CONSOLE_ENABLED,
        true,
    )
    val cookieSecure: Boolean = HostBooleanSetting.parse(
        environment.getProperty(HostRuntimeProperties.AUTH_COOKIE_SECURE),
        HostRuntimeProperties.AUTH_COOKIE_SECURE,
        false,
    )
}

/**
 * 为全部 HTTP 响应添加基础浏览器安全头.
 *
 * 顺序早于鉴权过滤器, 因此 401/403/429 与插件响应也带有 MIME 嗅探与同源 iframe 防护.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
internal class HostSecurityHeadersFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        applyHeaders(response)
        try {
            filterChain.doFilter(request, response)
        } finally {
            if (!response.isCommitted) applyHeaders(response)
        }
    }

    private fun applyHeaders(response: HttpServletResponse) {
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("X-Frame-Options", "SAMEORIGIN")
        response.setHeader("Content-Security-Policy", "frame-ancestors 'self'")
        response.setHeader("Referrer-Policy", "no-referrer")
    }
}
