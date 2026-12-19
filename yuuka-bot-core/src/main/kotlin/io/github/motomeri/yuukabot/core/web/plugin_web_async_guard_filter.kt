package io.github.motomeri.yuukabot.core.web

import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse

/** plugin-web 路径的容器级 async 禁用过滤器; 注册时必须 asyncSupported=false. */
internal class PluginWebAsyncGuardFilter : Filter {
    override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
        chain.doFilter(request, response)
    }
}
