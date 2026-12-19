package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier
import org.pf4j.DefaultVersionManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.InputStream
import java.nio.file.Path
import java.util.jar.JarFile

/** 宿主发布的语义版本, 用作 PF4J system version 与 `requires` 校验基准. */
internal const val HOST_VERSION = "0.1.0"

internal const val PLUGIN_ID_PATTERN = "^[a-z][a-z0-9]*(?:-[a-z0-9]+)*$"

private val SEMANTIC_VERSION = Regex(
    "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)" +
        "(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$",
)
private val JAVA_CLASS_NAME = Regex(
    "^[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*$",
)

/**
 * `plugin.json` 中声明的一条插件依赖.
 *
 * @property id 被依赖插件 ID.
 * @property version jSemVer 版本约束表达式.
 * @property optional 是否可选; 可选依赖缺失或版本不满足时只视为不可用.
 */
internal data class PluginDependencyMetadata(
    val id: String,
    val version: String = "*",
    val optional: Boolean = false,
)

/**
 * 插件 JAR 根 `plugin.json` 的完整、已校验元数据.
 *
 * @property schemaVersion 元数据格式版本, 当前只支持 1.
 * @property id 小写 kebab-case 插件 ID.
 * @property name 展示名.
 * @property version 插件语义版本.
 * @property description 可选描述.
 * @property provider 可选作者或提供者.
 * @property license 可选许可证标识.
 * @property requires 宿主版本约束, 缺省 `*`.
 * @property unloadable 是否允许卸载与热重载.
 * @property entrypoint 入口类全限定名.
 * @property basePackages Spring 组件扫描包; 缺省为入口类所在包.
 * @property dependencies 声明的依赖列表, 保持声明顺序.
 * @property configClass 可选配置数据类全限定名.
 * @property migrationLocation 可选数据库迁移位置.
 * @property webBasePath 已规范化的插件路由相对前缀, 根为 `/`.
 * @property publicPaths 相对 `webBasePath` 的匿名访问路径.
 * @property panels 已校验的声明式或 iframe 面板声明树; 本任务不负责渲染.
 */
internal data class PluginMetadata(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val version: String,
    val description: String?,
    val provider: String?,
    val license: String?,
    val requires: String,
    val unloadable: Boolean,
    val entrypoint: String,
    val basePackages: List<String>,
    val dependencies: List<PluginDependencyMetadata>,
    val configClass: String?,
    val migrationLocation: String?,
    val webBasePath: String,
    val publicPaths: List<String>,
    val panels: JsonNode?,
)

/** 元数据字段缺失、类型错误或语义非法时抛出的受检业务异常. */
internal class PluginMetadataException(message: String) : RuntimeException(message)

/**
 * 严格解析并校验 `plugin.json`.
 *
 * 顶层与已知嵌套对象均拒绝未知字段, 仅允许顶层 `x-` 扩展字段. 所有错误都带 JSON 路径,
 * 不让拼写错误或错误类型被静默忽略.
 */
internal object PluginMetadataParser {

    private val mapper = JsonMapper.builder().build()
    private val versionManager = DefaultVersionManager()

    private val TOP_LEVEL_FIELDS = setOf(
        "schemaVersion", "id", "name", "version", "description", "provider", "license",
        "requires", "unloadable", "entrypoint", "spring", "dependencies", "config",
        "database", "web", "panels",
    )
    private val RESERVED_IDS = setOf("host", "core", "console")

