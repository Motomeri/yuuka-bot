package io.github.motomeri.yuukabot.sdk.web

import io.github.motomeri.yuukabot.api.event.Subscription
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerResponse

/**
 * 插件独立 Web 路由的注册入口.
 *
 * 插件只提供相对路径的 Spring WebMVC 函数式路由, 宿主统一加上
 * `/plugin-web/{pluginId}{web.basePath}` 前缀并负责鉴权、在途请求与类加载器上下文.
 */
interface PluginWebRoutes {
    /**
     * 注册一组函数式路由.
     *
     * @param routes 使用相对路径的 RouterFunction.
     * @return 移除本组路由的句柄; 插件停止时宿主也会统一撤销.
     */
    fun register(routes: RouterFunction<ServerResponse>): Subscription
}
