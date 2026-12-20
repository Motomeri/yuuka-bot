package io.github.motomeri.yuukabot.core.web

import io.github.motomeri.yuukabot.core.plugin.PluginOperationException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import java.net.URI

/**
 * 将插件/配置业务错误映射为 RFC 9457 ProblemDetail.
 *
 * 响应不包含堆栈, 文件系统路径或密钥. 逐字段配置错误放在扩展字段 `errors[]` 中.
 */
@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
internal class ApiExceptionHandler {

    /**
     * 生成稳定的 ProblemDetail 响应.
     *
     * @param error 协调器抛出的业务异常.
     * @param request 当前 HTTP 请求, 用于 `instance`.
     */
    @ExceptionHandler(PluginOperationException::class)
    fun handle(
        error: PluginOperationException,
        request: HttpServletRequest,
    ): ResponseEntity<ProblemDetail> {
        val status = statusFor(error.code)
        val detail = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), error.message)
        detail.title = error.code
        detail.instance = URI.create(request.requestURI ?: "/")
        detail.setProperty("code", error.code)
        error.pluginId?.let { detail.setProperty("pluginId", it) }
        detail.setProperty(
            "errors",
            error.errors.map { linkedMapOf("path" to it.path, "message" to it.message) },
        )
        val builder = ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        if (error.retryAfter) builder.header(HttpHeaders.RETRY_AFTER, "1")
        if (status == HttpStatus.UNAUTHORIZED.value()) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        }
        return builder.body(detail)
    }

    private fun statusFor(code: String): Int = when (code) {
        "AUTH_REQUIRED" -> 401
        "AUTH_RATE_LIMITED" -> 429
        "CSRF_INVALID" -> 403
        "PLUGIN_NOT_FOUND" -> 404
        "BOT_NOT_FOUND" -> 404
        "PLUGIN_BUSY", "PLUGIN_NOT_UNLOADABLE", "PLUGIN_NOT_LOADABLE",
        "PLUGIN_DEPENDENCY_NOT_READY" -> 409
        "PLUGIN_OPERATION_FAILED" -> 500
        "CONFIG_INVALID", "CONFIG_RELOAD_FAILED" -> 422
        "INVALID_REQUEST" -> 400
        else -> 500
    }
}