    /** 从 JAR 根直接读取 `plugin.json`, 不通过插件类加载器或 `getResource`. */
    fun readFromJar(jarPath: Path): PluginMetadata {
        if (!jarPath.fileName.toString().endsWith(".jar", ignoreCase = true)) {
            throw PluginMetadataException("plugin must be a .jar file: ${jarPath.fileName}")
        }
        try {
            JarFile(jarPath.toFile()).use { jar ->
                val entry = jar.getJarEntry("plugin.json")
                    ?: throw PluginMetadataException("plugin.json is missing at JAR root")
                if (entry.size > MAX_METADATA_BYTES) {
                    throw PluginMetadataException("plugin.json exceeds $MAX_METADATA_BYTES bytes")
                }
                val root = entryInputStream(jar, entry).use { stream ->
                    mapper.readTree(stream.readNBytes(MAX_METADATA_BYTES + 1))
                }
                return parse(root)
            }
        } catch (error: PluginMetadataException) {
            throw error
        } catch (error: Exception) {
            throw PluginMetadataException(
                "cannot read plugin.json: ${error.message ?: error.javaClass.simpleName}",
            )
        }
    }

    private fun entryInputStream(jar: JarFile, entry: java.util.jar.JarEntry): InputStream =
        jar.getInputStream(entry)

    /** 解析一个已读取的 JSON 根节点. */
    fun parse(root: JsonNode): PluginMetadata {
        val obj = requireObject(root, "$")
        requireKnownFields(obj, TOP_LEVEL_FIELDS, "$")

        val schemaVersion = requireInt(obj, "schemaVersion", "$")
        if (schemaVersion != 1) {
            fail("$.schemaVersion", "unsupported schemaVersion $schemaVersion, expected 1")
        }
        val id = requireText(obj, "id", "$")
        validatePluginId(id, "$.id")
        val name = requireText(obj, "name", "$")
        if (name.length > 128) fail("$.name", "must not exceed 128 characters")
        val version = requireText(obj, "version", "$")
        validateSemanticVersion(version, "$.version")
        val unloadable = requireBoolean(obj, "unloadable", "$")
        if (id == "database" && unloadable) {
            fail("$.unloadable", "database plugin must not be unloadable")
        }
        val entrypoint = requireText(obj, "entrypoint", "$")
        validateClassName(entrypoint, "$.entrypoint")

        val requires = optionalText(obj, "requires", "$") ?: "*"
        validateConstraint(requires, version, "$.requires")

        val basePackages = optionalObject(obj, "spring", "$", setOf("basePackages"))
            ?.let { spring ->
                optionalTextArray(spring, "basePackages", "$.spring.basePackages")
                    ?.also { packages ->
                        if (packages.isEmpty()) {
                            fail("$.spring.basePackages", "must not be empty when declared")
                        }
                        packages.forEachIndexed { index, value ->
                            validateClassName(value, "$.spring.basePackages[$index]")
                        }
                    }
            }
            ?: listOf(entrypoint.substringBeforeLast('.', missingDelimiterValue = ""))
                .filter { it.isNotEmpty() }

        val dependencies = parseDependencies(obj.get("dependencies"))
        if (dependencies.any { it.id == id }) {
            fail("$.dependencies", "plugin must not depend on itself")
        }

        val configClass = optionalObject(obj, "config", "$", setOf("class"))
            ?.let { config ->
                optionalText(config, "class", "$.config.class")
                    ?.also { validateClassName(it, "$.config.class") }
            }
        val migrationLocation = optionalObject(
            obj,
            "database",
            "$",
            setOf("migrationLocation"),
        )?.let { database ->
            optionalText(database, "migrationLocation", "$.database.migrationLocation")
                ?.also {
                    if (it.isBlank()) fail("$.database.migrationLocation", "must not be blank")
                }
        }

        val web = parseWeb(obj.get("web"))
        val panels = obj.get("panels")?.let { rawPanels ->
            validatePanels(rawPanels)
            rawPanels.deepCopy()
        }

        return PluginMetadata(
            schemaVersion = schemaVersion,
            id = id,
            name = name,
            version = version,
            description = optionalText(obj, "description", "$"),
            provider = optionalText(obj, "provider", "$"),
            license = optionalText(obj, "license", "$"),
            requires = requires,
            unloadable = unloadable,
            entrypoint = entrypoint,
            basePackages = basePackages,
            dependencies = dependencies,
            configClass = configClass,
            migrationLocation = migrationLocation,
            webBasePath = web.first,
            publicPaths = web.second,
            panels = panels,
        )
    }

