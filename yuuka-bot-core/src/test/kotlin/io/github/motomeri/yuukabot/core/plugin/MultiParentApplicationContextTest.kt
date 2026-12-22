package io.github.motomeri.yuukabot.core.plugin

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.event.ContextRefreshedEvent
import org.springframework.context.support.GenericApplicationContext
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 测试用两个不同插件中的同名 Bean 类型. */
data class BTimestamp(val value: String)

data class CTimestamp(val value: String)

/** 多父门面中不存在的类型, 用于验证 ObjectProvider 空值语义. */
class AbsentTimestamp

/** 子容器字段注入与 ObjectProvider 验证对象. */
class AutowiredConsumer {
    @Autowired
    lateinit var bTimestamp: BTimestamp

    @Autowired
    @Qualifier("timestampBean")
    lateinit var cTimestamp: CTimestamp

    @Autowired
    lateinit var bProvider: ObjectProvider<BTimestamp>
}

class MultiParentApplicationContextTest {

    @Test
    fun `按直接依赖声明顺序可见且同名不同类型可精确解析`() {
        val contexts = buildGraph()
        try {
            val facade = contexts.facade

            assertEquals(BTimestamp("from-b"), facade.getBean(BTimestamp::class.java))
            assertEquals(CTimestamp("from-c"), facade.getBean(CTimestamp::class.java))
            assertEquals(CTimestamp("from-c"), facade.getBean("timestampBean", CTimestamp::class.java))
            assertEquals(BTimestamp("from-b"), facade.getBean("timestampBean", BTimestamp::class.java))
            assertEquals("a", facade.getBean("shared"))
            assertEquals("host", facade.getBean("hostOnly"))
            assertEquals("a", facade.getBean("aOnly"))
            assertEquals("b", facade.getBean("bOnly"))
            assertTrue(facade.containsBean("bOnly"))
            assertEquals(listOf("shared", "aOnly", "bOnly", "hostOnly"), facade.getBeanNamesForType(String::class.java).toList())
            assertEquals(mapOf("shared" to "a", "aOnly" to "a", "bOnly" to "b", "hostOnly" to "host"), facade.getBeansOfType(String::class.java))
            assertTrue(facade.isTypeMatch("timestampBean", CTimestamp::class.java))
        } finally {
            contexts.all.forEach { it.close() }
        }
    }

    @Test
    fun `子容器支持 Autowired、Qualifier 与 ObjectProvider`() {
        val contexts = buildGraph()
        val child = AnnotationConfigApplicationContext()
        try {
            child.classLoader = javaClass.classLoader
            child.setParent(contexts.facade)
            child.register(AutowiredConsumer::class.java)
            child.refresh()
            val consumer = child.getBean(AutowiredConsumer::class.java)

            assertEquals(BTimestamp("from-b"), consumer.bTimestamp)
            assertEquals(CTimestamp("from-c"), consumer.cTimestamp)
            assertEquals(BTimestamp("from-b"), consumer.bProvider.getIfAvailable())
            assertEquals(listOf(BTimestamp("from-b")), consumer.bProvider.stream().toList())
        } finally {
            child.close()
            contexts.all.forEach { it.close() }
        }
    }

    @Test
    fun `门面拒绝暴露可写容器且事件只读透传宿主`() {
        val contexts = buildGraph()
        val observed = CopyOnWriteArrayList<Any>()
        contexts.host.addApplicationListener { event -> observed += event }
        try {
            assertFailsWith<UnsupportedOperationException> { contexts.facade.autowireCapableBeanFactory }
            assertEquals(
                BTimestamp("from-b"),
                contexts.facade.getBeanProvider(BTimestamp::class.java).getObject(),
            )
            val event = ContextRefreshedEvent(contexts.host)
            contexts.facade.publishEvent(event)
            assertTrue(observed.any { it === event })
        } finally {
            contexts.all.forEach { it.close() }
        }
    }

    @Test
    fun `无候选时 getIfUnique 返回 null 且布尔 provider 重载仍使用多父门面`() {
        val contexts = buildGraph()
        try {
            assertNull(contexts.facade.getBeanProvider(AbsentTimestamp::class.java).getIfUnique())
            assertNull(contexts.facade.getBeanProvider(AbsentTimestamp::class.java, true).getIfUnique())
            assertEquals(
                BTimestamp("from-b"),
                contexts.facade.getBeanProvider(BTimestamp::class.java, false).getObject(),
            )
        } finally {
            contexts.all.forEach { it.close() }
        }
    }

    private data class Graph(
        val host: GenericApplicationContext,
        val pluginA: GenericApplicationContext,
        val pluginB: GenericApplicationContext,
        val facade: MultiParentApplicationContext,
        val all: List<GenericApplicationContext>,
    )

    private fun buildGraph(): Graph {
        val host = GenericApplicationContext()
        host.beanFactory.registerSingleton("hostOnly", "host")
        host.refresh()

        val pluginA = GenericApplicationContext()
        pluginA.setParent(MultiParentApplicationContext(listOf(host)))
        pluginA.beanFactory.registerSingleton("shared", "a")
        pluginA.beanFactory.registerSingleton("aOnly", "a")
        pluginA.beanFactory.registerSingleton("timestampBean", BTimestamp("from-b"))
        pluginA.refresh()

        val pluginB = GenericApplicationContext()
        pluginB.setParent(MultiParentApplicationContext(listOf(host)))
        pluginB.beanFactory.registerSingleton("bOnly", "b")
        pluginB.beanFactory.registerSingleton("timestampBean", CTimestamp("from-c"))
        pluginB.refresh()

        val facade = MultiParentApplicationContext(listOf(pluginA, pluginB, host))
        return Graph(host, pluginA, pluginB, facade, listOf(pluginA, pluginB, host))
    }
}
