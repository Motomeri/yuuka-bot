package io.github.motomeri.yuukabot.core.ingress

import io.github.motomeri.yuukabot.api.adapter.HostIngress
import io.github.motomeri.yuukabot.api.adapter.IngressBindingException
import io.github.motomeri.yuukabot.api.adapter.IngressConfig
import io.github.motomeri.yuukabot.api.adapter.IngressConnection
import io.github.motomeri.yuukabot.api.adapter.IngressConnectionHandler
import io.github.motomeri.yuukabot.api.adapter.IngressState
import io.github.motomeri.yuukabot.api.adapter.ManagedIngress
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 宿主统一的受管入站监听服务.
 *
 * 每个监听套接字只由本服务登记/关闭; 插件卸载或宿主关闭时由释放入口强制回收.
 */
internal class ManagedIngressService : AutoCloseable {
    private val lock = Any()
    private val bindings = LinkedHashMap<String, MutableList<ManagedIngressImpl>>()
    private val closed = AtomicBoolean(false)

    fun ingressFor(pluginId: String): HostIngress = object : HostIngress {
        override fun listen(config: IngressConfig, handler: IngressConnectionHandler): ManagedIngress =
            open(pluginId, config, handler)
    }

    fun activeCount(pluginId: String? = null): Int = synchronized(lock) {
        if (pluginId == null) bindings.values.sumOf { it.size } else bindings[pluginId]?.size ?: 0
    }

    fun hasUnhealthy(pluginId: String): Boolean = synchronized(lock) {
        bindings[pluginId]?.any { it.state == IngressState.FAILED } == true
    }

    private fun open(pluginId: String, config: IngressConfig, handler: IngressConnectionHandler): ManagedIngressImpl {
        check(!closed.get()) { "Managed ingress service is closed" }
        validateConfig(config)
        val server = ManagedWebSocketServer(pluginId, config, handler, ::remove)
        val binding = ManagedIngressImpl(pluginId, config, server)
        server.attachBinding(binding)
        synchronized(lock) {
            if (closed.get()) {
                throw IngressBindingException("Managed ingress service is closed")
            }
            bindings.getOrPut(pluginId) { mutableListOf() } += binding
        }
        try {
            server.startListening()
            return binding
        } catch (error: Throwable) {
            synchronized(lock) {
                bindings[pluginId]?.remove(binding)
                if (bindings[pluginId]?.isEmpty() == true) bindings.remove(pluginId)
            }
            binding.close()
            if (error is IngressBindingException) throw error
            throw IngressBindingException(
                "Failed to bind managed ingress for plugin $pluginId at ${config.bindAddress}:${config.port}${config.path}: ${error.message}",
                error,
            )
        }
    }

    private fun validateConfig(config: IngressConfig) {
        if (config.port !in 0..65535) throw IngressBindingException("Invalid ingress port: ${config.port}")
        if (!config.path.startsWith("/") || config.path.any { it.isWhitespace() }) {
            throw IngressBindingException("Invalid ingress path: ${config.path}")
        }
        if (config.maxFrameBytes <= 0) throw IngressBindingException("maxFrameBytes must be positive")
        val address = try {
            InetAddress.getByName(config.bindAddress)
        } catch (error: Exception) {
            throw IngressBindingException("Invalid ingress bindAddress: ${config.bindAddress}", error)
        }
        if (!address.isLoopbackAddress && !config.allowNonLoopback) {
            throw IngressBindingException(
                "Refusing non-loopback ingress bind ${config.bindAddress} without allowNonLoopback=true",
            )
        }
    }

    private fun remove(binding: ManagedIngressImpl) {
        synchronized(lock) {
            val list = bindings[binding.pluginId] ?: return
            list.remove(binding)
            if (list.isEmpty()) bindings.remove(binding.pluginId)
        }
    }

    /** 关闭某插件的全部监听; 返回释放数量. */
    fun releasePlugin(pluginId: String): Int {
        val toClose = synchronized(lock) {
            bindings.remove(pluginId)?.toList().orEmpty()
        }
        toClose.forEach { it.close() }
        return toClose.size
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose = synchronized(lock) {
            bindings.values.flatten().also { bindings.clear() }
        }
        toClose.forEach { runCatching { it.close() } }
    }
}

private class ManagedIngressImpl(
    val pluginId: String,
    private val config: IngressConfig,
    private val server: ManagedWebSocketServer,
) : ManagedIngress {
    private val closed = AtomicBoolean(false)

    override val bindAddress: String get() = config.bindAddress
    override val port: Int get() = server.boundPort
    override val path: String get() = config.path
    override val state: IngressState get() = server.state

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            server.stopListening()
        } finally {
            server.removeBinding()
        }
    }
}

