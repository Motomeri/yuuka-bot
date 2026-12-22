package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.config.ConfigChangedEvent
import io.github.motomeri.yuukabot.api.config.ConfigDiff
import io.github.motomeri.yuukabot.api.config.PluginConfig
import io.github.motomeri.yuukabot.api.config.ConfigSnapshot
import io.github.motomeri.yuukabot.api.management.ConfigReloadReport
import io.github.motomeri.yuukabot.sdk.plugin.ConfigView
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** 配置绑定的逐字段错误, `path` 使用 JSON 路径表示. */
internal data class ConfigFieldError(val path: String, val message: String)

/** 插件配置绑定失败, 携带可映射到 422 校验响应的逐字段错误. */
internal class ConfigBindingException(
    val errors: List<ConfigFieldError>,
) : RuntimeException(errors.joinToString("; ") { "${it.path}: ${it.message}" })

/** 全量配置重载失败; `code` 区分绑定失败与读取/IO 失败. */
internal class ConfigReloadException(
    val code: String,
    val errors: Map<String, String>,
    message: String,
) : RuntimeException(message)

/**
 * 配置写回时的 JSON 解析或结构错误.
 *
 * @property errors 逐字段错误.
 */
internal class ConfigWriteValidationException(
    val errors: List<ConfigFieldError>,
) : RuntimeException(errors.joinToString("; ") { "${it.path}: ${it.message}" })

/**
 * 可变但对外只读的类型化配置持有器.
 *
 * 宿主在单写者锁内整体替换引用; 插件侧 [current] 通过 volatile 发布读取新快照.
 *
 * @param T 配置数据类型.
 */
internal class MutablePluginConfig<T : Any>(
    override val pluginId: String,
    private val initialRevision: Long,
) : PluginConfig<T> {
    @Volatile
    private var snapshot: ConfigSnapshot<T>? = null

    fun initialize(value: T, revision: Long) {
        snapshot = ConfigSnapshot(value, revision)
    }

    fun replace(value: T, revision: Long) {
        snapshot = ConfigSnapshot(value, revision)
    }

    override fun snapshot(): ConfigSnapshot<T> =
        snapshot ?: throw IllegalStateException("Plugin config is not bound: $pluginId")
}

/**
 * 对插件暴露的只读原始 JSON 视图, 内部可整体替换为新的冻结映射.
 *
 * @param initial 初始冻结根映射.
 */
internal class PluginConfigView(initial: Map<String, Any?>) : ConfigView {
    @Volatile
    private var root: Map<String, Any?> = initial

    internal fun replace(newRoot: Map<String, Any?>) {
        root = newRoot
    }

    override fun get(jsonPointer: String): Any? {
        if (jsonPointer.isEmpty()) return root
        if (!jsonPointer.startsWith("/")) return null
        var current: Any? = root
        for (rawToken in jsonPointer.substring(1).split('/')) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is Map<*, *> -> current[token]
                is List<*> -> token.toIntOrNull()?.let { current.getOrNull(it) }
                else -> return null
            }
        }
        return current
    }

    override fun asMap(): Map<String, Any?> = root
}

/**
 * 一次启动所用的配置对象集合.
 *
 * @property typed 可注入插件子容器的类型化配置持有器.
 * @property rawView 可注入的原始只读 JSON 视图.
 */
internal class PreparedPluginConfig(
    val typed: MutablePluginConfig<Any>?,
    val rawView: PluginConfigView,
) {
    val pluginConfig: PluginConfig<*>? get() = typed
}

/** 只读原始配置的持有器, 用于未声明 config.class 的配置变更事件. */
private class RawPluginConfig(
    override val pluginId: String,
    override val revision: Long,
    private val value: Map<String, Any?>,
) : PluginConfig<Map<String, Any?>> {
    override fun snapshot(): ConfigSnapshot<Map<String, Any?>> = ConfigSnapshot(value, revision)
}

private class ActivePluginConfig(
    val metadata: PluginMetadata,
    val classLoader: ClassLoader,
    val typed: MutablePluginConfig<Any>?,
    val rawView: PluginConfigView,
    var lastRaw: ObjectNode,
    var frozenRaw: Map<String, Any?>,
)

