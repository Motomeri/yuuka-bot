package io.github.motomeri.yuukabot.api.config

import io.github.motomeri.yuukabot.api.event.BotEvent
import io.github.motomeri.yuukabot.api.event.CommonEventTypes
import java.time.Instant

/**
 * 同一次发布中绑定的配置值与全局 revision.
 *
 * 调用方只取一次快照即可保证值与 revision 对应, 不会在并发重载时拼出新旧混合状态.
 *
 * @property value 已深冻结的配置值.
 * @property revision 与该值同时发布的全局配置 revision.
 */
data class ConfigSnapshot<out T : Any>(
    val value: T,
    val revision: Long,
)

/**
 * 一个插件配置的只读快照持有器.
 *
 * 宿主在每次成功重载时整体替换快照, 不修改旧实例. 插件应在单次业务执行开始时调用一次
 * [current], 并在该次执行中始终使用同一个返回值.
 *
 * @param T 类型化配置类型; 仅声明 `config.class` 的插件会得到非空值.
 */
interface PluginConfig<T : Any> {
    val pluginId: String

    /** 返回值与 revision 不可分割的当前快照. */
    fun snapshot(): ConfigSnapshot<T>

    /** 每次成功重载全部配置后递增的全局 revision; 兼容便捷属性, 如需值与版本配对请用 [snapshot]. */
    val revision: Long get() = snapshot().revision

    /**
     * 返回当前已冻结的配置实例.
     *
     * @return 该插件当前生效的配置快照.
     */
    fun current(): T = snapshot().value
}

/**
 * 两份 JSON 配置树之间的结构化差异, 路径使用 RFC 6901 JSON Pointer.
 *
 * @property added 新树中存在而旧树中不存在的路径.
 * @property removed 旧树中存在而新树中不存在的路径.
 * @property changed 两棵树中都存在但标量或节点种类不同的路径.
 */
data class ConfigDiff(
    val added: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
    val changed: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

/**
 * 某个插件的配置快照成功替换后, 只投递给该插件作用域监听器的事件.
 *
 * @property pluginId 配置所属插件 ID.
 * @property revision 替换后的全局配置 revision.
 * @property diff 相对上一份原始 JSON 的变化.
 * @property config 新配置持有器, 监听器通过 `current()` 读取新实例.
 * @property occurredAt 事件创建时间.
 */
data class ConfigChangedEvent(
    val pluginId: String,
    val revision: Long,
    val diff: ConfigDiff,
    val config: PluginConfig<*>,
    override val occurredAt: Instant = Instant.now(),
) : BotEvent {
    /** 发布时捕获的不可变值与 revision; 不属于主构造/解构 ABI, 保持旧 5 参构造兼容. */
    val snapshot: ConfigSnapshot<*> = ConfigSnapshot(config.current(), revision)
    override val typeId get() = CommonEventTypes.CONFIG_CHANGED
}
