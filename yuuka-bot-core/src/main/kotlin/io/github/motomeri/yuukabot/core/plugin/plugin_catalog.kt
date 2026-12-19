package io.github.motomeri.yuukabot.core.plugin

import io.github.motomeri.yuukabot.api.management.PluginRescanReport
import io.github.motomeri.yuukabot.api.management.PluginState
import io.github.motomeri.yuukabot.api.management.PluginView
import org.pf4j.DefaultVersionManager
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.PriorityQueue
import kotlin.io.path.isRegularFile

/** 插件 JAR 的轻量指纹, 用于检测运行中制品是否已变化. */
internal data class PluginFingerprint(
    val size: Long,
    val modifiedMillis: Long,
    val sha256: String,
)

/**
 * 协调器在锁内维护的一条插件目录记录.
 *
 * 所有可变字段都只能在生命周期协调器的单写者锁内修改; 对外查询使用 [PluginCatalog.views]
 * 生成的不可变快照, 不泄漏本对象.
 */
internal class PluginRecord(
    var path: Path,
    var metadata: PluginMetadata,
    var fingerprint: PluginFingerprint,
    var state: PluginState,
    var failureStage: String? = null,
    var failureReason: String? = null,
    var startedAt: Instant? = null,
    var leakWarnings: List<String> = emptyList(),
    var configState: String = "NONE",
    var runtimeLoaded: Boolean = false,
)

private data class DiskPlugin(
    val path: Path,
    val fingerprint: PluginFingerprint,
    val metadata: PluginMetadata?,
    val error: String?,
)

/**
 * 扫描插件目录, 严格校验元数据与依赖图, 并保存宿主查看所需的目录状态.
 *
 * 本类不创建类加载器、不调用 PF4J; 它只负责"哪些 JAR 合法、依赖边、拓扑顺序与拒绝原因".
 * 运行中插件的元数据不因重扫而改变, 仅报告待重载告警.
 *
 * @param pluginsDirectory 运行目录下的插件 JAR 目录.
 * @param clock 记录时间快照时使用的时钟.
 */
