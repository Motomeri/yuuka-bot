package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.boot.HostRuntimeProperties
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostAuthServiceTest {

    @Test
    fun `密钥校验常量时间比较且不接受前缀或其它文本`() {
        val service = HostAuthService(environment("secret-value"))

        assertTrue(service.authenticateToken("secret-value"))
        assertFalse(service.authenticateToken("secret-valu"))
        assertFalse(service.authenticateToken("secret-value "))
        assertFalse(service.authenticateToken(""))
        assertFalse(service.authenticateToken("different-secret"))
    }

    @Test
    fun `会话滑动续期、三十分钟空闲过期并支持注销`() {
        val clock = MutableClock(Instant.parse("2026-12-19T00:00:00Z"))
        val service = HostAuthService(environment("secret-value"), clock)
        val session = service.createSession()

        assertEquals(session.id, service.validateSession(session.id)?.id)
        clock.advance(Duration.ofMinutes(4))
        assertFalse(service.validateSessionForRequest(session.id)!!.refreshCookies)
        clock.advance(Duration.ofMinutes(1))
        val refresh = service.validateSessionForRequest(session.id)!!
        assertTrue(refresh.refreshCookies, "活跃访问达到刷新阈值时应重发 Cookie")
        assertTrue(
            service.validateSessionForRequest(session.id)!!.refreshCookies,
            "确认响应写入前重复校验不得提前消耗刷新额度",
        )
        service.markCookiesIssued(session)
        assertFalse(service.validateSessionForRequest(session.id)!!.refreshCookies)
        clock.advance(Duration.ofMinutes(20))
        assertNotNull(service.validateSession(session.id), "20 分钟内访问应滑动续期")
        clock.advance(Duration.ofMinutes(20))
        assertNotNull(service.validateSession(session.id), "从最近访问算未超过 30 分钟")
        clock.advance(Duration.ofMinutes(30).plusSeconds(1))
        assertNull(service.validateSession(session.id))

        val second = service.createSession()
        service.logout(second.id)
        assertNull(service.validateSession(second.id))
    }

    @Test
    fun `CSRF 比较要求双方完全一致且缺失不匹配`() {
        val service = HostAuthService(environment("secret-value"))
        val session = service.createSession()

        assertTrue(service.csrfMatches(session.csrfToken, session.csrfToken))
        assertFalse(service.csrfMatches(session.csrfToken, null))
        assertFalse(service.csrfMatches(session.csrfToken, ""))
        assertFalse(service.csrfMatches(session.csrfToken, session.csrfToken.dropLast(1)))
    }

    @Test
    fun `Cookie 工厂为非 HttpOnly CSRF 与安全传输设置一致属性`() {
        val secure = HostAuthCookieSupport.activeCookies("session-id", "csrf-value", secure = true)
        val plain = HostAuthCookieSupport.activeCookies("session-id", "csrf-value", secure = false)

        assertTrue(secure.all { it.contains("Secure") })
        assertTrue(secure.all { it.contains("SameSite=Lax") && it.contains("Path=/") })
        assertTrue(secure.first { it.startsWith("YUUKA_SESSION=") }.contains("HttpOnly"))
        assertFalse(secure.first { it.startsWith("XSRF-TOKEN=") }.contains("HttpOnly"))
        assertTrue(plain.none { it.contains("Secure") })
        assertTrue(
            HostAuthCookieSupport.expiredCookies(true).all {
                it.contains("Secure") && it.contains("Max-Age=0")
            },
        )
    }

    @Test
    fun `同一来源前五次失败允许重试第六次开始限流且窗口可恢复`() {
        val clock = MutableClock(Instant.parse("2026-12-19T00:00:00Z"))
        val limiter = AuthFailureRateLimiter(clock, maxFailures = 5, window = Duration.ofMinutes(1))

        repeat(5) { index ->
            assertFalse(limiter.isLimited("127.0.0.1"), "第 ${index + 1} 次前不应限流")
            limiter.recordFailure("127.0.0.1")
        }
        assertTrue(limiter.isLimited("127.0.0.1"))
        assertFalse(limiter.isLimited("127.0.0.2"), "限流按来源 IP 隔离")
        clock.advance(Duration.ofMinutes(1).plusMillis(1))
        assertFalse(limiter.isLimited("127.0.0.1"), "窗口过后失败记录应过期")

        repeat(5) { limiter.recordFailure("127.0.0.3") }
        limiter.clear("127.0.0.3")
        assertFalse(limiter.isLimited("127.0.0.3"))
    }

    private fun environment(configuredToken: String): StandardEnvironment =
        StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource(
                    "auth-test",
                    mapOf(
                        HostRuntimeProperties.AUTH_TOKEN_ENV to "YUUKA_TEST_UNSET_TOKEN_ENV",
                        HostRuntimeProperties.AUTH_TOKEN to configuredToken,
                    ),
                ),
            )
        }

    private class MutableClock(private var now: Instant) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        fun advance(duration: Duration) {
            now = now.plus(duration)
        }
    }
}
