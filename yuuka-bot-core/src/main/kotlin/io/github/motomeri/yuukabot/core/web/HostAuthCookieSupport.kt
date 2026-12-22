package io.github.motomeri.yuukabot.core.web

import org.springframework.http.ResponseCookie
import java.time.Duration

/**
 * 生成会话与 CSRF Cookie 的统一工厂, 保证登录、滑动续期与注销属性一致.
 */
internal object HostAuthCookieSupport {
    private val SESSION_IDLE: Duration = Duration.ofMinutes(30)

    /** 返回一对活动 Cookie 字符串, `secure` 由有效 HTTPS 或显式代理配置决定. */
    fun activeCookies(sessionId: String, csrfToken: String, secure: Boolean): List<String> = listOf(
        cookie(HostAuthCookies.SESSION, sessionId, httpOnly = true, secure = secure, maxAge = SESSION_IDLE),
        cookie(HostAuthCookies.CSRF, csrfToken, httpOnly = false, secure = secure, maxAge = SESSION_IDLE),
    )

    /** 返回一对立即过期的 Cookie 字符串. */
    fun expiredCookies(secure: Boolean): List<String> = listOf(
        cookie(HostAuthCookies.SESSION, "", httpOnly = true, secure = secure, maxAge = Duration.ZERO),
        cookie(HostAuthCookies.CSRF, "", httpOnly = false, secure = secure, maxAge = Duration.ZERO),
    )

    private fun cookie(
        name: String,
        value: String,
        httpOnly: Boolean,
        secure: Boolean,
        maxAge: Duration,
    ): String = ResponseCookie.from(name, value)
        .httpOnly(httpOnly)
        .secure(secure)
        .sameSite("Lax")
        .path("/")
        .maxAge(maxAge)
        .build()
        .toString()
}
