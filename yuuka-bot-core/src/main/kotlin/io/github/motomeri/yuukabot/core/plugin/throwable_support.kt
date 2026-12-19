package io.github.motomeri.yuukabot.core.plugin

/**
 * 沿 cause/suppressed 图查找第一个 VM 级错误.
 *
 * PF4J/桥接层可能用普通异常包装插件构造或启动抛出的 OOM/StackOverflowError; 清理完成后
 * 必须重抛原始 VM Error, 不能把它降级为可恢复的插件启动失败.
 */
internal fun Throwable.findVirtualMachineError(): VirtualMachineError? {
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    fun visit(error: Throwable): VirtualMachineError? {
        if (!visited.add(error)) return null
        if (error is VirtualMachineError) return error
        val cause = error.cause
        if (cause != null) visit(cause)?.let { return it }
        for (suppressed in error.suppressed) visit(suppressed)?.let { return it }
        return null
    }
    return visit(this)
}
