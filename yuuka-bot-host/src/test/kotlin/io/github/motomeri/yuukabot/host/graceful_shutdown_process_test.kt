package io.github.motomeri.yuukabot.host

import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GracefulShutdownProcessTest {

    @Test
    fun `独立子进程正常关闭时排空管线并以退出码零结束`() {
        val processHome = Path.of(System.getProperty("yuuka.home"))
            .resolveSibling("graceful-process-home")
            .toAbsolutePath()
            .normalize()
        assertTrue(processHome.startsWith(Path.of(System.getProperty("yuuka.home")).parent))
        deleteTree(processHome)
        Files.createDirectories(processHome)

        val javaExecutable = Path.of(
            System.getProperty("java.home"),
            "bin",
            if (isWindows()) "java.exe" else "java",
        )
        val process = ProcessBuilder(
            javaExecutable.toString(),
            "-Dyuuka.home=$processHome",
            "-cp",
            System.getProperty("java.class.path"),
            GracefulShutdownSmokeMain::class.java.name,
        )
            .redirectErrorStream(true)
            .start()

        val output = StringBuilder()
        val outputLock = Any()
        val reader = Thread.ofPlatform().name("graceful-smoke-output-reader").start {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    synchronized(outputLock) {
                        output.appendLine(line)
                    }
                }
            }
        }

        try {
            val exitedNormally = process.waitFor(30, TimeUnit.SECONDS)
            if (!exitedNormally) {
                process.destroyForcibly()
            }
            assertTrue(exitedNormally, "子进程应在 30 秒内自行正常退出")
            reader.join(5_000)
            assertFalse(reader.isAlive, "输出读取线程应随子进程结束")
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }

        val captured = synchronized(outputLock) { output.toString() }
        assertEquals(0, process.exitValue(), "正常关闭应返回退出码 0, 输出:\n$captured")

        val logFile = processHome.resolve("logs").resolve("yuuka-bot.log")
        assertTrue(Files.isRegularFile(logFile), "子进程应生成 $logFile")
        val logContent = Files.readString(logFile)
        assertTrue(logContent.contains("Bot runtime started: onlineBots=0"))
        assertTrue(logContent.contains("Host ready: publishing event"))
        assertTrue(logContent.contains("Stopping Bot runtime"))
        assertTrue(logContent.contains("Inbound message pipeline drained"))
        assertTrue(logContent.contains("Bot runtime stopped"))
        assertFalse(
            logContent.contains(" WARN ") ||
                logContent.contains(" ERROR ") ||
                logContent.contains("Exception") ||
                logContent.contains("Throwable"),
            "正常启动与关闭日志不应包含告警或异常:\n$logContent",
        )

        val stdoutLines = captured.lines().filter { it.isNotBlank() }
        val logLines = logContent.lines().filter { it.isNotBlank() }
        assertEquals(logLines, stdoutLines, "子进程控制台输出应与实际落盘日志逐行一致")
    }

    private fun deleteTree(directory: Path) {
        if (!Files.exists(directory)) {
            return
        }
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
}
