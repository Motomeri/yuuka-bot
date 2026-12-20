package io.github.motomeri.yuukabot.core.testsupport

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** 可推进时间的测试时钟. */
internal class MutableClock(
    private var current: Instant = Instant.parse("2026-12-19T10:00:00Z"),
    private val zone: ZoneId = ZoneOffset.UTC,
) : Clock() {
    override fun instant(): Instant = current
    override fun getZone(): ZoneId = zone
    override fun withZone(zone: ZoneId): Clock = MutableClock(current, zone)
    fun advance(duration: Duration) { current = current.plus(duration) }
    fun set(instant: Instant) { current = instant }
}
