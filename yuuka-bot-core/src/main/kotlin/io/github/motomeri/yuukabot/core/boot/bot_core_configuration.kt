package io.github.motomeri.yuukabot.core.boot

import io.github.motomeri.yuukabot.api.bot.BotCatalog
import io.github.motomeri.yuukabot.api.bot.BotOperations
import io.github.motomeri.yuukabot.api.bot.BotRouting
import io.github.motomeri.yuukabot.api.bot.BotViewQuery
import io.github.motomeri.yuukabot.core.bot.BotSystem
import io.github.motomeri.yuukabot.core.bot.BotRuntime
import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.ingress.ManagedIngressService
import io.github.motomeri.yuukabot.core.message.MessageSegmentsImpl
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.beans.factory.annotation.Qualifier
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
    fun eventBus(): EventBusImpl = EventBusImpl()

    @Bean
    fun messageSegments(): MessageSegmentsImpl = MessageSegmentsImpl()

    @Bean
    fun botSystem(eventBus: EventBusImpl): BotSystem = BotSystem(eventBus = eventBus, clock = clock)

    @Bean
    @Primary
    fun botCatalog(@Qualifier("botSystem") botSystem: BotSystem): BotCatalog = object : BotCatalog {
        override fun snapshot() = botSystem.snapshot()
        override fun get(botId: io.github.motomeri.yuukabot.api.bot.BotId) = botSystem.get(botId)
    }

    @Bean
    @Primary
    fun botViewQuery(@Qualifier("botSystem") botSystem: BotSystem): BotViewQuery = object : BotViewQuery {
        override fun view(botId: io.github.motomeri.yuukabot.api.bot.BotId) = botSystem.view(botId)
    }

    @Bean
    @Primary
    fun botOperations(@Qualifier("botSystem") botSystem: BotSystem): BotOperations = object : BotOperations {
        override fun bot(botId: io.github.motomeri.yuukabot.api.bot.BotId) = botSystem.bot(botId)
    }

    @Bean
    @Primary
    fun botRouting(@Qualifier("botSystem") botSystem: BotSystem): BotRouting = object : BotRouting {
        override fun sendAuto(
            target: io.github.motomeri.yuukabot.api.message.MessageTarget,
            message: io.github.motomeri.yuukabot.api.bot.UnboundOutboundMessage,
        ) = botSystem.sendAuto(target, message)
    }

    @Bean
    fun managedIngressService(): ManagedIngressService = ManagedIngressService()

    @Bean
    fun botRuntime(
        eventBus: EventBusImpl,
        @Qualifier("botSystem") botSystem: BotSystem,
    ): BotRuntime = BotRuntime(
        eventBus = eventBus,
        botSystem = botSystem,
        clock = clock,
    )
}
