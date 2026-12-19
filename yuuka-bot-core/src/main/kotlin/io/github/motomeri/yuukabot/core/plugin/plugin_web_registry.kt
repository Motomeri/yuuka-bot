package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.event.Subscription
import io.github.motomeri.yuukabot.sdk.web.PluginWebRoutes
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.web.servlet.function.HandlerFunction
import org.springframework.web.servlet.function.RequestPredicates
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.RouterFunctions
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse
import java.time.Duration
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 插件独立路由的宿主动态注册表.
 *
 * 宿主只向 Spring 暴露一个稳定的复合 [RouterFunction], 每次请求查询本表. 每个插件的路由
 * 被嵌套在 `/plugin-web/{pluginId}{web.basePath}` 下, 并在调用处理器时切换 TCCL 与统计
 * 在途请求. 摘除路由后新请求立即返回无匹配, 已进入的请求仍可完成.
 */
internal class PluginWebRegistry {

    private val deployments = ConcurrentHashMap<String, Deployment>()

    /**
     * 为已创建类加载器的插件开放路由部署.
     *
     * @param pluginId 插件 ID.
     * @param basePath 已规范化的 `web.basePath`.
     * @param publicPaths 相对 `basePath` 的匿名路径.
     * @param classLoader 调用插件处理器时设置的 TCCL.
     */
    fun open(
        pluginId: String,
        basePath: String,
        publicPaths: List<String>,
        classLoader: ClassLoader,
    ) {
        val deployment = Deployment(pluginId, basePath, publicPaths, classLoader)
        val previous = deployments.put(pluginId, deployment)
        previous?.deactivate()
    }

    /** 返回指定插件的路由注册入口; 路由尚未开放时抛出状态异常. */
    fun routesFor(pluginId: String): PluginWebRoutes {
        val deployment = deployments[pluginId]
            ?: throw IllegalStateException("Plugin web deployment is not open: $pluginId")
        return object : PluginWebRoutes {
            override fun register(routes: RouterFunction<ServerResponse>): Subscription {
                check(deployment.active.get()) { "Plugin web deployment is closed: $pluginId" }
                deployment.routes += routes
                val closed = AtomicBoolean(false)
                return object : Subscription {
                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            deployment.routes.remove(routes)
                        }
                    }
                }
            }
        }
    }

    /** 判断请求路径是否命中任何插件的公开路由白名单. */
    fun isPublic(pluginId: String, requestPath: String): Boolean {
        val deployment = deployments[pluginId] ?: return false
        if (!deployment.active.get()) return false
        return deployment.publicPaths.any { publicPath ->
            val full = deployment.publicPrefix + if (publicPath == "/") "" else publicPath
            when {
                publicPath == "/" -> requestPath == deployment.publicPrefix ||
                    requestPath.startsWith(deployment.publicPrefix + "/")

                publicPath.endsWith("/**") -> {
                    val prefix = deployment.publicPrefix + publicPath.removeSuffix("/**")
                    requestPath == prefix || requestPath.startsWith("$prefix/")
                }

                else -> requestPath == full
            }
        }
    }

    /** 创建宿主唯一的稳定复合路由函数. */
    fun compositeRouter(): RouterFunction<ServerResponse> = RouterFunction { request ->
        route(request)
    }

    /** 停止插件新请求准入并等待在途处理器结束; 超时返回 false. */
    fun quiesce(pluginId: String, timeout: Duration = Duration.ofSeconds(5)): Boolean {
        val deployment = deployments[pluginId] ?: return true
        deployment.active.set(false)
        return deployment.awaitIdle(timeout)
    }

    /** 在插件子容器关闭后彻底移除部署对象. */
    fun remove(pluginId: String) {
        deployments.remove(pluginId)?.deactivate()
    }

    private fun route(request: ServerRequest): Optional<HandlerFunction<ServerResponse>> {
        val path = request.path()
        for (deployment in deployments.values) {
            if (!deployment.active.get()) continue
            val fullPrefix = deployment.publicPrefix
            if (path != fullPrefix && !path.startsWith("$fullPrefix/")) continue
            if (deployment.routes.isEmpty()) return Optional.empty()
            val combined = RouterFunction<ServerResponse> { nestedRequest ->
                for (candidate in deployment.routes) {
                    val handler = candidate.route(nestedRequest)
                    if (handler.isPresent) return@RouterFunction handler
                }
                Optional.empty()
            }
            val nested = RouterFunctions.nest(
                RequestPredicates.path(fullPrefix),
                combined,
            )
            val matched = nested.route(request)
            if (matched.isEmpty) continue
            return matched.map { handler ->
                HandlerFunction<ServerResponse> { nestedRequest ->
                    deployment.inFlight.incrementAndGet()
                    val previous = Thread.currentThread().contextClassLoader
                    Thread.currentThread().contextClassLoader = deployment.classLoader
                    try {
                        handler.handle(nestedRequest)
                    } catch (error: Exception) {
                        logger.error(
                            "Plugin web route failed, pluginId={}, path={}",
                            deployment.pluginId,
                            path,
                            error,
                        )
                        ServerResponse.status(500)
                            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                            .body(
                                mapOf(
                                    "title" to "INTERNAL_ERROR",
                                    "status" to 500,
                                    "detail" to "Plugin route failed",
                                    "pluginId" to deployment.pluginId,
                                ),
                            )
                    } finally {
                        Thread.currentThread().contextClassLoader = previous
                        deployment.inFlight.decrementAndGet()
                    }
                }
            }
        }
        return Optional.empty()
    }

    private inner class Deployment(
        val pluginId: String,
        basePath: String,
        publicPaths: List<String>,
        val classLoader: ClassLoader,
    ) {
        val active = AtomicBoolean(true)
        val routes = CopyOnWriteArrayList<RouterFunction<ServerResponse>>()
        val inFlight = AtomicInteger(0)
        val publicPrefix: String =
            "/plugin-web/$pluginId" + if (basePath == "/") "" else basePath
        val publicPaths: List<String> = publicPaths.map { normalizePublic(it) }

        fun deactivate() {
            active.set(false)
            routes.clear()
        }

        fun awaitIdle(timeout: Duration): Boolean {
            val deadline = System.nanoTime() + timeout.toNanos()
            while (inFlight.get() > 0) {
                if (System.nanoTime() >= deadline) return false
                java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5),
                )
            }
            return true
        }

        private fun normalizePublic(raw: String): String {
            if (raw == "/") return "/"
            if (raw.endsWith("/**")) return raw
            val segments = raw.split('/').filter { it.isNotEmpty() }
            return "/" + segments.joinToString("/")
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PluginWebRegistry::class.java)
    }
}
