package io.github.motomeri.yuukabot.core.boot

import io.github.motomeri.yuukabot.core.event.EventBusImpl
import io.github.motomeri.yuukabot.core.bot.AdapterSupervisor
import io.github.motomeri.yuukabot.core.bot.BotSystem
import io.github.motomeri.yuukabot.core.ingress.ManagedIngressService
import io.github.motomeri.yuukabot.core.message.MessageSegmentsImpl
import io.github.motomeri.yuukabot.core.plugin.PluginConfigManager
import io.github.motomeri.yuukabot.core.plugin.PluginLifecycleCoordinator
import io.github.motomeri.yuukabot.core.web.HostAuthService
import io.github.motomeri.yuukabot.core.web.HostSecuritySettings
import io.github.motomeri.yuukabot.core.web.HostShutdownService
import io.github.motomeri.yuukabot.core.web.PluginWebAsyncGuardFilter
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.ApplicationContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerResponse
import java.nio.file.Path
import java.time.Clock

/**
 * 插件系统与管理 Web 能力的 Spring 装配.
 *
 * 只装配宿主服务, 不扫描或实例化插件类; 插件的实际加载由协调器在 SmartLifecycle 阶段执行.
 */
@Configuration(proxyBeanMethods = false)
internal class PluginCoreConfiguration {

    private val clock: Clock = Clock.systemUTC()

    @Bean
    fun pluginConfigManager(environment: Environment): PluginConfigManager {
        val configDirectory = Path.of(requireProperty(environment, HostRuntimeProperties.CONFIG_DIRECTORY))
        return PluginConfigManager(configDirectory)
    }

    @Bean
    fun adapterSupervisor(
        @Qualifier("botSystem") botSystem: BotSystem,
        ingress: ManagedIngressService,
    ): AdapterSupervisor = AdapterSupervisor(botSystem, ingress)

    @Bean
    fun pluginLifecycleCoordinator(
        environment: Environment,
        hostContext: ApplicationContext,
        @Qualifier("botSystem") botSystem: BotSystem,
        messageSegments: MessageSegmentsImpl,
        eventBus: EventBusImpl,
        configManager: PluginConfigManager,
        adapterSupervisor: AdapterSupervisor,
    ): PluginLifecycleCoordinator = PluginLifecycleCoordinator(
        pluginsDirectory = Path.of(requireProperty(environment, HostRuntimeProperties.PLUGINS_DIRECTORY)),
        hostHome = Path.of(requireProperty(environment, HostRuntimeProperties.HOME)),
        hostContext = hostContext,
        botSystem = botSystem,
        messageSegments = messageSegments,
        globalEventBus = eventBus,
        configManager = configManager,
        adapterSupervisor = adapterSupervisor,
        clock = clock,
    )

    @Bean
    fun pluginWebRouter(coordinator: PluginLifecycleCoordinator): RouterFunction<ServerResponse> =
        coordinator.compositeRouter()

    @Bean
    fun pluginWebAsyncGuardFilterRegistration(): FilterRegistrationBean<PluginWebAsyncGuardFilter> =
        FilterRegistrationBean(PluginWebAsyncGuardFilter()).apply {
            urlPatterns = listOf("/plugin-web/*")
            setAsyncSupported(false)
            order = org.springframework.core.Ordered.HIGHEST_PRECEDENCE
        }

    @Bean
    fun hostAuthService(environment: Environment): HostAuthService =
        HostAuthService(environment, clock)

    @Bean
    fun hostSecuritySettings(environment: Environment): HostSecuritySettings =
        HostSecuritySettings(environment)

    @Bean
    fun hostShutdownService(
        coordinator: PluginLifecycleCoordinator,
        hostContext: ApplicationContext,
    ): HostShutdownService = HostShutdownService(coordinator, hostContext)

    private fun requireProperty(environment: Environment, name: String): String =
        environment.getProperty(name)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing runtime property '$name'")
}
