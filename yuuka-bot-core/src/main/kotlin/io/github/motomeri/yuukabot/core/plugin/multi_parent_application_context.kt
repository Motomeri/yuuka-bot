package io.github.motomeri.yuukabot.core.plugin

import org.springframework.beans.BeansException
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.AutowireCapableBeanFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.ParameterizedTypeReference
import org.springframework.core.ResolvableType
import java.lang.reflect.Type

/**
 * 只读的多 parent 查找门面.
 *
 * 插件子容器把这个对象作为 parent; 查询按"直接依赖声明顺序 → 传递依赖 → 宿主"的可见性
 * 优先级展开. 同一查找层内保留 Spring 原生消歧, 不跨层合并候选, 也不暴露宿主的可写
 * BeanFactory 或生命周期方法.
 *
 * @param delegates 按优先级排列的上下文; 最后一项必须是宿主根上下文.
 */
internal class MultiParentApplicationContext(
    private val delegates: List<ApplicationContext>,
) : ApplicationContext by delegates.last() {

    init {
        require(delegates.isNotEmpty()) { "at least the host context is required" }
    }

    private val hostContext: ApplicationContext get() = delegates.last()

    override fun getId(): String = "yuuka-multi-parent"

    override fun getDisplayName(): String = "Yuuka multi-parent application context"

    override fun getParent(): ApplicationContext? = null

    override fun getAutowireCapableBeanFactory(): AutowireCapableBeanFactory =
        throw UnsupportedOperationException("read-only facade")

    override fun publishEvent(event: Any) {
        // Spring 子容器 refresh 完成时会把 ContextRefreshedEvent 传给 parent; 只读地透传到
        // 宿主事件多播器, 不修改任何 BeanFactory 或生命周期状态.
        hostContext.publishEvent(event)
    }

    override fun getBean(name: String): Any {
        val context = contextOwningName(name) ?: throw NoSuchBeanDefinitionException(name)
        return context.localFactory.getBean(name)
    }

    override fun <T : Any> getBean(name: String, requiredType: Class<T>): T {
        // 不同依赖插件可能使用相同的局部 Bean 名但暴露不同类型; 按可见性找到首个
        // "名称与所需类型同时匹配" 的上下文, 不能只看名称.
        for (context in orderedContexts()) {
            if (!context.localFactory.containsBean(name)) continue
            if (!context.localFactory.isTypeMatch(name, requiredType)) continue
            return context.localFactory.getBean(name, requiredType)
        }
        throw NoSuchBeanDefinitionException(name, "of type ${requiredType.name}")
    }

    override fun getBean(name: String, vararg args: Any?): Any {
        val context = contextOwningName(name) ?: throw NoSuchBeanDefinitionException(name)
        return context.localFactory.getBean(name, *args)
    }

    override fun <T : Any> getBean(requiredType: Class<T>): T {
        for (context in orderedContexts()) {
            if (localNames(context, requiredType).isNotEmpty()) {
                return context.localFactory.getBean(requiredType)
            }
        }
        throw NoSuchBeanDefinitionException(requiredType)
    }

    override fun <T : Any> getBean(requiredType: Class<T>, vararg args: Any?): T {
        for (context in orderedContexts()) {
            if (localNames(context, requiredType).isNotEmpty()) {
                return context.localFactory.getBean(requiredType, *args)
            }
        }
        throw NoSuchBeanDefinitionException(requiredType)
    }

    override fun <T : Any> getBeanProvider(requiredType: Class<T>): ObjectProvider<T> =
        FacadeObjectProvider(ResolvableType.forClass(requiredType), allowEagerInit = true)

    override fun <T : Any> getBeanProvider(
        requiredType: Class<T>,
        allowEagerInit: Boolean,
    ): ObjectProvider<T> = FacadeObjectProvider(ResolvableType.forClass(requiredType), allowEagerInit)

    override fun <T : Any> getBeanProvider(requiredType: ResolvableType): ObjectProvider<T> =
        FacadeObjectProvider(requiredType, allowEagerInit = true)

    override fun <T : Any> getBeanProvider(
        requiredType: ResolvableType,
        allowEagerInit: Boolean,
    ): ObjectProvider<T> = FacadeObjectProvider(requiredType, allowEagerInit)

    override fun <T : Any> getBeanProvider(
        requiredType: ParameterizedTypeReference<T>,
    ): ObjectProvider<T> = FacadeObjectProvider(
        ResolvableType.forType(requiredType.type),
        allowEagerInit = true,
    )

    override fun getBeanNamesForType(type: Class<*>?): Array<String> =
        beanNamesForType(ResolvableType.forClass(type))

    override fun getBeanNamesForType(
        type: Class<*>?,
        includeNonSingletons: Boolean,
        allowEagerInit: Boolean,
    ): Array<String> = beanNamesForType(
        ResolvableType.forClass(type),
        includeNonSingletons,
        allowEagerInit,
    )

    override fun getBeanNamesForType(type: ResolvableType): Array<String> =
        beanNamesForType(type, includeNonSingletons = true, allowEagerInit = true)

    override fun getBeanNamesForType(
        type: ResolvableType,
        includeNonSingletons: Boolean,
        allowEagerInit: Boolean,
    ): Array<String> = beanNamesForType(type, includeNonSingletons, allowEagerInit)

    override fun <T : Any> getBeansOfType(type: Class<T>?): MutableMap<String, T> =
        beansOfType(ResolvableType.forClass(type))

    override fun <T : Any> getBeansOfType(
        type: Class<T>?,
        includeNonSingletons: Boolean,
        allowEagerInit: Boolean,
    ): MutableMap<String, T> = beansOfType(
        ResolvableType.forClass(type),
        includeNonSingletons,
        allowEagerInit,
    )

    override fun containsBean(name: String): Boolean = contextOwningName(name) != null

    override fun isTypeMatch(name: String, typeToMatch: Class<*>): Boolean {
        for (context in orderedContexts()) {
            if (context.localFactory.containsBean(name)) {
                val matches = try {
                    context.localFactory.isTypeMatch(name, typeToMatch)
                } catch (_: NoSuchBeanDefinitionException) {
                    false
                }
                if (matches) return true
            }
        }
        return false
    }

    override fun isTypeMatch(name: String, typeToMatch: ResolvableType): Boolean {
        for (context in orderedContexts()) {
            if (context.localFactory.containsBean(name)) {
                val matches = try {
                    context.localFactory.isTypeMatch(name, typeToMatch)
                } catch (_: NoSuchBeanDefinitionException) {
                    false
                }
                if (matches) return true
            }
        }
        return false
    }

    override fun getType(name: String): Class<*>? {
        val context = contextOwningName(name) ?: return null
        return context.localFactory.getType(name)
    }

    override fun getType(name: String, allowFactoryBeanInit: Boolean): Class<*>? {
        val context = contextOwningName(name) ?: return null
        return context.localFactory.getType(name, allowFactoryBeanInit)
    }

    override fun getAliases(name: String): Array<String> {
        val context = contextOwningName(name) ?: return emptyArray()
        return context.localFactory.getAliases(name)
    }

    /** 展开全部可见上下文并去重, 宿主永远排在所有插件上下文之后. */
    private fun orderedContexts(): List<ApplicationContext> {
        val result = LinkedHashSet<ApplicationContext>()

        fun add(context: ApplicationContext) {
            if (context === hostContext) return
            if (context is MultiParentApplicationContext) {
                context.delegates.forEach(::add)
                return
            }
            if (!result.add(context)) return
            when (val parent = context.parent) {
                null -> Unit
                is MultiParentApplicationContext -> parent.delegates.forEach(::add)
                else -> add(parent)
            }
        }

        delegates.forEach(::add)
        result += hostContext
        return result.toList()
    }

    private fun contextOwningName(name: String): ApplicationContext? =
        orderedContexts().firstOrNull { context ->
            try {
                context.localFactory.containsBean(name)
            } catch (_: BeansException) {
                false
            }
        }

    private fun localNames(context: ApplicationContext, type: Class<*>): Array<String> =
        localNames(context, ResolvableType.forClass(type), includeNonSingletons = true, allowEagerInit = true)

    private fun localNames(
        context: ApplicationContext,
        type: ResolvableType,
        includeNonSingletons: Boolean = true,
        allowEagerInit: Boolean = true,
    ): Array<String> = context.localFactory.getBeanNamesForType(
        type,
        includeNonSingletons,
        allowEagerInit,
    )

    private fun beanNamesForType(
        type: ResolvableType,
        includeNonSingletons: Boolean = true,
        allowEagerInit: Boolean = true,
    ): Array<String> {
        val names = LinkedHashSet<String>()
        for (context in orderedContexts()) {
            names += localNames(context, type, includeNonSingletons, allowEagerInit)
        }
        return names.toTypedArray()
    }

    private fun <T : Any> beansOfType(
        type: ResolvableType,
        includeNonSingletons: Boolean = true,
        allowEagerInit: Boolean = true,
    ): MutableMap<String, T> {
        val result = LinkedHashMap<String, T>()
        for (context in orderedContexts()) {
            val names = localNames(context, type, includeNonSingletons, allowEagerInit)
            for (name in names) {
                if (result.containsKey(name)) continue
                @Suppress("UNCHECKED_CAST")
                val bean = context.localFactory.getBean(name) as T
                result[name] = bean
            }
        }
        return result
    }

    /**
     * 跨父链合并的 ObjectProvider.
     *
     * `getObject`/`getIfAvailable`/`getIfUnique` 遵循先命中层原生消歧; stream 按可见性
     * 顺序聚合所有上下文中的候选.
     */
    private inner class FacadeObjectProvider<T : Any>(
        private val requiredType: ResolvableType,
        private val allowEagerInit: Boolean,
    ) : ObjectProvider<T> {

        override fun getObject(): T = firstProvider().getObject()

        override fun getObject(vararg args: Any?): T = firstProvider().getObject(*args)

        override fun getIfAvailable(): T? = try {
            firstProvider().getIfAvailable()
        } catch (_: NoSuchBeanDefinitionException) {
            null
        }

        override fun getIfUnique(): T? = try {
            firstProvider().getIfUnique()
        } catch (_: NoSuchBeanDefinitionException) {
            null
        } catch (_: NoUniqueBeanDefinitionException) {
            null
        }

        override fun iterator(): MutableIterator<T> = allBeans().toMutableList().iterator()

        override fun stream(): java.util.stream.Stream<T> = allBeans().stream()

        override fun orderedStream(): java.util.stream.Stream<T> {
            val ordered = allBeans().toMutableList()
            org.springframework.core.annotation.AnnotationAwareOrderComparator.sort(ordered)
            return ordered.stream()
        }

        private fun firstProvider(): ObjectProvider<T> {
            for (context in orderedContexts()) {
                // getObject/getIfAvailable/getIfUnique 与 Spring 原生一致: 允许初始化 FactoryBean
                // 才能判断产品类型; 只有 stream/iterator 保留调用方 allowEagerInit=false 的语义.
                if (localNames(context, requiredType, allowEagerInit = true).isNotEmpty()) {
                    return context.localFactory.getBeanProvider(requiredType)
                }
            }
            throw NoSuchBeanDefinitionException(requiredType.toString())
        }

        private fun allBeans(): List<T> {
            val result = mutableListOf<T>()
            for (context in orderedContexts()) {
                val provider: ObjectProvider<T> =
                    context.localFactory.getBeanProvider<T>(requiredType, allowEagerInit)
                result += provider.stream().toList()
            }
            return result
        }
    }

    private val ApplicationContext.localFactory: org.springframework.beans.factory.config.ConfigurableListableBeanFactory
        get() = (this as ConfigurableApplicationContext).beanFactory
}
