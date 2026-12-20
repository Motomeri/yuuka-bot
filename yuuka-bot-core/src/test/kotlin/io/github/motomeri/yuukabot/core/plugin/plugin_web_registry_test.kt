package io.github.motomeri.yuukabot.core.plugin

import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.RouterFunctions
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginWebRegistryTest {

    @Test
    fun `路由匹配即占用在途名额且 quiesce 等待 handler 完成`() {
        val registry = PluginWebRegistry()
        registry.open("web-unit", "/", emptyList(), javaClass.classLoader)
        val entered = CountDownLatch(1)
        val releaseHandler = CountDownLatch(1)
        val handlerDone = CountDownLatch(1)
        val routes = RouterFunctions.route()
            .GET("/work") {
                entered.countDown()
                releaseHandler.await(2, TimeUnit.SECONDS)
                handlerDone.countDown()
                ServerResponse.ok().body("done")
            }
            .build()
        registry.routesFor("web-unit").register(routes)
        val request = request("/plugin-web/web-unit/work")
        val handler = registry.compositeRouter().route(request).orElseThrow()

        val quiesceReturned = CountDownLatch(1)
        val quiesced = AtomicBoolean(false)
        val quiesceThread = Thread.ofPlatform().name("web-quiesce").start {
            quiesced.set(registry.quiesce("web-unit", Duration.ofMillis(1_200)))
            quiesceReturned.countDown()
        }
        assertFalse(
            quiesceReturned.await(100, TimeUnit.MILLISECONDS),
            "路由已匹配但 handler 尚未调用时也属于在途",
        )
        val handlerThread = Thread.ofPlatform().start { handler.handle(request) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertFalse(quiesceReturned.await(100, TimeUnit.MILLISECONDS))
        releaseHandler.countDown()
        assertTrue(handlerDone.await(2, TimeUnit.SECONDS))
        handlerThread.join(1_000)
        assertTrue(quiesceReturned.await(2, TimeUnit.SECONDS))
        quiesceThread.join(1_000)
        assertTrue(quiesced.get())
        assertTrue(
            registry.compositeRouter().route(request("/plugin-web/web-unit/work")).isEmpty,
            "quiesce 后不得再受理新请求",
        )
    }

    @Test
    fun `异步函数式响应被显式拒绝并释放在先名额`() {
        val registry = PluginWebRegistry()
        registry.open("web-async", "/", emptyList(), javaClass.classLoader)
        registry.routesFor("web-async").register(
            RouterFunctions.route()
                .GET("/async") { ServerResponse.async("late") }
                .build(),
        )
        val request = request("/plugin-web/web-async/async")
        val handler = registry.compositeRouter().route(request).orElseThrow()

        val response = handler.handle(request)

        assertEquals(500, response.statusCode().value())
        assertTrue(registry.quiesce("web-async", Duration.ofMillis(100)))
    }

    @Test
    fun `SSE 与流式响应在消费者执行前被拒绝并立即释放名额`() {
        val sseConsumed = AtomicBoolean(false)
        val streamConsumed = AtomicBoolean(false)
        for (mode in listOf("sse", "stream")) {
            val registry = PluginWebRegistry()
            registry.open("web-stream", "/", emptyList(), javaClass.classLoader)
            registry.routesFor("web-stream").register(
                RouterFunctions.route()
                    .GET("/sse") {
                        ServerResponse.sse { builder ->
                            sseConsumed.set(true)
                            builder.send("event")
                        }
                    }
                    .GET("/stream") {
                        ServerResponse.ok().stream { builder ->
                            streamConsumed.set(true)
                            builder.write("body")
                            builder.complete()
                        }
                    }
                    .build(),
            )
            val path = "/plugin-web/web-stream/$mode"
            val request = request(path)
            val handler = registry.compositeRouter().route(request).orElseThrow()
            val response = handler.handle(request)
            assertEquals(500, response.statusCode().value(), path)
            assertTrue(registry.quiesce("web-stream", Duration.ofMillis(100)), path)
        }
        assertFalse(sseConsumed.get(), "被拒绝的 SSE 消费者不得执行")
        assertFalse(streamConsumed.get(), "被拒绝的流式响应体不得执行")
    }

    @Test
    fun `主动 startAsync 在进入插件 handler 前被明确拒绝并立即释放名额`() {
        val registry = PluginWebRegistry()
        registry.open("web-start-async", "/", emptyList(), javaClass.classLoader)
        val asyncRef = AtomicReference<jakarta.servlet.AsyncContext>()
        registry.routesFor("web-start-async").register(
            RouterFunctions.route()
                .GET("/defer") { serverRequest ->
                    asyncRef.set(serverRequest.servletRequest().startAsync())
                    ServerResponse.ok().body("started")
                }
                .build(),
        )
        val request = request("/plugin-web/web-start-async/defer")
        val handler = registry.compositeRouter().route(request).orElseThrow()
        val response = handler.handle(request)
        assertEquals(500, response.statusCode().value())
        kotlin.test.assertNull(asyncRef.get(), "startAsync 必须失败且不能创建异步上下文")
        assertTrue(registry.quiesce("web-start-async", Duration.ofMillis(100)))
    }

    @Test
    fun `解包原始请求启动的异步不得提前释放名额`() {
        val registry = PluginWebRegistry()
        registry.open("web-unwrap-async", "/", emptyList(), javaClass.classLoader)
        val async = AtomicReference<jakarta.servlet.AsyncContext>()
        registry.routesFor("web-unwrap-async").register(
            RouterFunctions.route().GET("/escape") { serverRequest ->
                val wrapper = serverRequest.servletRequest() as jakarta.servlet.http.HttpServletRequestWrapper
                val original = wrapper.request as jakarta.servlet.http.HttpServletRequest
                async.set(original.startAsync())
                ServerResponse.ok().body("escaped")
            }.build(),
        )
        val request = request("/plugin-web/web-unwrap-async/escape")
        val response = registry.compositeRouter().route(request).orElseThrow().handle(request)
        assertEquals(500, response.statusCode().value())
        assertTrue(async.get() != null)
        assertFalse(
            registry.quiesce("web-unwrap-async", Duration.ofMillis(100)),
            "未受容器保护的异步逃逸路径不得判定空闲或释放 ticket",
        )
        async.get().complete()
    }

    @Test
    fun `解包启动异步后抛异常仍不得提前释放名额`() {
        val registry = PluginWebRegistry()
        registry.open("web-unwrap-throw", "/", emptyList(), javaClass.classLoader)
        val async = AtomicReference<jakarta.servlet.AsyncContext>()
        registry.routesFor("web-unwrap-throw").register(
            RouterFunctions.route().GET("/escape") { serverRequest ->
                val wrapper = serverRequest.servletRequest() as jakarta.servlet.http.HttpServletRequestWrapper
                async.set((wrapper.request as jakarta.servlet.http.HttpServletRequest).startAsync())
                throw IllegalStateException("after async")
            }.build(),
        )
        val request = request("/plugin-web/web-unwrap-throw/escape")
        val response = registry.compositeRouter().route(request).orElseThrow().handle(request)
        assertEquals(500, response.statusCode().value())
        assertTrue(async.get() != null)
        assertFalse(registry.quiesce("web-unwrap-throw", Duration.ofMillis(100)))
        async.get().complete()
    }

    private fun request(path: String): ServerRequest {
        val servletRequest = MockHttpServletRequest("GET", path).apply {
            requestURI = path
            servletPath = path
            isAsyncSupported = true
        }
        return ServerRequest.create(servletRequest, emptyList())
    }
}
