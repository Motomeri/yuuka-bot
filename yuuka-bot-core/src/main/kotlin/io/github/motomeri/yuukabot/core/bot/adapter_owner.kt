package io.github.motomeri.yuukabot.core.bot

/**
 * 宿主验证过的适配器插件身份.
 *
 * 该类型位于 core, 不属于业务插件可见的 api; 适配器只能收到 [BotConnectionFactory.open]
 * 生成的连接句柄, 不能自行申报插件身份. 只有宿主插件管理器在完成插件元数据与加载校验后,
 * 才能调用 [loadedPlugin].
 *
 * @property pluginId 宿主确认已加载的适配器插件 ID.
 */
class AdapterOwner private constructor(val pluginId: String) {

    /** 返回便于日志定位的插件身份摘要. */
    override fun toString(): String = "AdapterOwner(pluginId=$pluginId)"

    companion object {
        private val PLUGIN_ID_PATTERN =
            Regex("^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$")

        /**
         * 为宿主已加载并校验通过的适配器插件创建受信身份.
         *
         * @param pluginId 已加载插件的稳定 ID, 使用小写 kebab-case.
         * @return 可交给 [BotConnectionFactory.open] 的受信身份.
         * @throws IllegalArgumentException ID 不符合插件 ID 规则时抛出.
         */
        @JvmStatic
        fun loadedPlugin(pluginId: String): AdapterOwner {
            require(pluginId.length in 2..63 && PLUGIN_ID_PATTERN.matches(pluginId)) {
                "Invalid loaded adapter plugin ID: $pluginId"
            }
            return AdapterOwner(pluginId)
        }
    }
}
