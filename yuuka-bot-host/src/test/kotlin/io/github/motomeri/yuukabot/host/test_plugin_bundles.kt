package io.github.motomeri.yuukabot.host

import java.io.StringWriter
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/**
 * 宿主集成测试专用插件夹具生成器.
 *
 * 测试现场用 JDK 编译器编译极小的 Java 插件并打包为真实薄 JAR, 不依赖工作区中的示例插件仓,
 * 也不把任何测试类或依赖打进产物. 所有临时源码与类都位于测试 JVM 的 build/tmp 下.
 */
object TestPluginBundles {

    fun buildAll(pluginsDirectory: Path) {
        Files.createDirectories(pluginsDirectory)
        val built = mutableListOf<Path>()
        buildJar(
            pluginsDirectory,
            "it-a-1.0.0.jar",
            metadata(
                id = "it-a",
                unloadable = false,
                entrypoint = "it.a.PluginA",
                dependencies = emptyList(),
            ),
            mapOf("it.a.PluginA" to PLUGIN_A),
            built.toList(),
        )
        built.add(pluginsDirectory.resolve("it-a-1.0.0.jar"))
        buildJar(
            pluginsDirectory,
            "it-b-1.0.0.jar",
            metadata(
                id = "it-b",
                entrypoint = "it.b.PluginB",
                dependencies = listOf("it-a"),
            ),
            mapOf("it.b.PluginB" to PLUGIN_B_ENTRY, "it.b.TimestampBean" to PLUGIN_B_BEAN),
            built.toList(),
        )
        built.add(pluginsDirectory.resolve("it-b-1.0.0.jar"))
        buildJar(
            pluginsDirectory,
            "it-c-1.0.0.jar",
            metadata(
                id = "it-c",
                entrypoint = "it.c.PluginC",
                dependencies = listOf("it-a"),
            ),
            mapOf("it.c.PluginC" to PLUGIN_C_ENTRY, "it.c.TimestampBean" to PLUGIN_C_BEAN),
            built.toList(),
        )
        built.add(pluginsDirectory.resolve("it-c-1.0.0.jar"))
        buildJar(
            pluginsDirectory,
            "it-d-1.0.0.jar",
            metadata(
                id = "it-d",
                entrypoint = "it.d.PluginD",
                dependencies = listOf("it-b", "it-c"),
            ),
            mapOf("it.d.PluginD" to PLUGIN_D_ENTRY, "it.d.StartupReporter" to PLUGIN_D_BEAN),
            built.toList(),
        )
        built.add(pluginsDirectory.resolve("it-d-1.0.0.jar"))
        buildJar(
            pluginsDirectory,
            "it-e-1.0.0.jar",
            metadata(
                id = "it-e",
                entrypoint = "it.e.PluginE",
                dependencies = emptyList(),
                extra = """,
                    "config": {"class": "it.e.EConfig"},
                    "web": {"basePath": "/", "publicPaths": ["/public"]}
                """.trimIndent(),
            ),
            mapOf(
                "it.e.PluginE" to PLUGIN_E_ENTRY,
                "it.e.EConfig" to PLUGIN_E_CONFIG,
            ),
            built.toList(),
        )
    }

    fun buildLateJar(pluginsDirectory: Path): Path {
        Files.createDirectories(pluginsDirectory)
        val target = pluginsDirectory.resolve("it-late-1.0.0.jar")
        buildJar(
            pluginsDirectory,
            target.fileName.toString(),
            metadata(
                id = "it-late",
                entrypoint = "it.late.PluginLate",
                dependencies = emptyList(),
            ),
            mapOf("it.late.PluginLate" to PLUGIN_LATE),
        )
        return target
    }

    fun buildAdapterJar(pluginsDirectory: Path) {
        Files.createDirectories(pluginsDirectory)
        buildJar(
            pluginsDirectory,
            "it-adapter-1.0.0.jar",
            metadata(
                id = "it-adapter",
                entrypoint = "it.adapter.PluginAdapter",
                dependencies = emptyList(),
                unloadable = false,
            ),
            mapOf(
                "it.adapter.PluginAdapter" to ADAPTER_ENTRY,
                "it.adapter.AdapterConfig" to ADAPTER_CONFIG,
            ),
        )
    }