    private fun parseDependencies(node: JsonNode?): List<PluginDependencyMetadata> {
        if (node == null) return emptyList()
        if (!node.isArray) fail("$.dependencies", "must be an array")
        val dependencies = mutableListOf<PluginDependencyMetadata>()
        val seen = mutableSetOf<String>()
        for ((index, element) in node.withIndex()) {
            val path = "$.dependencies[$index]"
            val item = requireObject(element, path)
            requireKnownFields(item, setOf("id", "version", "optional"), path)
            val id = requireText(item, "id", path)
            validatePluginId(id, "$path.id")
            if (!seen.add(id)) fail("$path.id", "duplicate dependency id '$id'")
            val version = optionalText(item, "version", path) ?: "*"
            validateConstraint(version, "0.0.0", "$path.version")
            val optional = item.get("optional")?.let { raw ->
                requireBooleanValue(raw, "$path.optional")
            } ?: false
            dependencies += PluginDependencyMetadata(id, version, optional)
        }
        return dependencies.toList()
    }

    private fun parseWeb(node: JsonNode?): Pair<String, List<String>> {
        if (node == null) return "/" to emptyList()
        val path = "$.web"
        val web = requireObject(node, path)
        requireKnownFields(web, setOf("basePath", "publicPaths"), path)
        val basePath = normalizeBasePath(optionalText(web, "basePath", path) ?: "/", "$path.basePath")
        val publicPaths = optionalTextArray(web, "publicPaths", "$path.publicPaths").orEmpty()
            .mapIndexed { index, raw ->
                normalizeWebPath(raw, "$path.publicPaths[$index]")
            }
        return basePath to publicPaths
    }

    private fun validatePanels(node: JsonNode) {
        if (!node.isArray) fail("$.panels", "must be an array")
        val ids = mutableSetOf<String>()
        for ((index, element) in node.withIndex()) {
            val path = "$.panels[$index]"
            val panel = requireObject(element, path)
            requireKnownFields(
                panel,
                setOf("id", "title", "type", "data", "refreshSeconds", "items", "path"),
                path,
            )
            val id = requireText(panel, "id", path)
            try {
                NamespacedIdentifier.parse(id)
            } catch (error: IllegalArgumentException) {
                fail("$path.id", "must be a NamespacedIdentifier: ${error.message}")
            }
            if (!ids.add(id)) fail("$path.id", "duplicate panel id '$id'")
            requireText(panel, "title", path)
            panel.get("refreshSeconds")?.let { refresh ->
                val value = requireIntValue(refresh, "$path.refreshSeconds")
                if (value < 0) fail("$path.refreshSeconds", "must not be negative")
            }
            when (val type = requireText(panel, "type", path)) {
                "declarative" -> {
                    val data = requireObject(
                        panel.get("data") ?: fail("$path.data", "is required for declarative panel"),
                        "$path.data",
                    )
                    requireKnownFields(data, setOf("method", "path"), "$path.data")
                    if (requireText(data, "method", "$path.data") != "GET") {
                        fail("$path.data.method", "must be GET")
                    }
                    validateRelativePath(requireText(data, "path", "$path.data"), "$path.data.path")
                    val items = panel.get("items")
                        ?: fail("$path.items", "is required for declarative panel")
                    validateItems(items, "$path.items")
                }

                "iframe" -> {
                    validateRelativePath(requireText(panel, "path", path), "$path.path")
                }

                else -> fail("$path.type", "unsupported panel type '$type'")
            }
        }
    }