private class ManagedWebSocketServer(
    private val pluginId: String,
    private val config: IngressConfig,
    private val handler: IngressConnectionHandler,
    private val onRemove: (ManagedIngressImpl) -> Unit,
) : WebSocketServer(InetSocketAddress(config.bindAddress, config.port)) {
    private val started = CountDownLatch(1)
    private val startupFailure = AtomicReference<Throwable?>(null)
    private val connections = ConcurrentHashMap<WebSocket, IngressConnectionImpl>()
    @Volatile private var binding: ManagedIngressImpl? = null
    @Volatile var state: IngressState = IngressState.STARTING
        private set

    val boundPort: Int get() = address?.port ?: config.port

    fun attachBinding(value: ManagedIngressImpl) {
        binding = value
    }

    fun removeBinding() {
        binding?.let(onRemove)
    }

    fun startListening() {
        try {
            start()
        } catch (error: Throwable) {
            state = IngressState.FAILED
            startupFailure.compareAndSet(null, error)
            started.countDown()
        }
        val ok = try {
            started.await(5, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!ok) {
            state = IngressState.FAILED
            throw IngressBindingException(
                "Managed ingress failed to bind within 5s at ${config.bindAddress}:${config.port}",
            )
        }
        startupFailure.get()?.let { error ->
            state = IngressState.FAILED
            throw IngressBindingException(
                "Failed to bind managed ingress at ${config.bindAddress}:${config.port}: ${error.message}",
                error,
            )
        }
        if (state != IngressState.LISTENING) {
            throw IngressBindingException("Managed ingress did not enter LISTENING state at ${config.bindAddress}:${config.port}")
        }
    }

    fun stopListening() {
        state = IngressState.CLOSED
        try {
            stop(1500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Throwable) {
            logger.warn("Managed ingress server stop failed: pluginId={}, reason={}", pluginId, error.message)
        } finally {
            connections.values.forEach { it.fireClose(1001, "server stopping") }
            connections.clear()
        }
    }

    override fun onStart() {
        state = IngressState.LISTENING
        started.countDown()
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val rawPath = handshake.resourceDescriptor?.substringBefore('?') ?: ""
        if (rawPath != config.path) {
            conn.close(1008, "unknown bridge path")
            return
        }
        val id = java.util.UUID.randomUUID().toString()
        val connection = IngressConnectionImpl(
            connectionId = id,
            remoteAddress = conn.remoteSocketAddress?.address?.hostAddress ?: "unknown",
            socket = conn,
            maxFrameBytes = config.maxFrameBytes,
            onClosed = { connections.remove(conn) },
        )
        connections[conn] = connection
        try {
            handler.onOpen(connection)
        } catch (error: Throwable) {
            logger.error("Ingress connection handler failed on open: pluginId={}", pluginId, error)
            connection.close(1011, "handler failure")
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        val connection = connections.remove(conn)
        connection?.fireClose(code, reason)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val connection = connections[conn] ?: return
        if (message.toByteArray(StandardCharsets.UTF_8).size > config.maxFrameBytes) {
            connection.close(1009, "frame too large")
            return
        }
        try {
            connection.fireText(message)
        } catch (error: Throwable) {
            logger.error("Ingress text handler failed: pluginId={}", pluginId, error)
            connection.fireError(error)
        }
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val connection = connections[conn] ?: return
        val copy = ByteArray(message.remaining())
        message.get(copy)
        if (copy.size > config.maxFrameBytes) {
            connection.close(1009, "frame too large")
            return
        }
        try {
            connection.fireBinary(copy)
        } catch (error: Throwable) {
            logger.error("Ingress binary handler failed: pluginId={}", pluginId, error)
            connection.fireError(error)
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        if (conn != null) {
            connections[conn]?.fireError(ex)
            return
        }
        if (started.count > 0) {
            startupFailure.compareAndSet(null, ex)
            state = IngressState.FAILED
            started.countDown()
        } else {
            state = IngressState.FAILED
            logger.warn("Managed ingress server error: pluginId={}, reason={}", pluginId, ex.message, ex)
        }
    }
}

private class IngressConnectionImpl(
    override val connectionId: String,
    override val remoteAddress: String,
    private val socket: WebSocket,
    private val maxFrameBytes: Int,
    private val onClosed: () -> Unit,
) : IngressConnection {
    @Volatile private var textHandler: ((String) -> Unit)? = null
    @Volatile private var binaryHandler: ((ByteArray) -> Unit)? = null
    @Volatile private var closeHandler: ((Int, String) -> Unit)? = null
    @Volatile private var errorHandler: ((Throwable) -> Unit)? = null
    private val closeFired = AtomicBoolean(false)

    override fun onText(handler: (String) -> Unit) { textHandler = handler }
    override fun onBinary(handler: (ByteArray) -> Unit) { binaryHandler = handler }
    override fun onClose(handler: (Int, String) -> Unit) { closeHandler = handler }
    override fun onError(handler: (Throwable) -> Unit) { errorHandler = handler }

    override fun sendText(text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxFrameBytes) throw IllegalArgumentException("Outbound frame exceeds maxFrameBytes")
        if (socket.isOpen) socket.send(text)
    }

    override fun sendBinary(bytes: ByteArray) {
        if (bytes.size > maxFrameBytes) throw IllegalArgumentException("Outbound frame exceeds maxFrameBytes")
        if (socket.isOpen) socket.send(bytes)
    }

    override fun close(code: Int, reason: String) {
        if (socket.isOpen) socket.close(code, reason.take(120))
    }

    fun fireText(text: String) { textHandler?.invoke(text) }
    fun fireBinary(bytes: ByteArray) { binaryHandler?.invoke(bytes) }
    fun fireError(error: Throwable) { errorHandler?.invoke(error) }
    fun fireClose(code: Int, reason: String) {
        closeHandler?.invoke(code, reason)
        if (closeFired.compareAndSet(false, true)) onClosed()
    }
}

private val logger = LoggerFactory.getLogger(ManagedIngressService::class.java)
