package io.github.motomeri.yuukabot.core.bot

import io.github.motomeri.yuukabot.api.adapter.Admission
import io.github.motomeri.yuukabot.api.adapter.BotActionKind
import io.github.motomeri.yuukabot.api.adapter.BotAttachmentSpec
import io.github.motomeri.yuukabot.api.adapter.BotCapabilities
import io.github.motomeri.yuukabot.api.adapter.DetachReason
import io.github.motomeri.yuukabot.api.adapter.ObservationRejection
import io.github.motomeri.yuukabot.api.adapter.SnapshotMode
import io.github.motomeri.yuukabot.api.bot.ActionTicket
import io.github.motomeri.yuukabot.api.bot.BotActionCommand
import io.github.motomeri.yuukabot.api.bot.BotActionEndpoint
import io.github.motomeri.yuukabot.api.bot.BotActionError
import io.github.motomeri.yuukabot.api.bot.BotActionRequest
import io.github.motomeri.yuukabot.api.bot.BotActionResult
import io.github.motomeri.yuukabot.api.bot.BotActionValue
import io.github.motomeri.yuukabot.api.bot.BotConnectionState
import io.github.motomeri.yuukabot.api.bot.BotId
import io.github.motomeri.yuukabot.api.bot.BotOutboundMessage
import io.github.motomeri.yuukabot.api.bot.BotSnapshot
import io.github.motomeri.yuukabot.api.bot.DeliveryId
import io.github.motomeri.yuukabot.api.bot.GroupId
import io.github.motomeri.yuukabot.api.bot.GroupMemberView
import io.github.motomeri.yuukabot.api.bot.GroupRole
import io.github.motomeri.yuukabot.api.bot.GroupView
import io.github.motomeri.yuukabot.api.bot.InstallationEpoch
import io.github.motomeri.yuukabot.api.bot.LogicalEventId
import io.github.motomeri.yuukabot.api.bot.RoutedSendResult
import io.github.motomeri.yuukabot.api.bot.StreamId
import io.github.motomeri.yuukabot.api.bot.UnboundOutboundMessage
import io.github.motomeri.yuukabot.api.bot.UserId
import io.github.motomeri.yuukabot.api.event.ActorRef
import io.github.motomeri.yuukabot.api.event.BotOnlineEvent
import io.github.motomeri.yuukabot.api.event.BotStateResynchronizedEvent
import io.github.motomeri.yuukabot.api.event.EventBus
import io.github.motomeri.yuukabot.api.event.EventDeduplication
import io.github.motomeri.yuukabot.api.event.MessageEvent
import io.github.motomeri.yuukabot.api.event.MessageRecalledEvent
import io.github.motomeri.yuukabot.api.message.Message
import io.github.motomeri.yuukabot.api.message.MessageId
import io.github.motomeri.yuukabot.api.message.MessageTarget
import io.github.motomeri.yuukabot.api.message.TextSegment
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BotSystemTest {
    private val epoch = InstallationEpoch("mock:ep_test")
    private val stream = StreamId("mock:s_test")
    private val human = UserId.parse("mock:u_human")
    private val groupId = GroupId.parse("mock:g_one")

    private fun bot(name: String) = BotId.parse("mock:u_$name")

    private fun snapshot(botId: BotId, seq: Long = 0, rev: Long = 1, inGroup: Boolean = false, friends: Set<UserId> = emptySet()): BotSnapshot =
        BotSnapshot(
            botId = botId, asOfRev = rev, asOfSeq = seq, displayName = botId.value.id,
            friends = friends,
            groups = if (inGroup) listOf(
                GroupView(
                    groupId, "G", human, false,
                    listOf(GroupMemberView(botId.toString().toUserId(), GroupRole.MEMBER), GroupMemberView(human, GroupRole.OWNER)),
                ),
            ) else emptyList(),
        )

    private fun String.toUserId() = UserId.parse("mock:u_${substringAfter(':').removePrefix("u_")}")

    private class TestEndpoint(var handler: (BotActionCommand) -> BotActionResult = { command ->
        when (val req = command.request) {
            is BotActionRequest.SendMessage -> BotActionResult.Success(command.ticket, BotActionValue.MessageSent(MessageId.parse("mock:m_test"), 1), 1)
            else -> BotActionResult.Success(command.ticket, BotActionValue.Empty, 1)
        }
    }) : BotActionEndpoint {
        val calls = CopyOnWriteArrayList<BotActionCommand>()
        override fun execute(command: BotActionCommand): BotActionResult {
            calls += command
            return handler(command)
        }
    }

    private class Fixture(val seed: Long = 1L) {
        val bus = EventBusImpl()
        val system = BotSystem(bus, random = Random(seed))
        var pluginAttached = false
        fun runtime(plugin: String = "mock-adapter"): io.github.motomeri.yuukabot.api.adapter.AdapterRuntime {
            if (!pluginAttached) {
                system.registerPlugin(plugin, "mock")
                pluginAttached = true
            }
            return system.adapterRuntime(plugin, object : io.github.motomeri.yuukabot.api.adapter.HostIngress {
                override fun listen(config: io.github.motomeri.yuukabot.api.adapter.IngressConfig, handler: io.github.motomeri.yuukabot.api.adapter.IngressConnectionHandler) =
                    error("not used")
            })
        }
    }

    private fun activate(BotSystem: Fixture, runtime: io.github.motomeri.yuukabot.api.adapter.AdapterRuntime, botId: BotId, snapshot: BotSnapshot, endpoint: TestEndpoint = TestEndpoint()): io.github.motomeri.yuukabot.api.adapter.BotAttachment {
        val attachment = runtime.attachBot(
            BotAttachmentSpec(botId, epoch, stream, BotCapabilities(actions = BotActionKind.entries.toSet())),
            endpoint,
        )
        assertEquals(Admission.Accepted, attachment.installSnapshot(snapshot, SnapshotMode.INITIAL))
        assertEquals(Admission.Accepted, attachment.activate())
        return attachment
    }

    @Test
    fun `挂接 快照 激活推进目录并发布生命周期`() {
        val fixture = Fixture()
        val online = CopyOnWriteArrayList<BotOnlineEvent>()
        fixture.bus.subscribe(BotOnlineEvent::class.java) { online += it }
        val runtime = fixture.runtime()
        val b1 = bot("b1")
        val attachment = runtime.attachBot(BotAttachmentSpec(b1, epoch, stream, BotCapabilities()), TestEndpoint())
        assertEquals(BotConnectionState.SYNCING, fixture.system.get(b1)?.state)
        assertNull(fixture.system.bot(b1))
        assertEquals(Admission.Accepted, attachment.installSnapshot(snapshot(b1), SnapshotMode.INITIAL))
        assertEquals(Admission.Accepted, attachment.activate())
        val entry = fixture.system.get(b1)
        assertEquals(BotConnectionState.ACTIVE, entry?.state)
        assertEquals(attachment.connectionId, entry?.connectionId)
        assertNotNull(fixture.system.bot(b1))
        assertEquals(listOf(b1), online.map { it.botId })
        fixture.system.close()
    }

    @Test
    fun `入站校验顺序 重复与可见性`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        val b1 = bot("b1")
        val endpoint = TestEndpoint()
        val attachment = activate(fixture, runtime, b1, snapshot(b1, inGroup = true), endpoint)
        val events = CopyOnWriteArrayList<MessageEvent>()
        fixture.bus.subscribe(MessageEvent::class.java) { events += it }
        fun message(seq: Long, id: String, logical: String = "mock:evt_$id", sender: UserId = human) = MessageEvent(
            observerBotId = b1, target = MessageTarget.Group(groupId), messageId = MessageId.parse("mock:m_$id"),
            senderId = sender, senderName = "H", message = Message.text("x"),
            logicalEventId = LogicalEventId(logical), deliveryId = DeliveryId("dlv_$id"), installationEpoch = epoch,
            streamId = stream, seq = seq, commitRev = seq, occurredAt = Instant.now(),
        )
        assertEquals(Admission.SequenceGap(1, 2), attachment.submit(message(2, "a")))
        assertEquals(Admission.Accepted, attachment.submit(message(1, "a")))
        assertEquals(Admission.AcceptedDuplicate, attachment.submit(message(1, "a")))
        assertEquals(1, events.size)
        assertEquals(1, fixture.system.view(b1)?.asOfSeq)

        // Bot 作为管理员撤回他人消息时 operator=自己 是合法的, 不应成为毒事件.
        val recall = MessageRecalledEvent(
            observerBotId = b1, target = MessageTarget.Group(groupId), messageId = MessageId.parse("mock:m_unknown"),
            operator = ActorRef.User(UserId.parse(b1.toString())),
            logicalEventId = LogicalEventId("mock:evt_recall"), deliveryId = DeliveryId("dlv_recall"),
            installationEpoch = epoch, streamId = stream, seq = 2, commitRev = 2, occurredAt = Instant.now(),
        )
        assertEquals(Admission.Accepted, attachment.submit(recall))

        // 群外 Bot 伪造群消息 -> 永久可见性拒绝, 不更新视图, 不进入监听器.
        val outside = bot("outside")
        val outsideAttachment = activate(fixture, runtime, outside, snapshot(outside, inGroup = false))
        val forged = MessageEvent(
            observerBotId = outside, target = MessageTarget.Group(groupId), messageId = MessageId.parse("mock:m_forged"),
            senderId = human, senderName = "H", message = Message.text("x"),
            logicalEventId = LogicalEventId("mock:evt_forged"), deliveryId = DeliveryId("dlv_forged"), installationEpoch = epoch,
            streamId = stream, seq = 1, commitRev = 2, occurredAt = Instant.now(),
        )
        assertEquals(Admission.InvalidObservation(ObservationRejection.VISIBILITY_VIOLATION), outsideAttachment.submit(forged))
        assertEquals(0, fixture.system.view(outside)?.asOfSeq)
        assertEquals(1, events.size)
        fixture.system.close()
    }

    @Test
    fun `默认订阅按逻辑事件去重 全部订阅收到各观察副本`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        val b1 = bot("b1"); val b2 = bot("b2")
        val a1 = activate(fixture, runtime, b1, snapshot(b1, inGroup = true))
        val a2 = activate(fixture, runtime, b2, snapshot(b2, inGroup = true))
        val distinct = CopyOnWriteArrayList<String>()
        val all = CopyOnWriteArrayList<String>()
        fixture.bus.subscribe(MessageEvent::class.java) { distinct += it.observerBotId.toString() }
        fixture.bus.subscribe(MessageEvent::class.java, 0, EventDeduplication.ALL_OBSERVATIONS) { all += it.observerBotId.toString() }
        fun event(bot: BotId, seq: Long, delivery: String): MessageEvent = MessageEvent(
            observerBotId = bot, target = MessageTarget.Group(groupId), messageId = MessageId.parse("mock:m_shared"),
            senderId = human, senderName = "H", message = Message.text("x"),
            logicalEventId = LogicalEventId("mock:evt_shared"), deliveryId = DeliveryId(delivery), installationEpoch = epoch,
            streamId = stream, seq = seq, commitRev = 1, occurredAt = Instant.now(),
        )
        assertEquals(Admission.Accepted, a1.submit(event(b1, 1, "d1")))
        assertEquals(Admission.Accepted, a2.submit(event(b2, 1, "d2")))
        assertEquals(1, distinct.size)
        assertEquals(2, all.size)
        assertEquals(setOf(b1.toString(), b2.toString()), all.toSet())
        // 即使某订阅被抑制, 两个读模型与入站确认仍然前进.
        assertEquals(1, fixture.system.view(b1)?.asOfSeq)
        assertEquals(1, fixture.system.view(b2)?.asOfSeq)
        fixture.system.close()
    }

    @Test
    fun `显式发送只到目标Bot 自动路由失败不回退 未知重试保持票据`() {
        val fixture = Fixture(seed = 42L)
        val runtime = fixture.runtime()
        val b1 = bot("b1"); val b2 = bot("b2")
        val e1 = TestEndpoint(); val e2 = TestEndpoint()
        activate(fixture, runtime, b1, snapshot(b1, inGroup = true), e1)
        activate(fixture, runtime, b2, snapshot(b2, inGroup = true), e2)
        val h1 = assertNotNull(fixture.system.bot(b1))
        val result = h1.send(MessageTarget.Group(groupId), BotOutboundMessage.text("only b1"))
        assertIs<BotActionResult.Success>(result)
        assertEquals(1, e1.calls.size)
        assertEquals(0, e2.calls.size)
        assertEquals(b1, result.ticket.botId)

        // 自动路由选中谁就只调用谁; 平台拒绝也不改选另一 Bot.
        var selected: ActionTicket? = null
        e1.handler = { command -> selected = command.ticket; BotActionResult.Rejected(command.ticket, BotActionError.MUTED) }
        e2.handler = { command -> selected = command.ticket; BotActionResult.Rejected(command.ticket, BotActionError.MUTED) }
        val auto = fixture.system.sendAuto(MessageTarget.Group(groupId), UnboundOutboundMessage.text("auto"))
        val routed = assertIs<RoutedSendResult.Selected>(auto)
        assertEquals(routed.ticket.botId, selected?.botId)
        val rejected = assertIs<BotActionResult.Rejected>(routed.result)
        assertEquals(BotActionError.MUTED, rejected.code)
        val chosen = routed.ticket.botId
        val callsBefore = (if (chosen == b1) e1 else e2).calls.size
        val otherBefore = (if (chosen == b1) e2 else e1).calls.size
        // 同一拒绝票据再次 retry 是幂等终态, 不调用任何 endpoint, 不换 Bot.
        val retry = fixture.system.bot(chosen)!!.retry(routed.ticket, BotActionRequest.SendMessage(MessageTarget.Group(groupId), BotOutboundMessage.text("auto")))
        assertIs<BotActionResult.Rejected>(retry)
        assertEquals(callsBefore, (if (chosen == b1) e1 else e2).calls.size)
        assertEquals(otherBefore, (if (chosen == b1) e2 else e1).calls.size)

        // 结果未知不是终态; 同流重连的新句柄可用原 ticket 重试并取得平台终态.
        val unknownEndpoint = e1
        var calls = 0
        unknownEndpoint.handler = { command ->
            calls++
            if (calls == 1) BotActionResult.OutcomeUnknown(command.ticket, "simulated lost result")
            else BotActionResult.Success(command.ticket, BotActionValue.MessageSent(MessageId.parse("mock:m_once"), 9), 9)
        }
        // b1 当前可能被自动路由拒绝过, 重新绑定一个独立票据直接调用 endpoint.
        val h1b = assertNotNull(fixture.system.bot(b1))
        val first = h1b.send(MessageTarget.Group(groupId), BotOutboundMessage.text("retry me"))
        assertIs<BotActionResult.OutcomeUnknown>(first)
        // 其他 Bot / 其他请求不得访问该票据.
        val h2 = assertNotNull(fixture.system.bot(b2))
        assertEquals(BotActionError.IDEMPOTENCY_CONFLICT, (h2.retry(first.ticket, BotActionRequest.SendMessage(MessageTarget.Group(groupId), BotOutboundMessage.text("retry me"))) as BotActionResult.Rejected).code)
        assertEquals(BotActionError.IDEMPOTENCY_CONFLICT, (h2.resolve(first.ticket) as BotActionResult.Rejected).code)
        assertEquals(BotActionError.IDEMPOTENCY_CONFLICT, (h1b.retry(first.ticket, BotActionRequest.SendMessage(MessageTarget.Group(groupId), BotOutboundMessage.text("different"))) as BotActionResult.Rejected).code)
        // 在同一流重连后从目录取得新句柄.
        val oldAttachment = fixture.system.get(b1)?.connectionId
        // 模拟断线: 由原 attachment detach 需要引用, 通过运行时重新 attach 同 Bot 新连接即为新句柄.
        val runtimeNew = fixture.runtime()
        val newAttachment = runtimeNew.attachBot(BotAttachmentSpec(b1, epoch, stream, BotCapabilities(actions = BotActionKind.entries.toSet())), unknownEndpoint)
        assertEquals(Admission.Accepted, newAttachment.activate())
        assertTrue(oldAttachment != newAttachment.connectionId)
        val newHandle = assertNotNull(fixture.system.bot(b1))
        val retried = newHandle.retry(first.ticket, BotActionRequest.SendMessage(MessageTarget.Group(groupId), BotOutboundMessage.text("retry me")))
        val success = assertIs<BotActionResult.Success>(retried)
        assertEquals(first.ticket, success.ticket)
        assertEquals(2, calls)
        fixture.system.close()
    }

    @Test
    fun `强制重同步围栏旧连接 清空可续传视图并发布 RESYNC`() {
        val fixture = Fixture()
        val runtime = fixture.runtime()
        val b1 = bot("b1")
        val attachment = activate(fixture, runtime, b1, snapshot(b1, inGroup = true))
        val resyncs = CopyOnWriteArrayList<BotStateResynchronizedEvent>()
        fixture.bus.subscribe(BotStateResynchronizedEvent::class.java) { resyncs += it }
        assertTrue(fixture.system.forceResyncBot(b1, "test"))
        assertEquals(DetachReason.RESYNC_REQUIRED, attachment.invalidation())
        assertNull(fixture.system.get(b1))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (fixture.system.view(b1) != null && System.nanoTime() < deadline) Thread.sleep(10)
        assertNull(fixture.system.view(b1))
        // 平台用新 fence 重连: 不应得到 resumeHint.
        val replacement = runtime.attachBot(BotAttachmentSpec(b1, epoch, stream, BotCapabilities()), TestEndpoint())
        assertNull(replacement.resumeHint)
        assertEquals(Admission.Accepted, replacement.installSnapshot(snapshot(b1, seq = 5, rev = 6, inGroup = true), SnapshotMode.RESYNC))
        assertEquals(1, resyncs.size)
        assertEquals(Admission.Accepted, replacement.activate())
        assertEquals(5, fixture.system.view(b1)?.asOfSeq)
        fixture.system.close()
    }
}