/**
 * 宿主独占的插件配置写入、绑定、冻结、diff 与广播服务.
 *
 * 配置只在显式 reload 时生效; PUT 写入只校验并原子替换磁盘文件. 重载在协调器锁内
 * 全有或全无地替换快照, 并在替换之后只向发生变化的插件私有总线广播事件.
 *
 * @param configDirectory 宿主 `config/` 目录.
 * @param initialRevision 进程内当前配置 revision, 初始为 0.
 */
internal class PluginConfigManager(
    val configDirectory: Path,
    initialRevision: Long = 0,
) {
    val pluginConfigDirectory: Path = configDirectory.resolve("plugins")
    private val mapper: JsonMapper = jacksonMapperBuilder()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()
    private val revision = AtomicLong(initialRevision)
    private val active = LinkedHashMap<String, ActivePluginConfig>()

    init {
        Files.createDirectories(pluginConfigDirectory)
    }

    /** 当前全局 revision. */
    fun currentRevision(): Long = revision.get()

    /** 解析待写入的 JSON 文本并要求根为对象. */
    fun parseConfigText(text: String): ObjectNode {
        val root = try {
            mapper.readTree(text)
        } catch (error: JacksonException) {
            throw ConfigWriteValidationException(
                listOf(ConfigFieldError(jsonPath(error), error.originalMessage ?: "invalid JSON")),
            )
        }
        if (root == null || !root.isObject) {
            throw ConfigWriteValidationException(
                listOf(ConfigFieldError("$", "configuration root must be a JSON object")),
            )
        }
        return root as ObjectNode
    }

    /**
     * 为一次插件启动绑定当前配置快照并登记活动配置.
     *
     * 始终提供原始只读视图并登记活动配置; 未声明 config.class 时原始视图初始为空对象.
     * 绑定在子容器 refresh 前完成; 失败会抛 [ConfigBindingException] 且不留下活动条目.
     *
     * @param metadata 当前加载元数据.
     * @param classLoader 插件类加载器.
     * @return 注入运行时上下文的配置句柄.
     */
    fun prepare(metadata: PluginMetadata, classLoader: ClassLoader): PreparedPluginConfig {
        val id = metadata.id
        val path = fileFor(id)
        val hasTyped = metadata.configClass != null

        val raw = readRawObject(path, missingAsEmpty = true)
        val frozen = freezeJson(raw) as Map<String, Any?>
        val rawView = PluginConfigView(frozen)
        val typed = if (hasTyped) MutablePluginConfig<Any>(id, revision.get()) else null
        if (typed != null) {
            val value = bindTyped(raw, metadata.configClass!!, classLoader, path)
            typed.initialize(freezeTyped(value), revision.get())
        }
        active[id] = ActivePluginConfig(metadata, classLoader, typed, rawView, raw, frozen)
        return PreparedPluginConfig(typed, rawView)
    }

    /** 在停止、启动失败回滚后撤销活动配置登记; 已分发出去的快照对象不受影响. */
    fun deactivate(pluginId: String) {
        active.remove(pluginId)
    }

    /**
     * 校验并原子写入单个插件配置, 不改变当前快照与 revision.
     *
     * @param metadata 目标插件元数据.
     * @param pluginJar 目标插件 JAR, 在插件未加载时用于临时加载配置类.
     * @param loadedClassLoader 已加载时使用的插件类加载器.
     * @param root 已解析的 JSON 对象.
     */
    fun writeValidated(
        metadata: PluginMetadata,
        pluginJar: Path,
        loadedClassLoader: ClassLoader?,
        root: ObjectNode,
    ) {
        val configClass = metadata.configClass
        if (configClass != null) {
            if (loadedClassLoader != null) {
                freezeTyped(bindTyped(root, configClass, loadedClassLoader, fileFor(metadata.id)))
            } else {
                val parent = javaClass.classLoader
                URLClassLoader(arrayOf(pluginJar.toUri().toURL()), parent).use { temporaryLoader ->
                    freezeTyped(bindTyped(root, configClass, temporaryLoader, fileFor(metadata.id)))
                }
            }
        }
        writeAtomically(fileFor(metadata.id), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root))
    }

    /**
     * 全量读取、绑定并原子替换所有活动插件配置.
     *
     * 所有插件绑定成功后才整体替换; 任一失败保持旧快照、旧 revision 且不广播.
     *
     * @return 成功报告.
     * @throws ConfigReloadException 任一文件读取或绑定失败.
     */
    fun reloadAll(): ConfigReloadReport {
        val next = LinkedHashMap<String, ReloadCandidate>()
        val errors = LinkedHashMap<String, String>()
        var bindingFailure = false
        for ((id, current) in active) {
            val path = fileFor(id)
            val missing = !Files.isRegularFile(path)
            if (missing && current.metadata.configClass == null) {
                // 原始配置原本来自文件, 文件被移除后按空对象生效.
            }
            val raw = try {
                readRawObject(path, missingAsEmpty = true)
            } catch (error: ConfigBindingException) {
                bindingFailure = true
                errors[id] = error.errors.joinToString("; ") { "${it.path}: ${it.message}" }
                continue
            } catch (error: Exception) {
                errors[id] = "cannot read configuration: ${error.message ?: error.javaClass.simpleName}"
                continue
            }
            val typed = try {
                current.metadata.configClass?.let {
                    freezeTyped(bindTyped(raw, it, current.classLoader, path))
                }
            } catch (error: ConfigBindingException) {
                bindingFailure = true
                errors[id] = error.errors.joinToString("; ") { "${it.path}: ${it.message}" }
                continue
            } catch (error: Exception) {
                bindingFailure = true
                errors[id] = "cannot bind configuration: ${error.message ?: error.javaClass.simpleName}"
                continue
            }
            val frozen = freezeJson(raw) as Map<String, Any?>
            next[id] = ReloadCandidate(
                id,
                raw,
                typed,
                frozen,
                diffJson(current.lastRaw, raw),
            )
        }
        if (errors.isNotEmpty()) {
            throw ConfigReloadException(
                code = if (bindingFailure) "CONFIG_INVALID" else "CONFIG_RELOAD_FAILED",
                errors = errors,
                message = "Configuration reload rejected; no snapshot was changed",
            )
        }

        val newRevision = revision.incrementAndGet()
        val changed = mutableListOf<String>()
        val unchanged = mutableListOf<String>()
        val events = mutableListOf<Pair<String, ConfigChangedEvent>>()
        for ((id, candidate) in next) {
            val current = active.getValue(id)
            if (candidate.typed != null) current.typed!!.replace(candidate.typed, newRevision)
            current.rawView.replace(candidate.frozen)
            current.lastRaw = candidate.raw
            current.frozenRaw = candidate.frozen
            if (candidate.diff.isEmpty) {
                unchanged += id
            } else {
                changed += id
                val eventConfig: PluginConfig<*> = current.typed
                    ?: RawPluginConfig(id, newRevision, candidate.frozen)
                events += id to ConfigChangedEvent(id, newRevision, candidate.diff, eventConfig)
            }
        }
        // 只有全部替换完成后才允许监听器看到新快照.
        for ((id, event) in events) {
            val scope = scopeResolver(id)
            if (scope != null) scope.publishPrivate(event)
        }
        return ConfigReloadReport(newRevision, changed, unchanged, emptyMap())
    }

    /**
     * 注入的插件作用域解析器; reloadAll 调用前由插件系统安装.
     */
    private var scopeResolver: (String) -> PluginScope? = { null }

    /** 安装作用域解析器, 仅由插件系统装配调用一次. */
    fun installScopeResolver(resolver: (String) -> PluginScope?) {
        scopeResolver = resolver
    }

    private fun readRawObject(path: Path, missingAsEmpty: Boolean): ObjectNode {
        if (!Files.isRegularFile(path)) {
            return JsonNodeFactory.instance.objectNode()
        }
        val text = Files.readString(path, StandardCharsets.UTF_8)
        val root = try {
            mapper.readTree(text)
        } catch (error: JacksonException) {
            throw ConfigBindingException(
                listOf(ConfigFieldError(jsonPath(error), error.originalMessage ?: "invalid JSON")),
            )
        }
        if (root == null || !root.isObject) {
            throw ConfigBindingException(listOf(ConfigFieldError("$", "must be a JSON object")))
        }
        return root as ObjectNode
    }

    private fun bindTyped(
        raw: ObjectNode,
        className: String,
        classLoader: ClassLoader,
        path: Path,
    ): Any {
        val configClass = try {
            Class.forName(className, false, classLoader)
        } catch (error: ClassNotFoundException) {
            throw ConfigBindingException(
                listOf(ConfigFieldError("$", "config class not found: $className")),
            )
        } catch (error: LinkageError) {
            throw ConfigBindingException(
                listOf(ConfigFieldError("$", "cannot load config class $className: ${error.message}")),
            )
        }
        return try {
            mapper.readValue(mapper.writeValueAsBytes(raw), configClass)
                ?: throw ConfigBindingException(
                    listOf(ConfigFieldError("$", "configuration must not be null")),
                )
        } catch (error: JacksonException) {
            throw ConfigBindingException(
                listOf(
                    ConfigFieldError(
                        jsonPath(error),
                        error.originalMessage ?: error.message ?: "configuration binding failed",
                    ),
                ),
            )
        } catch (error: IllegalArgumentException) {
            throw ConfigBindingException(
                listOf(
                    ConfigFieldError(
                        "$",
                        error.message ?: "configuration binding failed for ${path.fileName}",
                    ),
                ),
            )
        }
    }

    private fun jsonPath(error: JacksonException): String {
        val builder = StringBuilder("$")
        for (reference in error.path) {
            if (reference.propertyName != null) {
                builder.append('.').append(reference.propertyName)
            } else {
                builder.append('[').append(reference.index).append(']')
            }
        }
        return builder.toString()
    }

    private fun fileFor(pluginId: String): Path = pluginConfigDirectory.resolve("$pluginId.json")

    private fun writeAtomically(target: Path, content: String) {
        Files.createDirectories(target.parent)
        val temporary = Files.createTempFile(target.parent, ".${target.fileName}.", ".tmp")
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temporary,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** 将 JSON 树转换成深度不可修改的 Kotlin 值. */
    internal fun freezeJson(node: JsonNode): Any? = when {
        node.isObject -> {
            val copy = LinkedHashMap<String, Any?>()
            for (name in node.propertyNames()) copy[name] = freezeJson(node.get(name))
            Collections.unmodifiableMap(copy)
        }

        node.isArray -> {
            val copy = ArrayList<Any?>()
            for (index in 0 until node.size()) copy += freezeJson(node.get(index))
            Collections.unmodifiableList<Any?>(copy)
        }
        node.isNull -> null
        node.isBoolean -> node.booleanValue()
        node.isString -> node.asString()
        node.isIntegralNumber -> if (node.canConvertToLong()) node.longValue() else BigInteger(node.asString())
        node.isNumber -> BigDecimal(node.asString())
        else -> node.asString()
    }

    private fun freezeTyped(value: Any?): Any =
        try {
            ConfigFreezer.freeze(value) ?: throw ConfigBindingException(
                listOf(ConfigFieldError("$", "configuration must not be null")),
            )
        } catch (error: ConfigBindingException) {
            throw error
        } catch (error: Exception) {
            throw ConfigBindingException(
                listOf(ConfigFieldError("$", error.message ?: "configuration could not be frozen")),
            )
        }

    /** 递归复制并冻结配置数据对象中的集合与数组, 避免共享可变状态. */
    internal object ConfigFreezer {
        private val completedMemo = ThreadLocal.withInitial { IdentityHashMap<Any, Any>() }

        fun freeze(value: Any?): Any? {
            if (value == null) return null
            completedMemo.get().clear()
            val visited = IdentityHashMap<Any, Any>()
            try {
                return freezeValue(value, visited)
            } finally {
                completedMemo.get().clear()
                completedMemo.remove()
            }
        }

        private fun freezeValue(value: Any?, visited: IdentityHashMap<Any, Any>): Any? {
            if (value == null) return null
            completedMemo.get()[value]?.let { return it }
            return when (value) {
                is String, is Boolean, is Char, is Enum<*> -> value
                is Byte, is Short, is Int, is Long, is Float, is Double -> value
                is BigInteger, is BigDecimal -> value
                is Pair<*, *> -> withActive(value, visited) {
                    Pair(freezeValue(value.first, visited), freezeValue(value.second, visited))
                }

                is Triple<*, *, *> -> withActive(value, visited) {
                    Triple(
                        freezeValue(value.first, visited),
                        freezeValue(value.second, visited),
                        freezeValue(value.third, visited),
                    )
                }

                is Map<*, *> -> withActive(value, visited) {
                    val copy = LinkedHashMap<Any?, Any?>()
                    for ((key, item) in value) copy[freezeValue(key, visited)] = freezeValue(item, visited)
                    Collections.unmodifiableMap(copy)
                }

                is Set<*> -> withActive(value, visited) {
                    Collections.unmodifiableSet(LinkedHashSet(value.map { freezeValue(it, visited) }))
                }

                is Collection<*> -> withActive(value, visited) {
                    val copy = ArrayList<Any?>()
                    for (item in value) copy += freezeValue(item, visited)
                    Collections.unmodifiableList<Any?>(copy)
                }

                is Array<*>, is IntArray, is LongArray, is BooleanArray, is DoubleArray,
                is FloatArray, is ShortArray, is ByteArray, is CharArray ->
                    throw ConfigBindingException(
                        listOf(
                            ConfigFieldError(
                                "$",
                                "unsupported mutable configuration array type: ${value.javaClass.name}",
                            ),
                        ),
                    )

                else -> {
                    if (value.javaClass.isRecord) {
                        return withActive(value, visited) { freezeRecord(value, visited) }
                    }
                    if (isImmutableJdkValue(value.javaClass)) return value
                    if (isOpaquePlatformType(value.javaClass)) {
                        throw ConfigBindingException(
                            listOf(
                                ConfigFieldError(
                                    "$",
                                    "unsupported mutable or opaque configuration value type: " +
                                        value.javaClass.name,
                                ),
                            ),
                        )
                    }
                    visited[value]?.let { return it }
                    visited[value] = value
                    var type: Class<*>? = value.javaClass
                    while (type != null && type != Any::class.java) {
                        for (field in type.declaredFields) {
                            if (Modifier.isStatic(field.modifiers) || field.isSynthetic) continue
                            if (!Modifier.isFinal(field.modifiers)) {
                                throw ConfigBindingException(
                                    listOf(
                                        ConfigFieldError(
                                            "$.${field.name}",
                                            "mutable configuration field is not allowed: ${type.name}.${field.name}",
                                        ),
                                    ),
                                )
                            }
                            if (!field.trySetAccessible()) {
                                throw ConfigBindingException(
                                    listOf(
                                        ConfigFieldError(
                                            "$",
                                            "cannot freeze config field ${type.name}.${field.name}",
                                        ),
                                    ),
                                )
                            }
                            val original = field.get(value)
                            val frozen = freezeValue(original, visited)
                            if (frozen !== original) {
                                try {
                                    field.set(value, frozen)
                                } catch (error: IllegalAccessException) {
                                    throw ConfigBindingException(
                                        listOf(
                                            ConfigFieldError(
                                                "$",
                                                "cannot replace config field ${type.name}.${field.name}: " +
                                                    error.message,
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                        type = type.superclass
                    }
                    value
                }
            }
        }

        private fun isImmutableJdkValue(type: Class<*>): Boolean =
            type.name.startsWith("java.time.") ||
                type == UUID::class.java ||
                type == java.net.URI::class.java ||
                type == java.util.Locale::class.java ||
                type == java.util.Currency::class.java ||
                type == java.io.File::class.java ||
                java.nio.charset.Charset::class.java.isAssignableFrom(type) ||
                type == java.util.regex.Pattern::class.java ||
                java.nio.file.Path::class.java.isAssignableFrom(type)

        private fun isOpaquePlatformType(type: Class<*>): Boolean {
            val name = type.name
            return name.startsWith("java.") || name.startsWith("javax.") ||
                name.startsWith("kotlin.") || name.startsWith("kotlinx.")
        }

        private inline fun <T> withActive(
            value: Any,
            visited: IdentityHashMap<Any, Any>,
            block: () -> T,
        ): T {
            if (visited.put(value, value) != null) {
                throw ConfigBindingException(
                    listOf(ConfigFieldError("$", "cyclic configuration value is not supported")),
                )
            }
            try {
                return block()
            } finally {
                visited.remove(value)
            }
        }

        private fun freezeRecord(value: Any, visited: IdentityHashMap<Any, Any>): Any {
            val type = value.javaClass
            val components = type.recordComponents
            val arguments = arrayOfNulls<Any?>(components.size)
            for ((index, component) in components.withIndex()) {
                component.accessor.trySetAccessible()
                val original = try {
                    component.accessor.invoke(value)
                } catch (error: Exception) {
                    throw ConfigBindingException(
                        listOf(ConfigFieldError("$.${component.name}", "cannot read record component: ${error.message}")),
                    )
                }
                arguments[index] = freezeValue(original, visited)
            }
            val frozen = try {
                val constructor = type.getDeclaredConstructor(*components.map { it.type }.toTypedArray())
                constructor.trySetAccessible()
                constructor.newInstance(*arguments)
            } catch (error: Exception) {
                throw ConfigBindingException(
                    listOf(
                        ConfigFieldError(
                            "$",
                            "cannot freeze immutable record ${type.name}: ${error.cause?.message ?: error.message}",
                        ),
                    ),
                )
            }
            for ((index, component) in components.withIndex()) {
                val exposed = try {
                    component.accessor.invoke(frozen)
                } catch (error: Exception) {
                    throw ConfigBindingException(
                        listOf(ConfigFieldError("$.${component.name}", "cannot revalidate frozen record component")),
                    )
                }
                val supplied = arguments[index]
                val requiresIdentity = supplied is Collection<*> || supplied is Map<*, *> ||
                    supplied is Pair<*, *> || supplied is Triple<*, *, *> ||
                    (supplied != null && supplied.javaClass.isRecord)
                if (requiresIdentity && exposed !== supplied || !requiresIdentity && exposed != supplied) {
                    throw ConfigBindingException(
                        listOf(
                            ConfigFieldError(
                                "$.${component.name}",
                                "record component does not preserve its frozen value (defensive mutable copy rejected)",
                            ),
                        ),
                    )
                }
            }
            completedMemo.get()[value] = frozen
            return frozen
        }
    }

    private data class ReloadCandidate(
        val id: String,
        val raw: ObjectNode,
        val typed: Any?,
        val frozen: Map<String, Any?>,
        val diff: ConfigDiff,
    )
}

/**
 * 计算两份 JSON 对象的 JSON Pointer 差异.
 *
 * @param old 旧 JSON 根.
 * @param new 新 JSON 根.
 * @return 新增、移除、修改的指针集合.
 */
internal fun diffJson(old: JsonNode, new: JsonNode): ConfigDiff {
    val added = sortedSetOf<String>()
    val removed = sortedSetOf<String>()
    val changed = sortedSetOf<String>()

    fun walk(path: String, before: JsonNode?, after: JsonNode?) {
        when {
            before == null && after != null -> added += path.ifEmpty { "/" }
            before != null && after == null -> removed += path.ifEmpty { "/" }
            before == null || after == null -> Unit
            before.isObject && after.isObject -> {
                val names = (before.propertyNames() + after.propertyNames()).toSortedSet()
                for (name in names) {
                    val escaped = name.replace("~", "~0").replace("/", "~1")
                    walk("$path/$escaped", before.get(name), after.get(name))
                }
            }

            before.isArray && after.isArray -> {
                val size = maxOf(before.size(), after.size())
                for (index in 0 until size) {
                    walk("$path/$index", before.get(index), after.get(index))
                }
            }

            before != after -> changed += path.ifEmpty { "/" }
        }
    }

    walk("", old, new)
    return ConfigDiff(added, removed, changed)
}
