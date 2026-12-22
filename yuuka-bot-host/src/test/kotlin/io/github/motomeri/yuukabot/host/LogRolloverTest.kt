package io.github.motomeri.yuukabot.host

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy
import ch.qos.logback.core.status.Status
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LogRolloverTest {

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `小阈值滚动会产生归档并按保留期与总量上限清理`() {
        val home = Path.of(System.getProperty("yuuka.home")).toAbsolutePath().normalize()
        val rolloverDirectory = home.resolveSibling("rollover-test")
        assertTrue(rolloverDirectory.startsWith(home.parent))
        deleteTree(rolloverDirectory)
        Files.createDirectories(rolloverDirectory)

        val context = LoggerContext()
        context.setMDCAdapter(LogbackMDCAdapter())
        context.putProperty("ROLLOVER_DIR", rolloverDirectory.toString())
        val configurator = JoranConfigurator()
        configurator.context = context
        val resource = assertNotNull(
            javaClass.classLoader.getResource("logback-rollover-small.xml"),
        )
        configurator.doConfigure(resource)
        val logger = context.getLogger("rollover-test")
        val rootLogger = context.getLogger("ROOT")
        val appender = assertNotNull(rootLogger.getAppender("FILE") as? RollingFileAppender<*>)
        val policy = assertNotNull(
            appender.rollingPolicy as? SizeAndTimeBasedRollingPolicy<ILoggingEvent>,
        )
        val trigger = assertNotNull(policy.timeBasedFileNamingAndTriggeringPolicy)

        try {
            logger.info(payload("day0", 0))
            logger.info(payload("day0", 1))
            logger.info(payload("day0", 2))
            logger.info(payload("day0", 3))
            logger.info(payload("day0", 4))

            val day0Archives = archiveNames(rolloverDirectory)
            val observedFiles = Files.list(rolloverDirectory).use { paths ->
                paths.toList().map { "${it.fileName}:${Files.size(it)}" }
            }
            assertTrue(
                day0Archives.isNotEmpty(),
                "写入超过 1KB 后应产生首个归档, 当前文件=$observedFiles, " +
                    "状态=${context.statusManager.copyOfStatusList}, trigger=$trigger",
            )
            assertTrue(Files.isRegularFile(rolloverDirectory.resolve("rolling.log")))

            val baseTime = System.currentTimeMillis()
            val oneDayMillis = Duration.ofDays(1).toMillis()
            trigger.setCurrentTime(baseTime + oneDayMillis)
            repeat(4) { index -> logger.info(payload("day1", index)) }
            assertTrue(
                archiveNames(rolloverDirectory).any { it !in day0Archives },
                "跨天后应按日期产生新归档",
            )

            // 一次跨过保留窗口, 使 Logback 的周期清理循环覆盖最旧归档.
            trigger.setCurrentTime(baseTime + 4 * oneDayMillis)
            repeat(8) { index -> logger.info(payload("day4", index)) }

            val cleaned = awaitCondition(Duration.ofSeconds(5)) {
                val current = archivedFiles(rolloverDirectory)
                current.none { it.fileName.toString() in day0Archives } &&
                    current.sumOf { Files.size(it) } <= 3 * 1024
            }
            val archives = archivedFiles(rolloverDirectory)
            assertTrue(archives.isNotEmpty())
            assertTrue(cleaned, "Logback 异步清理应在超时内完成, 当前归档=$archives")
            assertTrue(
                archives.none { it.fileName.toString() in day0Archives },
                "maxHistory=2 应删除最旧日期的归档, 当前归档=$archives",
            )
            val archivedBytes = archives.sumOf { Files.size(it) }
            assertTrue(
                archivedBytes <= 3 * 1024,
                "totalSizeCap=3KB 约束归档总量, 实际=$archivedBytes 字节, 文件=$archives",
            )

            val errorStatuses = context.statusManager.copyOfStatusList
                .filter { it.level == Status.ERROR }
            assertTrue(
                errorStatuses.isEmpty(),
                "Logback 配置或滚动不应产生错误状态: $errorStatuses",
            )
            assertEquals(Level.INFO, rootLogger.level)
        } finally {
            context.stop()
            deleteTree(rolloverDirectory)
        }
    }

    private fun payload(day: String, index: Int): String {
        val prefix = "$day-$index:"
        val requiredLength = 360
        val mutable = StringBuilder(prefix)
        var value = 17 + index * 31 + day.length
        while (mutable.length < requiredLength) {
            value = (value * 1103515245 + 12345) and 0x7fffffff
            mutable.append(value.toString(36))
        }
        return mutable.toString()
    }

    private fun archiveNames(directory: Path): Set<String> =
        archivedFiles(directory).map { it.fileName.toString() }.toSet()

    private fun awaitCondition(timeout: Duration, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(10)
        }
        return condition()
    }

    private fun archivedFiles(directory: Path): List<Path> =
        Files.list(directory).use { paths ->
            paths.filter { path ->
                val name = path.fileName.toString()
                name != "rolling.log" &&
                    name.startsWith("rolling.") &&
                    name.endsWith(".log")
            }.sorted().toList()
        }

    private fun deleteTree(directory: Path) {
        if (!Files.exists(directory)) {
            return
        }
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }
}