    fun buildBadPlugins(pluginsDirectory: Path) {
        Files.createDirectories(pluginsDirectory)
        buildJar(
            pluginsDirectory,
            "it-bad-ctor-1.0.0.jar",
            metadata("it-bad-ctor", "it.bad.PluginBadCtor", emptyList()),
            mapOf("it.bad.PluginBadCtor" to BAD_CTOR),
        )
        buildJar(
            pluginsDirectory,
            "it-bad-start-1.0.0.jar",
            metadata("it-bad-start", "it.bad.PluginBadStart", emptyList()),
            mapOf("it.bad.PluginBadStart" to BAD_START),
        )
        buildJar(
            pluginsDirectory,
            "it-bad-stop-1.0.0.jar",
            metadata("it-bad-stop", "it.bad.PluginBadStop", emptyList()),
            mapOf("it.bad.PluginBadStop" to BAD_STOP),
        )
    }

    fun buildBadDependentJar(pluginsDirectory: Path): Path {
        Files.createDirectories(pluginsDirectory)
        val target = pluginsDirectory.resolve("it-bad-dependent-1.0.0.jar")
        buildJar(
            pluginsDirectory,
            target.fileName.toString(),
            metadata(
                "it-bad-dependent",
                "it.bad.PluginBadDependent",
                listOf("it-bad-start"),
            ),
            mapOf("it.bad.PluginBadDependent" to BAD_DEPENDENT),
        )
        return target
    }

    fun buildSlashJar(pluginsDirectory: Path) {
        Files.createDirectories(pluginsDirectory)
        buildJar(
            pluginsDirectory,
            "it-slash-1.0.0.jar",
            metadata(
                id = "it-slash",
                entrypoint = "it.slash.PluginSlash",
                dependencies = emptyList(),
                extra = ""","web":{"basePath":"/","publicPaths":["/public"]}""",
            ),
            mapOf("it.slash.PluginSlash" to SLASH_ENTRY),
        )
    }

    private fun metadata(
        id: String,
        entrypoint: String,
        dependencies: List<String>,
        unloadable: Boolean = true,
        extra: String = "",
    ): String {
        val deps = dependencies.joinToString(",") { """{"id":"$it","version":">=1.0.0"}""" }
        return """{"schemaVersion":1,"id":"$id","name":"$id","version":"1.0.0","requires":">=0.1.0","unloadable":$unloadable,"entrypoint":"$entrypoint","dependencies":[$deps]$extra}"""
    }

