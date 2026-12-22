package io.github.motomeri.yuukabot.api.adapter

/**
 * 宿主管理的入站监听设施.
 *
 * 适配器只提交绑定配置与帧处理器; 套接字生命周期、健康状态和停机回收由宿主跟踪.
 * 绑定失败必须同步抛出 [IngressBindingException], 不留下半监听状态.
 */
interface HostIngress {
    fun listen(config: IngressConfig, handler: IngressConnectionHandler): ManagedIngress
}

data class IngressConfig(
    val bindAddress: String = "127.0.0.1",
    val port: Int = 27182,
    val path: String = "/mock-bridge/v1",
    val allowNonLoopback: Boolean = false,
    val maxFrameBytes: Int = 1_048_576,
    val heartbeatSeconds: Int = 10,
)

fun interface IngressConnectionHandler {
    fun onOpen(connection: IngressConnection)
}

/** 一条已接受的受管入站连接; 实现可跨线程调用发送与关闭. */
interface IngressConnection {
    val connectionId: String
    val remoteAddress: String
    fun onText(handler: (String) -> Unit)
    fun onBinary(handler: (ByteArray) -> Unit)
    fun onClose(handler: (Int, String) -> Unit)
    fun onError(handler: (Throwable) -> Unit)
    fun sendText(text: String)
    fun sendBinary(bytes: ByteArray)
    fun close(code: Int, reason: String)
}

enum class IngressState { STARTING, LISTENING, CLOSED, FAILED }

/** 由宿主回收的监听句柄. */
interface ManagedIngress : AutoCloseable {
    val bindAddress: String
    val port: Int
    val path: String
    val state: IngressState
    override fun close()
}

class IngressBindingException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