internal class PluginCatalog(
    val pluginsDirectory: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val versionManager = DefaultVersionManager()
    private val recordMap = LinkedHashMap<String, PluginRecord>()
    private val rejectedJarMap = LinkedHashMap<String, String>()
    private var effectiveRequiredMap: Map<String, List<String>> = emptyMap()
    private var effectiveOptionalMap: Map<String, List<String>> = emptyMap()
    private var dependentsMap: Map<String, List<String>> = emptyMap()
    private var startupOrder: List<String> = emptyList()

    init {
        Files.createDirectories(pluginsDirectory)
    }

    /** 返回当前全部插件记录; 只供协调器在锁内读取. */
    val records: Map<String, PluginRecord> get() = recordMap

    /** 返回当前有效启动顺序, 被依赖者在前. */
    val order: List<String> get() = startupOrder

    /** 返回最近一次扫描仍无法解析的 JAR 文件名与原因. */
    val rejectedJars: Map<String, String> get() = rejectedJarMap.toMap()

    /** 按 ID 取记录, 不存在时返回 null. */
    fun record(id: String): PluginRecord? = recordMap[id]

    /** 返回有效必需依赖 ID (仅已存在且版本满足). */
    fun requiredDependencies(id: String): List<String> = effectiveRequiredMap[id].orEmpty()

    /** 返回有效可选依赖 ID (仅已存在、版本满足且未被拒绝). */
    fun optionalDependencies(id: String): List<String> = effectiveOptionalMap[id].orEmpty()

    /** 返回声明依赖该插件的所有现存插件 ID, 包含必需与可选依赖方. */
    fun dependents(id: String): List<String> = dependentsMap[id].orEmpty()

    /** 返回可交给 PF4J 的合法 JAR 路径. */
    fun acceptedPaths(): List<Path> = recordMap.values
        .filter { it.state != PluginState.REJECTED && Files.isRegularFile(it.path) }
        .map { it.path }

    /**
     * 重新读取插件目录并校验依赖图.
     *
     * 已加载插件保留内存描述符与状态; 未加载条目整体刷新. 结果同时记录为下一次查询快照
     * 的数据源. 本方法必须在协调器独占操作中调用.
     *
     * @return 新增、恢复、移除、待重载与错误汇总.
     */
    fun scan(): PluginRescanReport {
        val oldRecords = recordMap.toMap()
        val disk = readDisk()
        val validById = disk.filter { it.metadata != null }.groupBy { it.metadata!!.id }
        val newRecords = LinkedHashMap<String, PluginRecord>()
        val newErrors = LinkedHashMap<String, String>()
        val pendingReload = mutableListOf<String>()

        // 已加载条目是当前运行事实, 重扫不得替换其描述符或状态.
        for ((id, old) in oldRecords) {
            if (!old.runtimeLoaded) continue
            newRecords[id] = old
            val candidates = validById[id].orEmpty()
            val candidate = candidates.firstOrNull()
            when {
                candidate == null -> {
                    newErrors[id] = "JAR is missing or invalid for loaded plugin '$id'; restore it " +
                        "before unload or reload"
                }

                candidates.size > 1 -> {
                    newErrors[id] = "duplicate plugin id '$id' in JARs: " +
                        candidates.joinToString { it.path.fileName.toString() }
                    val changed = candidates.any { item ->
                        item.path.toAbsolutePath().normalize() != old.path.toAbsolutePath().normalize() ||
                            item.fingerprint != old.fingerprint
                    }
                    if (changed) {
                        pendingReload += id
                    }
                }

                candidate.path.toAbsolutePath().normalize() != old.path.toAbsolutePath().normalize() ||
                    candidate.fingerprint != old.fingerprint -> {
                    pendingReload += id
                }
            }
        }

        val metadataErrors = LinkedHashMap<String, String>()
        for ((id, candidates) in validById) {
            if (newRecords.containsKey(id)) continue
            if (candidates.size > 1) {
                val reason = "duplicate plugin id '$id' in JARs: " +
                    candidates.joinToString { it.path.fileName.toString() }
                metadataErrors[id] = reason
                val first = candidates.first()
                newRecords[id] = PluginRecord(
                    path = first.path,
                    metadata = first.metadata!!,
                    fingerprint = first.fingerprint,
                    state = PluginState.REJECTED,
                    failureStage = "VALIDATION",
                    failureReason = reason,
                )
            } else {
                val candidate = candidates.single()
                newRecords[id] = PluginRecord(
                    path = candidate.path,
                    metadata = candidate.metadata!!,
                    fingerprint = candidate.fingerprint,
                    state = PluginState.DISCOVERED,
                    configState = initialConfigState(candidate.metadata!!),
                )
            }
        }

        val newRejectedJars = LinkedHashMap<String, String>()
        for (item in disk) {
            if (item.metadata != null) continue
            newRejectedJars[item.path.fileName.toString()] =
                item.error ?: "invalid plugin metadata"
        }

        val validation = validateGraph(newRecords, metadataErrors)
        applyValidation(newRecords, validation.errors)
        effectiveRequiredMap = validation.required
        effectiveOptionalMap = validation.optional
        dependentsMap = validation.dependents
        startupOrder = validation.order

        for ((id, record) in newRecords) {
            if (record.state == PluginState.REJECTED) {
                newErrors[id] = record.failureReason ?: "invalid plugin metadata"
            }
        }
        for ((file, reason) in newRejectedJars) newErrors[file] = reason
        val discovered = mutableListOf<String>()
        val revalidated = mutableListOf<String>()
        val removed = mutableListOf<String>()
        for ((id, record) in newRecords) {
            if (record.runtimeLoaded || record.state == PluginState.REJECTED) continue
            val old = oldRecords[id]
            if (old == null) discovered += id
            else if (old.state == PluginState.REJECTED) revalidated += id
        }
        for ((id, old) in oldRecords) {
            if (!old.runtimeLoaded && id !in newRecords) removed += id
        }
        recordMap.clear()
        recordMap.putAll(newRecords)
        rejectedJarMap.clear()
        rejectedJarMap.putAll(newRejectedJars)
        return PluginRescanReport(
            discovered = discovered.toList(),
            revalidated = revalidated.toList(),
            removed = removed.toList(),
            pendingReload = pendingReload.toList(),
            errors = newErrors.toMap(),
        )
    }

    private fun readDisk(): List<DiskPlugin> {
        val jars = Files.list(pluginsDirectory).use { stream ->
            stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".jar", ignoreCase = true) }
                .sorted(Comparator.comparing { it.fileName.toString() })
                .toList()
        }
        return jars.map { path ->
            val normalized = path.toAbsolutePath().normalize()
            val fingerprint = fingerprint(normalized)
            try {
                DiskPlugin(
                    path = normalized,
                    fingerprint = fingerprint,
                    metadata = PluginMetadataParser.readFromJar(normalized),
                    error = null,
                )
            } catch (error: PluginMetadataException) {
                DiskPlugin(normalized, fingerprint, null, error.message)
            } catch (error: Exception) {
                DiskPlugin(
                    normalized,
                    fingerprint,
                    null,
                    "cannot read plugin: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private fun fingerprint(path: Path): PluginFingerprint {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return PluginFingerprint(
            size = Files.size(path),
            modifiedMillis = Files.getLastModifiedTime(path).toMillis(),
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
        )
    }

    private fun validateGraph(
        candidates: LinkedHashMap<String, PluginRecord>,
        externalErrors: Map<String, String>,
    ): GraphValidation {
        val directErrors = LinkedHashMap<String, String>(externalErrors)
        for ((id, record) in candidates) {
            if (record.runtimeLoaded || id in directErrors) continue
            val metadata = record.metadata
            if (!checkConstraint(HOST_VERSION, metadata.requires)) {
                directErrors[id] = "requires host version '${metadata.requires}', current is $HOST_VERSION"
                continue
            }
            for (dependency in metadata.dependencies) {
                val target = candidates[dependency.id]
                val compatible = target != null && checkConstraint(target.metadata.version, dependency.version)
                when {
                    target == null && !dependency.optional -> {
                        directErrors[id] = "required dependency '${dependency.id}' is missing"
                        break
                    }

                    target != null && !compatible && !dependency.optional -> {
                        directErrors[id] = "required dependency '${dependency.id}' version " +
                            "'${dependency.version}' is not satisfied by '${target.metadata.version}'"
                        break
                    }
                }
            }
        }

        val cycleNodes = findCycleNodes(candidates, directErrors)
        val rejectedReasons = LinkedHashMap<String, String>(directErrors)
        for (id in cycleNodes) {
            rejectedReasons.putIfAbsent(id, "dependency cycle detected involving: ${cycleNodes.sorted().joinToString()}")
        }

        var changed = true
        while (changed) {
            changed = false
            for ((id, record) in candidates) {
                if (record.runtimeLoaded || id in rejectedReasons) continue
                val badRequired = record.metadata.dependencies.firstOrNull { dependency ->
                    !dependency.optional && dependency.id in rejectedReasons
                }
                if (badRequired != null) {
                    rejectedReasons[id] = "required dependency '${badRequired.id}' is not loadable"
                    changed = true
                }
            }
        }

        val required = LinkedHashMap<String, List<String>>()
        val optional = LinkedHashMap<String, List<String>>()
        for ((id, record) in candidates) {
            if (id in rejectedReasons) continue
            val requiredEdges = mutableListOf<String>()
            val optionalEdges = mutableListOf<String>()
            for (dependency in record.metadata.dependencies) {
                val target = candidates[dependency.id] ?: continue
                if (dependency.id in rejectedReasons) continue
                if (!checkConstraint(target.metadata.version, dependency.version)) continue
                if (dependency.optional) optionalEdges += dependency.id else requiredEdges += dependency.id
            }
            required[id] = requiredEdges.toList()
            optional[id] = optionalEdges.toList()
        }

        val dependents = LinkedHashMap<String, MutableList<String>>()
        for (record in candidates.values) {
            for (dependency in record.metadata.dependencies) {
                if (dependency.id != record.metadata.id && candidates.containsKey(dependency.id)) {
                    dependents.getOrPut(dependency.id) { mutableListOf() } += record.metadata.id
                }
            }
        }

        val order = topologicalOrder(candidates, rejectedReasons, required, optional)
        return GraphValidation(
            errors = rejectedReasons.toMap(),
            required = required,
            optional = optional,
            dependents = dependents.mapValues { it.value.toList() },
            order = order,
        )
    }

    private fun findCycleNodes(
        candidates: Map<String, PluginRecord>,
        directErrors: Map<String, String>,
    ): Set<String> {
        val adjacency = candidates.mapValues { (id, record) ->
            if (id in directErrors) {
                emptyList()
            } else {
                record.metadata.dependencies.map { it.id }.filter { dep ->
                    candidates.containsKey(dep) && dep !in directErrors
                }
            }
        }
        val color = mutableMapOf<String, Int>()
        val stack = ArrayDeque<String>()
        val cycle = mutableSetOf<String>()

        fun visit(id: String) {
            color[id] = 1
            stack.addLast(id)
            for (next in adjacency[id].orEmpty()) {
                if (!candidates.containsKey(next)) continue
                when (color[next] ?: 0) {
                    0 -> visit(next)
                    1 -> {
                        val start = stack.indexOf(next)
                        if (start >= 0) cycle += stack.drop(start)
                    }
                }
            }
            stack.removeLast()
            color[id] = 2
        }

        for (id in candidates.keys) {
            if (id !in directErrors && (color[id] ?: 0) == 0) visit(id)
        }
        return cycle
    }

    private fun topologicalOrder(
        candidates: Map<String, PluginRecord>,
        rejected: Map<String, String>,
        required: Map<String, List<String>>,
        optional: Map<String, List<String>>,
    ): List<String> {
        val indegree = mutableMapOf<String, Int>()
        val outgoing = mutableMapOf<String, MutableList<String>>()
        val nodes = candidates.keys.filter { it !in rejected }
        for (node in nodes) {
            indegree[node] = 0
        }
        for (node in nodes) {
            val dependencies = (required[node].orEmpty() + optional[node].orEmpty()).distinct()
            for (dependency in dependencies) {
                if (dependency !in indegree) continue
                outgoing.getOrPut(dependency) { mutableListOf() } += node
                indegree[node] = (indegree[node] ?: 0) + 1
            }
        }
        val ready = PriorityQueue<String>()
        indegree.filterValues { it == 0 }.keys.forEach(ready::add)
        val result = mutableListOf<String>()
        while (ready.isNotEmpty()) {
            val node = ready.remove()
            result += node
            for (dependent in outgoing[node].orEmpty()) {
                val remaining = (indegree[dependent] ?: 0) - 1
                indegree[dependent] = remaining
                if (remaining == 0) ready.add(dependent)
            }
        }
        if (result.size != nodes.size) {
            // 图校验已拒绝环上节点; 此分支只作为异常图结构的确定性兜底.
            result += nodes.filterNot { it in result }.sorted()
        }
        return result
    }

    private fun applyValidation(
        candidates: LinkedHashMap<String, PluginRecord>,
        errors: Map<String, String>,
    ) {
        for ((id, record) in candidates) {
            if (record.runtimeLoaded) continue
            val error = errors[id]
            if (error != null) {
                record.state = PluginState.REJECTED
                record.failureStage = "VALIDATION"
                record.failureReason = error
                record.startedAt = null
            } else {
                record.state = PluginState.DISCOVERED
                record.failureStage = null
                record.failureReason = null
                record.startedAt = null
            }
        }
    }

    private fun checkConstraint(version: String, constraint: String): Boolean =
        try {
            versionManager.checkVersionConstraint(version, constraint)
        } catch (_: RuntimeException) {
            false
        }

    private fun initialConfigState(metadata: PluginMetadata): String =
        if (metadata.configClass != null) "DECLARED" else "RAW"

    /** 返回供 HTTP 查询的不可变插件快照, 顺序与发现顺序一致. */
    fun views(): List<PluginView> = recordMap.values.map { record ->
        PluginView(
            id = record.metadata.id,
            name = record.metadata.name,
            version = record.metadata.version,
            state = record.state,
            unloadable = record.metadata.unloadable,
            dependencies = record.metadata.dependencies.map { it.id },
            dependents = dependentsMap[record.metadata.id].orEmpty(),
            configState = record.configState,
            failureStage = record.failureStage,
            failureReason = record.failureReason,
            leakWarnings = record.leakWarnings,
            startedAt = record.startedAt,
        )
    }

    /** 返回单插件视图; 不存在时返回 null. */
    fun view(id: String): PluginView? = views().firstOrNull { it.id == id }

    /**
     * 计算当前的已加载依赖子树, 包含自身与全部必需/可选依赖方.
     *
     * @param rootId 起点插件.
     * @param loadedOnly 为 true 时只纳入 runtimeLoaded 的依赖方.
     */
    fun loadedSubtree(rootId: String, loadedOnly: Boolean = true): Set<String> {
        val subtree = linkedSetOf(rootId)
        val queue = ArrayDeque<String>()
        queue += rootId
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependentsMap[current].orEmpty()) {
                if (dependent in subtree) continue
                if (loadedOnly && recordMap[dependent]?.runtimeLoaded != true) continue
                subtree += dependent
                queue += dependent
            }
        }
        return subtree
    }

    /** 计算某插件的有效必需依赖闭包, 包含自身, 保持拓扑顺序无关. */
    fun requiredClosure(id: String): Set<String> {
        val closure = linkedSetOf(id)
        val queue = ArrayDeque<String>()
        queue += id
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependency in requiredDependencies(current)) {
                if (closure.add(dependency)) queue += dependency
            }
        }
        return closure
    }

    /** 按全局启动顺序升序返回给定节点. */
    fun inStartupOrder(ids: Collection<String>): List<String> {
        val index = startupOrder.withIndex().associate { it.value to it.index }
        return ids.distinct().sortedBy { index[it] ?: Int.MAX_VALUE }
    }

    private data class GraphValidation(
        val errors: Map<String, String>,
        val required: Map<String, List<String>>,
        val optional: Map<String, List<String>>,
        val dependents: Map<String, List<String>>,
        val order: List<String>,
    )
}