    private fun buildJar(
        outputDirectory: Path,
        fileName: String,
        pluginJson: String,
        sources: Map<String, String>,
        classpathJars: List<Path> = emptyList(),
    ) {
        val work = Files.createTempDirectory("yuuka-test-plugin-")
        try {
            val sourceRoot = work.resolve("src")
            val classesRoot = work.resolve("classes")
            Files.createDirectories(classesRoot)
            val sourceFiles = sources.map { (className, source) ->
                val file = sourceRoot.resolve(className.replace('.', '/') + ".java")
                Files.createDirectories(file.parent)
                Files.writeString(file, source, StandardCharsets.UTF_8)
                file
            }
            val compiler = ToolProvider.getSystemJavaCompiler()
                ?: error("Integration tests require a JDK compiler")
            val arguments = listOf(
                "-classpath",
                (listOf(System.getProperty("java.class.path")) + classpathJars.map { it.toString() })
                    .joinToString(File.pathSeparator),
                "-d",
                classesRoot.toString(),
            )
            val diagnostics = StringWriter()
            val fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)
            val compiled = fileManager.use { manager ->
                compiler.getTask(
                    diagnostics,
                    manager,
                    null,
                    arguments,
                    null,
                    manager.getJavaFileObjectsFromPaths(sourceFiles),
                ).apply { setLocale(java.util.Locale.ROOT) }.call()
            }
            if (!compiled) {
                error("Failed to compile test plugin sources: $diagnostics")
            }
            JarOutputStream(Files.newOutputStream(outputDirectory.resolve(fileName))).use { jar ->
                jar.putNextEntry(JarEntry("plugin.json"))
                jar.write(pluginJson.toByteArray(StandardCharsets.UTF_8))
                jar.closeEntry()
                val classFiles = Files.walk(classesRoot).use { paths ->
                    paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                        .sorted()
                        .toList()
                }
                val relativeNames = classFiles.map {
                    classesRoot.relativize(it).toString().replace('\\', '/')
                }
                // 目录条目是 Spring 组件扫描用 classpath 资源定位包所必需的.
                val directories = sortedSetOf<String>()
                for (relative in relativeNames) {
                    val segments = relative.split('/').dropLast(1)
                    for (index in segments.indices) {
                        directories += segments.subList(0, index + 1).joinToString("/") + "/"
                    }
                }
                for (directory in directories) {
                    jar.putNextEntry(JarEntry(directory))
                    jar.closeEntry()
                }
                for ((index, classFile) in classFiles.withIndex()) {
                    jar.putNextEntry(JarEntry(relativeNames[index]))
                    Files.copy(classFile, jar)
                    jar.closeEntry()
                }
            }
        } finally {
            if (Files.exists(work)) {
                Files.walk(work).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
                }
            }
        }
    }

    private val PLUGIN_A =
        """
        package it.a;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginA extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginA.class);
            public PluginA(PluginWrapper wrapper) { super(wrapper); }
            public static long now() { return System.currentTimeMillis(); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT A STARTED"); }
            @Override protected void onStop() { LOG.info("IT A STOPPING"); }
        }
        """.trimIndent()

    private val PLUGIN_B_BEAN =
        """
        package it.b;
        import org.springframework.stereotype.Component;
        @Component
        public class TimestampBean {
            public String timestampMessage() { return "B: " + it.a.PluginA.now(); }
        }
        """.trimIndent()

    private val PLUGIN_B_ENTRY =
        """
        package it.b;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginB extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginB.class);
            public PluginB(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT B STARTED"); }
            @Override protected void onStop() { LOG.info("IT B STOPPING"); }
        }
        """.trimIndent()

    private val PLUGIN_C_BEAN =
        """
        package it.c;
        import org.springframework.stereotype.Component;
        @Component
        public class TimestampBean {
            public String timestampMessage() { return "C: " + it.a.PluginA.now(); }
        }
        """.trimIndent()

    private val PLUGIN_C_ENTRY =
        """
        package it.c;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginC extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginC.class);
            public PluginC(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT C STARTED"); }
            @Override protected void onStop() { LOG.info("IT C STOPPING"); }
        }
        """.trimIndent()

    private val PLUGIN_D_BEAN =
        """
        package it.d;
        import org.slf4j.*;
        import org.springframework.beans.factory.InitializingBean;
        import org.springframework.stereotype.Component;
        @Component
        public class StartupReporter implements InitializingBean {
            private static final Logger LOG = LoggerFactory.getLogger(StartupReporter.class);
            private final it.b.TimestampBean b;
            private final it.c.TimestampBean c;
            public StartupReporter(it.b.TimestampBean b, it.c.TimestampBean c) { this.b = b; this.c = c; }
            @Override public void afterPropertiesSet() {
                LOG.info("IT D: {}", b.timestampMessage());
                LOG.info("IT D: {}", c.timestampMessage());
            }
        }
        """.trimIndent()

    private val PLUGIN_D_ENTRY =
        """
        package it.d;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginD extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginD.class);
            public PluginD(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT D STARTED"); }
            @Override protected void onStop() { LOG.info("IT D STOPPING"); }
        }
        """.trimIndent()

    private val PLUGIN_E_CONFIG =
        """
        package it.e;
        import java.util.*;
        public record EConfig(String workerName, Boolean enabled, List<String> tags) {
            public EConfig {
                if (workerName == null) workerName = "it-e-leaked-worker";
                if (enabled == null) enabled = true;
                if (tags == null) tags = List.of();
            }
        }
        """.trimIndent()

    private val PLUGIN_E_ENTRY =
        """
        package it.e;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        import org.springframework.http.MediaType;
        import org.springframework.web.servlet.function.*;
        public final class PluginE extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginE.class);
            public PluginE(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) {
                String worker = "it-e-leaked-worker";
                if (context.getConfig() != null && context.getConfig().current() instanceof EConfig c) {
                    worker = c.workerName();
                }
                LOG.info("IT E STARTED worker={}", worker);
                final String workerName = worker;
                Thread thread = new Thread(() -> {
                    while (!Thread.currentThread().isInterrupted()) {
                        try { Thread.sleep(60000L); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    }
                }, workerName);
                thread.setDaemon(true);
                thread.start();
                RouterFunction<ServerResponse> routes = RouterFunctions.route()
                    .GET("/public", request -> ServerResponse.ok().contentType(MediaType.TEXT_PLAIN).body("it-public"))
                    .GET("/private", request -> ServerResponse.ok().contentType(MediaType.TEXT_PLAIN).body("it-private"))
                    .build();
                context.getWeb().register(routes);
            }
            @Override protected void onStop() { LOG.info("IT E STOPPING with intentional leak"); }
        }
        """.trimIndent()

    private val PLUGIN_LATE =
        """
        package it.late;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginLate extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginLate.class);
            public PluginLate(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT LATE STARTED"); }
        }
        """.trimIndent()

    private val ADAPTER_ENTRY =
        """
        package it.adapter;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginAdapter extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginAdapter.class);
            public PluginAdapter(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT ADAPTER PLUGIN STARTED"); }
            @Override protected void onStop() { LOG.info("IT ADAPTER PLUGIN STOPPING"); }
        }
        """.trimIndent()

    private val ADAPTER_CONFIG =
        """
        package it.adapter;
        import io.github.motomeri.yuukabot.api.adapter.*;
        import io.github.motomeri.yuukabot.api.bot.*;
        import io.github.motomeri.yuukabot.api.data.NamespacedIdentifier;
        import io.github.motomeri.yuukabot.api.message.*;
        import org.springframework.context.annotation.*;
        import java.lang.reflect.*;
        import java.util.*;
        @Configuration
        public class AdapterConfig {
            @Bean
            public AdapterProvider testAdapterProvider() { return () -> createAdapter(); }
            private static BotAdapter createAdapter() {
                return (BotAdapter) Proxy.newProxyInstance(
                    BotAdapter.class.getClassLoader(),
                    new Class<?>[]{BotAdapter.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if (method.getDeclaringClass() == Object.class) {
                            if (name.equals("toString")) return "TestAdapterProxy";
                            if (name.equals("hashCode")) return System.identityHashCode(proxy);
                            if (name.equals("equals")) return proxy == args[0];
                        }
                        if (name.equals("getPlatform")) return "test";
                        if (name.equals("getCapabilities")) {
                            return new AdapterCapabilities(Collections.emptySet(), true, null, false);
                        }
                        if (name.startsWith("start")) {
                            AdapterHost host = (AdapterHost) args[0];
                            Object botId = new NamespacedIdentifier("test", "2001");
                            for (Method candidate : AdapterHost.class.getMethods()) {
                                if (candidate.getName().startsWith("registerBot")) {
                                    candidate.invoke(host, botId, "Adapter IT Bot");
                                    break;
                                }
                            }
                            return null;
                        }
                        if (name.startsWith("checkSend")) {
                            Class<?> allowed = Class.forName(
                                "io.github.motomeri.yuukabot.api.bot.SendCheck${'$'}Allowed");
                            return allowed.getField("INSTANCE").get(null);
                        }
                        if (name.startsWith("send")) {
                            java.lang.reflect.Constructor<?> ctor =
                                SendResult.Sent.class.getDeclaredConstructors()[0];
                            ctor.setAccessible(true);
                            return ctor.newInstance(new Object[]{null});
                        }
                        if (name.equals("close")) return null;
                        return null;
                    });
            }
        }
        """.trimIndent()

    private val BAD_CTOR =
        """
        package it.bad;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        public final class PluginBadCtor extends AbstractYuukaPlugin {
            public PluginBadCtor(PluginWrapper wrapper) {
                super(wrapper);
                throw new IllegalStateException("constructor boom");
            }
            @Override protected void onStart(PluginRuntimeContext context) {}
        }
        """.trimIndent()

    private val BAD_START =
        """
        package it.bad;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        public final class PluginBadStart extends AbstractYuukaPlugin {
            public PluginBadStart(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) {
                throw new AssertionError("onStart boom");
            }
        }
        """.trimIndent()

    private val BAD_STOP =
        """
        package it.bad;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.slf4j.*;
        public final class PluginBadStop extends AbstractYuukaPlugin {
            private static final Logger LOG = LoggerFactory.getLogger(PluginBadStop.class);
            public PluginBadStop(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) { LOG.info("IT BAD STOP PLUGIN STARTED"); }
            @Override protected void onStop() {
                LOG.info("IT BAD STOP HOOK CALLED");
                throw new AssertionError("onStop boom");
            }
        }
        """.trimIndent()

    private val BAD_DEPENDENT =
        """
        package it.bad;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        public final class PluginBadDependent extends AbstractYuukaPlugin {
            public PluginBadDependent(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) {}
        }
        """.trimIndent()

    private val SLASH_ENTRY =
        """
        package it.slash;
        import io.github.motomeri.yuukabot.sdk.plugin.*;
        import org.pf4j.PluginWrapper;
        import org.springframework.web.servlet.function.*;
        public final class PluginSlash extends AbstractYuukaPlugin {
            public PluginSlash(PluginWrapper wrapper) { super(wrapper); }
            @Override protected void onStart(PluginRuntimeContext context) {
                RouterFunction<ServerResponse> routes = RouterFunctions.route()
                    .GET("/public", request -> ServerResponse.ok().body("public-ok"))
                    .GET("/public/", request -> ServerResponse.ok().body("slash-ok"))
                    .GET("/greet/{name}", request -> ServerResponse.ok().body(request.pathVariable("name")))
                    .build();
                context.getWeb().register(routes);
            }
        }
        """.trimIndent()
}