    private fun validateItems(node: JsonNode, path: String) {
        if (!node.isArray) fail(path, "must be an array")
        for ((index, element) in node.withIndex()) {
            val itemPath = "$path[$index]"
            val item = requireObject(element, itemPath)
            when (val type = requireText(item, "type", itemPath)) {
                "text" -> {
                    requireKnownFields(item, setOf("type", "text", "bind", "style"), itemPath)
                    if (!item.has("text") && !item.has("bind")) {
                        fail(itemPath, "text item requires text or bind")
                    }
                }

                "chart" -> {
                    requireKnownFields(item, setOf("type", "chartType", "title", "bind"), itemPath)
                    if (requireText(item, "chartType", itemPath) !in setOf("bar", "line")) {
                        fail("$itemPath.chartType", "must be bar or line")
                    }
                    requireText(item, "title", itemPath)
                    requireText(item, "bind", itemPath)
                }

                "container" -> {
                    requireKnownFields(
                        item,
                        setOf("type", "layout", "height", "children"),
                        itemPath,
                    )
                    if (requireText(item, "layout", itemPath) !in setOf("list", "scroll")) {
                        fail("$itemPath.layout", "must be list or scroll")
                    }
                    validateItems(
                        item.get("children") ?: fail("$itemPath.children", "is required"),
                        "$itemPath.children",
                    )
                }

                "input" -> {
                    requireKnownFields(
                        item,
                        setOf(
                            "type", "key", "label", "inputType", "options", "min", "max",
                            "required",
                        ),
                        itemPath,
                    )
                    requireText(item, "key", itemPath)
                    requireText(item, "label", itemPath)
                    val inputType = requireText(item, "inputType", itemPath)
                    if (inputType !in setOf("text", "textarea", "number", "select", "boolean", "secret")) {
                        fail("$itemPath.inputType", "unsupported inputType '$inputType'")
                    }
                }

                "switch", "button" -> {
                    requireKnownFields(
                        item,
                        if (type == "switch") {
                            setOf("type", "key", "label", "action")
                        } else {
                            setOf("type", "label", "action")
                        },
                        itemPath,
                    )
                    requireText(item, "label", itemPath)
                    if (type == "switch") requireText(item, "key", itemPath)
                    validateAction(item.get("action"), "$itemPath.action")
                }

                else -> fail("$itemPath.type", "unsupported item type '$type'")
            }
        }
    }

    private fun validateAction(node: JsonNode?, path: String) {
        val action = requireObject(node ?: fail(path, "is required"), path)
        requireKnownFields(action, setOf("method", "path", "body", "confirm"), path)
        if (requireText(action, "method", path) != "POST") fail("$path.method", "must be POST")
        validateRelativePath(requireText(action, "path", path), "$path.path")
        action.get("body")?.let { body ->
            if (!body.isString && !body.isObject) fail("$path.body", "must be fields or an object")
        }
        action.get("confirm")?.let { confirm -> requireBooleanValue(confirm, "$path.confirm") }
    }

    private fun validatePluginId(id: String, path: String) {
        if (id.length !in 2..63 || !Regex(PLUGIN_ID_PATTERN).matches(id)) {
            fail(path, "must match $PLUGIN_ID_PATTERN and be 2-63 characters")
        }
        if (id in RESERVED_IDS) fail(path, "plugin id '$id' is reserved")
    }

    private fun validateSemanticVersion(version: String, path: String) {
        if (!SEMANTIC_VERSION.matches(version)) {
            fail(path, "must be a semantic version such as 1.2.3")
        }
    }

    private fun validateClassName(value: String, path: String) {
        if (!JAVA_CLASS_NAME.matches(value)) fail(path, "must be a valid class or package name")
    }

    private fun validateConstraint(constraint: String, version: String, path: String) {
        if (constraint.isBlank()) fail(path, "must not be blank")
        try {
            versionManager.checkVersionConstraint(version, constraint)
        } catch (error: RuntimeException) {
            fail(path, "invalid version constraint '$constraint': ${error.message}")
        }
    }

