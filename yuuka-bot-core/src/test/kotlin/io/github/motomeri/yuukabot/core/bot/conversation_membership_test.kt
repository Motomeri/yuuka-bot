package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.ChannelId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.core.testsupport.MutableClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConversationMembershipTest {

    private val clock = MutableClock()
    private val group = MessageTarget.Group(GroupId.parse("qq:100"))
    private val otherGroup = MessageTarget.Group(GroupId.parse("qq:200"))
    private val channel = MessageTarget.Channel(ChannelId.parse("discord:300"))
    private val privateTarget = MessageTarget.Private(UserId.parse("qq:42"))
    private val alice = BotId.parse("qq:10001")
    private val bob = BotId.parse("qq:10002")
    private val membership = ConversationMembership(
        ttl = Duration.ofMinutes(10),
        clock = clock,
    )

    @Test
    fun `只观察群聊与频道并忽略私聊`() {
        membership.observe(group, alice)
        membership.observe(channel, alice)
        membership.observe(privateTarget, alice)

        assertEquals(setOf(alice), membership.bots(group))
        assertEquals(setOf(alice), membership.bots(channel))
        assertTrue(membership.bots(privateTarget).isEmpty())
        assertEquals(2, membership.trackedObservations())
    }

    @Test
    fun `观察在 TTL 边界过期`() {
        membership.observe(group, alice)

        clock.advance(Duration.ofMinutes(10).minusNanos(1))
        assertEquals(setOf(alice), membership.bots(group))

        clock.advance(Duration.ofNanos(1))
        assertTrue(membership.bots(group).isEmpty())
        assertEquals(0, membership.trackedObservations())
    }

    @Test
    fun `再次观察会从当前时间续期`() {
        membership.observe(group, alice)
        clock.advance(Duration.ofMinutes(9))
        membership.observe(group, alice)

        clock.advance(Duration.ofMinutes(1))
        assertEquals(setOf(alice), membership.bots(group))

        clock.advance(Duration.ofMinutes(9))
        assertTrue(membership.bots(group).isEmpty())
    }

    @Test
    fun `不同会话观察隔离且保持首次观察顺序`() {
        membership.observe(group, alice)
        membership.observe(otherGroup, bob)
        membership.observe(group, bob)
        membership.observe(channel, alice)

        assertEquals(listOf(alice, bob), membership.bots(group).toList())
        assertEquals(listOf(bob), membership.bots(otherGroup).toList())
        assertEquals(listOf(alice), membership.bots(channel).toList())
    }

    @Test
    fun `主动清理只移除过期项并返回数量`() {
        membership.observe(group, alice)
        membership.observe(group, bob)
        clock.advance(Duration.ofMinutes(5))
        membership.observe(group, bob)
        clock.advance(Duration.ofMinutes(5))

        assertEquals(1, membership.purgeExpired())
        assertEquals(setOf(bob), membership.bots(group))
        assertEquals(1, membership.trackedObservations())

        clock.advance(Duration.ofMinutes(5))
        assertEquals(1, membership.purgeExpired())
        assertEquals(0, membership.trackedObservations())
        assertEquals(0, membership.purgeExpired())
    }

    @Test
    fun `非正 TTL 被拒绝`() {
        assertFailsWith<IllegalArgumentException> {
            ConversationMembership(ttl = Duration.ZERO, clock = clock)
        }
        assertFailsWith<IllegalArgumentException> {
            ConversationMembership(ttl = Duration.ofSeconds(-1), clock = clock)
        }
    }
}
