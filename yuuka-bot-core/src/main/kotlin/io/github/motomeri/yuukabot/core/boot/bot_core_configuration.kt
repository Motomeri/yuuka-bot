package io.github.motomeri.yuukabot.core.boot

import io.github.motomeri.yuukabot.api.bot.BotBus
import io.github.motomeri.yuukabot.core.bot.BotConnectionFactory
import io.github.motomeri.yuukabot.core.bot.BotConnectionFactoryImpl
import io.github.motomeri.yuukabot.core.bot.BotBusImpl
import io.github.motomeri.yuukabot.core.bot.BotRegistry
import io.github.motomeri.yuukabot.core.bot.BotRuntime
import io.github.motomeri.yuukabot.core.bot.BotRuntimeSettings
import io.github.motomeri.yuukabot.core.bot.ConversationMembership
import io.github.motomeri.yuukabot.core.bot.Deduplicator
import io.github.motomeri.yuukabot.core.bot.MessagePipeline
import io.github.motomeri.yuukabot.core.bot.SendRouter
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.message.MessageSegmentsImpl
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * 宿主核心服务的 Spring 装配.
 *
 * 仅注册宿主能力 Bean, 不扫描或加载插件, 不提供网络端点. 受信连接工厂 Bean 只供宿主
 * 插件管理器编排适配器使用, 业务插件仍通过 api 的 [BotBus] 交互. 约定依赖名由装配集中
 * 维护, 组件本身保持可独立构造测试.
 */
@Configuration(proxyBeanMethods = false)
internal class BotCoreConfiguration {

    private val clock: Clock = Clock.systemUTC()

    @Bean
    fun botRuntimeSettings(): BotRuntimeSettings = BotRuntimeSettings()

    @Bean
    fun eventBus(): EventBusImpl = EventBusImpl()

    @Bean
    fun messageSegments(): MessageSegmentsImpl = MessageSegmentsImpl()

    @Bean
    fun conversationMembership(settings: BotRuntimeSettings): ConversationMembership =
        ConversationMembership(ttl = settings.membershipTtl, clock = clock)

    @Bean
    fun deduplicator(settings: BotRuntimeSettings): Deduplicator =
        Deduplicator(
            window = settings.deduplicationWindow,
            capacity = settings.deduplicationCapacity,
            clock = clock,
        )

    @Bean
    fun botRegistry(eventBus: EventBusImpl): BotRegistry =
        BotRegistry(eventBus = eventBus, clock = clock)

    @Bean
    fun messagePipeline(
        eventBus: EventBusImpl,
        botRegistry: BotRegistry,
        deduplicator: Deduplicator,
        membership: ConversationMembership,
        settings: BotRuntimeSettings,
    ): MessagePipeline = MessagePipeline(
        eventBus = eventBus,
        botRegistry = botRegistry,
        deduplicator = deduplicator,
        membership = membership,
        maxQueueSize = settings.conversationQueueCapacity,
    )

    @Bean
    fun sendRouter(
        botRegistry: BotRegistry,
        membership: ConversationMembership,
    ): SendRouter = SendRouter(botRegistry = botRegistry, membership = membership)

    @Bean
    fun botBus(botRegistry: BotRegistry, sendRouter: SendRouter): BotBus =
        BotBusImpl(botRegistry = botRegistry, sendRouter = sendRouter)

    @Bean
    fun botConnectionFactory(
        botRegistry: BotRegistry,
        pipeline: MessagePipeline,
    ): BotConnectionFactory = BotConnectionFactoryImpl(
        botRegistry = botRegistry,
        pipeline = pipeline,
    )

    @Bean
    fun botRuntime(
        eventBus: EventBusImpl,
        botRegistry: BotRegistry,
        pipeline: MessagePipeline,
        membership: ConversationMembership,
        settings: BotRuntimeSettings,
    ): BotRuntime = BotRuntime(
        eventBus = eventBus,
        botRegistry = botRegistry,
        pipeline = pipeline,
        membership = membership,
        settings = settings,
        clock = clock,
    )
}