    private fun normalizeBasePath(raw: String, path: String): String {
        if (!raw.startsWith("/")) fail(path, "must start with '/'")
        if (raw.contains('\\') || raw.contains('?') || raw.contains('#') || raw.any { it.isWhitespace() }) {
            fail(path, "contains forbidden path characters")
        }
        val segments = raw.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) fail(path, "must not contain dot segments")
        if (raw.contains("//")) fail(path, "must not contain empty path segments")
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    private fun normalizeWebPath(raw: String, path: String): String {
        if (!raw.startsWith("/")) fail(path, "must be a relative path starting with '/'")
        if (raw.contains('\\') || raw.contains('?') || raw.contains('#') || raw.any { it.isWhitespace() }) {
            fail(path, "contains forbidden path characters")
        }
        val segments = raw.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) fail(path, "must not contain dot segments")
        if (raw.contains("//")) fail(path, "must not contain empty path segments")
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    private fun validateRelativePath(raw: String, path: String) {
        if (raw.startsWith("/") || raw.contains('\\') || raw.contains("://") ||
            raw.contains('?') || raw.contains('#') || raw.any { it.isWhitespace() }
        ) {
            fail(path, "must be a relative path without query, fragment or whitespace")
        }
        val segments = raw.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == "." || it == ".." }) {
            fail(path, "must not be empty or contain dot segments")
        }
    }

    private fun requireObject(node: JsonNode, path: String): ObjectNode {
        if (!node.isObject) fail(path, "must be a JSON object")
        return node as ObjectNode
    }

    private fun optionalObject(
        parent: ObjectNode,
        field: String,
        parentPath: String,
        allowed: Set<String>,
    ): ObjectNode? {
        val raw = parent.get(field) ?: return null
        val path = "$parentPath.$field"
        val obj = requireObject(raw, path)
        requireKnownFields(obj, allowed, path)
        return obj
    }

    private fun requireKnownFields(node: ObjectNode, allowed: Set<String>, path: String) {
        for (name in node.propertyNames()) {
            if (name !in allowed && !(path == "$" && name.startsWith("x-"))) {
                fail("$path.$name", "unknown field")
            }
        }
    }

    private fun requireText(node: ObjectNode, field: String, path: String): String =
        optionalText(node, field, path) ?: fail("$path.$field", "is required")

    private fun optionalText(node: ObjectNode, field: String, path: String): String? {
        val raw = node.get(field) ?: return null
        if (raw.isNull) return null
        if (!raw.isString) fail("$path.$field", "must be a string")
        return raw.asString()
    }

    private fun requireInt(node: ObjectNode, field: String, path: String): Int =
        requireIntValue(node.get(field) ?: fail("$path.$field", "is required"), "$path.$field")

    private fun requireIntValue(raw: JsonNode, path: String): Int {
        if (!raw.isInt) fail(path, "must be an integer")
        return raw.intValue()
    }

    private fun requireBoolean(node: ObjectNode, field: String, path: String): Boolean =
        requireBooleanValue(node.get(field) ?: fail("$path.$field", "is required"), "$path.$field")

    private fun requireBooleanValue(raw: JsonNode, path: String): Boolean {
        if (!raw.isBoolean) fail(path, "must be a boolean")
        return raw.booleanValue()
    }

    private fun optionalTextArray(node: ObjectNode, field: String, path: String): List<String>? {
        val raw = node.get(field) ?: return null
        if (raw.isNull) return null
        if (!raw.isArray) fail(path, "must be an array of strings")
        val array = raw as ArrayNode
        return array.mapIndexed { index, element ->
            if (!element.isString) fail("$path[$index]", "must be a string")
            element.asString()
        }
    }

    private fun fail(path: String, message: String): Nothing =
        throw PluginMetadataException("$path: $message")

    private const val MAX_METADATA_BYTES = 1_048_576
}
