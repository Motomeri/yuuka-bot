package io.github.motomeri.yuukabot.core.bot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AdapterOwnerTest {

    @Test
    fun `宿主验证后的插件 ID 可创建受信身份`() {
        val owner = AdapterOwner.loadedPlugin("reference-adapter-1")

        assertEquals("reference-adapter-1", owner.pluginId)
        assertEquals("AdapterOwner(pluginId=reference-adapter-1)", owner.toString())
    }

    @Test
    fun `不符合插件 ID 规则的身份被拒绝`() {
        listOf("", "a", "Adapter", "adapter_qq", "-adapter", "adapter-", "a--b", "a".repeat(64))
            .forEach { invalid ->
                assertFailsWith<IllegalArgumentException>("应拒绝插件 ID: $invalid") {
                    AdapterOwner.loadedPlugin(invalid)
                }
            }
    }
}
