package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.boot.HostRuntimeProperties
import org.springframework.core.env.Environment
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 会话 Cookie 与 CSRF Cookie 的固定名称. */
internal object HostAuthCookies {
    const val SESSION = "YUUKA_SESSION"
    const val CSRF = "XSRF-TOKEN"
    const val CSRF_HEADER = "X-CSRF-Token"
}

/**
 * 一个服务端内存会话.
 *
 * @property id 随机会话标识.
 * @property csrfToken 与会话配对的 CSRF 令牌.
 * @property lastAccessMillis 最近访问时间, 由同步方法更新.
 */
internal class HostSession(
    val id: String,
    val csrfToken: String,
    val lastAccessMillis: AtomicLong,
    val cookieIssuedMillis: AtomicLong,
)

/**
 * 一次会话校验结果.
 *
 * @property session 仍有效的会话.
 * @property refreshCookies 是否应重发 Cookie 以延续浏览器侧的空闲期限.
 */
internal data class HostSessionValidation(
    val session: HostSession,
    val refreshCookies: Boolean,
)

/**
 * 每个来源 IP 的固定窗口认证失败限流器.
 *
 * @param clock 用于时间窗口的时钟.
 * @param maxFailures 窗口内允许的最大失败次数.
 * @param window 时间窗口长度.
 */
internal class AuthFailureRateLimiter(
    private val clock: Clock,
    private val maxFailures: Int = 5,
    private val window: Duration = Duration.ofMinutes(1),
) {
    private val failures = ConcurrentHashMap<String, ArrayDeque<Long>>()

    /** 当前是否已达到限流阈值. */
    fun isLimited(ip: String): Boolean = synchronized(lockFor(ip)) {
        val queue = failures[ip] ?: return false
        prune(queue)
        queue.size >= maxFailures
    }

    /** 记录一次失败; 返回记录后是否已触发限流. */
    fun recordFailure(ip: String): Boolean = synchronized(lockFor(ip)) {
        val queue = failures.getOrPut(ip) { ArrayDeque() }
        prune(queue)
        queue.addLast(clock.millis())
        queue.size >= maxFailures
    }

    /** 清除某来源的记录, 供登录成功或测试隔离使用. */
    fun clear(ip: String) {
        synchronized(lockFor(ip)) { failures.remove(ip) }
    }

    private fun lockFor(ip: String): Any = locks.computeIfAbsent(ip) { Any() }

    private fun prune(queue: ArrayDeque<Long>) {
        val cutoff = clock.millis() - window.toMillis()
        while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
    }

    private val locks = ConcurrentHashMap<String, Any>()
}

/**
 * 宿主管理密钥与内存会话服务.
 *
 * 密钥来源顺序为配置的 tokenEnv 环境变量, `yuuka-bot.json.auth.token`; 两者都缺失时生成
 * 临时随机密钥并只在控制台打印一次. 比较使用 SHA-256 摘要的常量时间比较, 密钥不进入日志.
 *
 * @param environment 已注入宿主配置属性的 Spring Environment.
 * @param clock 会话空闲过期所用时钟.
 */
internal class HostAuthService(
    environment: Environment,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val random = SecureRandom()
    private val tokenDigest: ByteArray
    private val sessions = ConcurrentHashMap<String, HostSession>()
    private val limiter = AuthFailureRateLimiter(clock)

    init {
        val tokenEnv = environment.getProperty(HostRuntimeProperties.AUTH_TOKEN_ENV)
            ?.takeIf { it.isNotBlank() } ?: "YUUKA_AUTH_TOKEN"
        val fromEnvironment = environment.getProperty(tokenEnv)?.takeIf { it.isNotBlank() }
        val configured = environment.getProperty(HostRuntimeProperties.AUTH_TOKEN)
            ?.takeIf { it.isNotBlank() }
        val token = fromEnvironment ?: configured
        if (token != null) {
            tokenDigest = digest(token)
        } else {
            val generated = randomToken()
            tokenDigest = digest(generated)
            // 只写入标准输出, 不经过日志系统落盘; 重启后失效.
            println(
                "YuukaBot generated a temporary management token (set $tokenEnv to configure " +
                    "a persistent token): $generated",
            )
        }
    }

    /**
     * 常量时间校验候选管理密钥.
     *
     * @param candidate 请求提供的密钥.
     * @return 是否匹配.
     */
    fun authenticateToken(candidate: String): Boolean =
        MessageDigest.isEqual(tokenDigest, digest(candidate))

    /** 创建一个新的随机会话与配对 CSRF 令牌. */
    fun createSession(): HostSession {
        val id = randomToken()
        val csrf = randomToken()
        val now = clock.millis()
        val session = HostSession(id, csrf, AtomicLong(now), AtomicLong(now))
        sessions[id] = session
        return session
    }

    /**
     * 校验会话并滑动更新空闲时间.
     *
     * @param sessionId 会话 Cookie 中的随机标识.
     * @return 未过期会话; 不存在或空闲超过 30 分钟时为 null.
     */
    fun validateSession(sessionId: String): HostSession? {
        return validateSessionForRequest(sessionId)?.session
    }

    /**
     * 校验会话, 滑动更新空闲时间, 并在距离上次下发 Cookie 达到刷新阈值时要求重发.
     *
     * @param sessionId 会话 Cookie 中的随机标识.
     * @return 有效会话与是否刷新 Cookie; 无效或过期时为 null.
     */
    fun validateSessionForRequest(sessionId: String): HostSessionValidation? {
        val session = sessions[sessionId] ?: return null
        synchronized(session) {
            val now = clock.millis()
            if (now - session.lastAccessMillis.get() > SESSION_IDLE.toMillis()) {
                sessions.remove(sessionId, session)
                return null
            }
            session.lastAccessMillis.set(now)
            val refresh = now - session.cookieIssuedMillis.get() >= COOKIE_REFRESH.toMillis()
            return HostSessionValidation(session, refresh)
        }
    }

    /**
     * 在确认本次活动 Cookie 已写入成功响应之后推进刷新时间, 防止 403/重置响应消耗刷新额度.
     *
     * @param session 已完成 CSRF 校验且响应仍保留新 Set-Cookie 的会话.
     */
    fun markCookiesIssued(session: HostSession) {
        synchronized(session) { session.cookieIssuedMillis.set(clock.millis()) }
    }

    /** 销毁一个会话; 不存在时无害. */
    fun logout(sessionId: String) {
        sessions.remove(sessionId)
    }

    /** 是否已对该来源触发认证失败限流. */
    fun isRateLimited(ip: String): Boolean = limiter.isLimited(ip)

    /** 记录一次认证失败. */
    fun recordFailure(ip: String) {
        limiter.recordFailure(ip)
    }

    /** 清除失败记录, 用于成功登录后的正常化或独立测试. */
    fun clearFailures(ip: String) {
        limiter.clear(ip)
    }

    /** 常量时间比较两个 CSRF 令牌. */
    fun csrfMatches(expected: String, actual: String?): Boolean =
        actual != null && MessageDigest.isEqual(digest(expected), digest(actual))

    private fun randomToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun digest(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))

    private companion object {
        private val SESSION_IDLE: Duration = Duration.ofMinutes(30)
        private val COOKIE_REFRESH: Duration = Duration.ofMinutes(5)
    }
}
