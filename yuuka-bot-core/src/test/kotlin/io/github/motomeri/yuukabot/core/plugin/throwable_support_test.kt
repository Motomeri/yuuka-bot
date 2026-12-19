package io.github.motomeri.yuukabot.core.plugin

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ThrowableSupportTest {

    @Test
    fun `沿 cause 与 suppressed 链查找并识别 VM 级错误`() {
        val oom = OutOfMemoryError("simulated")
        assertEquals(oom, IllegalStateException("outer", RuntimeException("mid", oom)).findVirtualMachineError())
        val suppressed = IllegalStateException("outer").apply { addSuppressed(StackOverflowError("simulated")) }
        assertEquals(suppressed.suppressed.single(), suppressed.findVirtualMachineError())
        assertNull(IllegalStateException("ordinary").findVirtualMachineError())
    }
}
