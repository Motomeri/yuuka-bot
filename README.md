# YuukaBot

一个基于 Kotlin 2.4、Java 25、Spring Boot 4.2 与 PF4J 3.16 的插件化 Bot 运行时。当前已落地插件系统、插件间依赖与 Spring 子容器、配置快照与热重载、泄漏告警，以及除控制面板页面外的完整管理网络端点。**不包含控制面板、任何真实适配器或数据库插件。**

## 模块

| 模块 | 职责 |
|------|------|
| `yuuka-bot-api` | 命名空间标识、消息与事件契约、Bot/适配器 SPI、`BotBus`；插件配置与健康契约；管理 DTO |
| `yuuka-bot-sdk` | `AbstractYuukaPlugin`、`PluginBridge`、`PluginRuntimeContext`、`PluginScheduler`、`ConfigView`、`PluginWebRoutes` 等插件开发契约；不依赖 core/host |
| `yuuka-bot-core` | 插件元数据与依赖图、PF4J 管理器、类加载器、多 parent Spring 门面、子容器桥接、生命周期协调器、配置系统、泄漏检测与全部 Web 业务实现 |
| `yuuka-bot-host` | Boot 启动入口、`application.yaml`、Logback 滚动日志与依赖装配 |

架构与契约以工作区 [架构文档](../docs/ARCHITECTURE.md) 为准。没有引入基线之外的第三方库：PF4J、Spring WebMVC、Jackson Kotlin 模块均由版本目录与 Boot BOM 管理。

## 插件系统

- 扫描 `$YUUKA_HOME/plugins/*.jar`，直接读取 JAR 根 `plugin.json`，严格校验未知字段、ID、语义版本、宿主/依赖版本约束、重复 ID、循环依赖与必需依赖递归拒绝。
- 支持菱形依赖、必需与可选依赖；可选依赖缺失或版本不满足时视为不可用，不阻塞加载。启动顺序为宿主补充后的拓扑序。
- `YuukaPluginClassLoader` 拒绝 `core.*` / `host.*` / `org.springframework.boot.*`，共享契约、Kotlin、Spring、Jackson、PF4J 与 Slf4j 白名单严格父优先。
- 每插件一个 `AnnotationConfigApplicationContext`，parent 为只读 `MultiParentApplicationContext`：直接依赖声明顺序优先于宿主，支持按类型/名称、`@Qualifier`、`ObjectProvider` 与传递依赖 Bean 可见性。
- 生命周期全部由 `PluginLifecycleCoordinator` 单写者串行执行：启动自动加载全部合法插件；`load` 递归加载必需依赖；`unload` 逆拓扑卸载必需/可选依赖方子树；`reload` 重读 JAR、重建类加载器与子容器；不可卸载插件及其依赖方被拒绝。
- 插件作用域服务：事件总线（全局与私有配置事件隔离）、调度器（命名虚拟线程、同键串行、周期任务）、函数式 Web 路由（统一前缀、TCCL、在途计数、公开白名单）、SPI 收集与 Codec 动态注册。
- 配置：类型化快照严格绑定、JSON 原文只读视图、深冻结、JSON Pointer diff、全有或全无的全量重载、仅向变化插件私有广播；配置写回使用临时文件 + 原子移动。
- 卸载后 +5s / +30s 检查弱引用类加载器、调度器终止状态与 TCCL 指向旧加载器的平台线程；发现可归因残留时写 `PLUGIN LEAK WARNING` 并追加到 `PluginView.leakWarnings`。

## 网络端点

所有端点位于 `server.address:server.port`：

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/v1/health` | 公开 | 只返回 `status`、`version`、`uptimeSeconds` |
| GET | `/api/v1/plugins`、`/{id}` | Bearer 或会话 | 读取不可变 `PluginView` 快照 |
| POST | `/api/v1/plugins/rescan` | Bearer 或会话 | 只发现/校验，不自动加载 |
| POST | `/api/v1/plugins/{id}/load`、`/unload`、`/reload` | Bearer 或会话 | 插件生命周期操作 |
| POST | `/api/v1/plugins/unload`、`/reload` | Bearer 或会话 | 全量可卸载插件批量操作 |
| PUT | `/api/v1/config/plugins/{id}` | Bearer 或会话 | 校验并原子写入，不广播 |
| POST | `/api/v1/config/reload` | Bearer 或会话 | 全量重载配置 |
| POST | `/api/v1/shutdown` | Bearer 或会话 | 返回 202 后异步优雅关闭 |
| POST | `/console/login`、`/console/logout` | 登录提交公开 | 内存会话与 CSRF Cookie，供管理 API / 插件路由使用 |
| ANY | `/plugin-web/{pluginId}{web.basePath}/**` | 会话或 Bearer，`publicPaths` 除外 | 插件独立函数式路由 |

- **不包含** `/console/**` 控制面板页面、Thymeleaf 模板、声明式/iframe 面板渲染，也不存在 `enable`/`disable` 独立端点。
- Bearer 比较为 SHA-256 摘要的常量时间比较；密钥不进入日志或响应。未配置密钥且仅监听回环地址时生成临时密钥并只在标准输出打印一次；监听非回环地址且无显式密钥时拒绝启动。
- 会话 Cookie 为 `HttpOnly`、`SameSite=Lax`，空闲 30 分钟过期；`XSRF-TOKEN` 可读 Cookie 与 `X-CSRF-Token` 请求头匹配后，会话写请求才被接受；Bearer 免 CSRF。
- 认证失败按来源 IP 每 60 秒最多 5 次，后续请求返回 `429 AUTH_RATE_LIMITED`；错误统一使用 RFC 9457 `ProblemDetail` 与稳定 `code`。

## 运行

`YUUKA_HOME` 解析顺序：`-Dyuuka.home` → `YUUKA_HOME` → 进程工作目录。默认目录为 `config/`、`plugins/`、`data/`、`logs/`；可用 `yuuka.paths.plugins` / `YUUKA_PATHS_PLUGINS` 等系统属性或环境变量覆盖，配置文件内的 `plugins.directory` 相对 `YUUKA_HOME`。

`config/yuuka-bot.json` 支持 `server.address/port`、`auth.tokenEnv/token`、`plugins.directory`、`console.enabled`、`logging.level`。管理令牌推荐放在 `YUUKA_AUTH_TOKEN` 环境变量中。

在宿主目录执行:

```powershell
.\gradlew.bat :yuuka-bot-api:publishToMavenLocal :yuuka-bot-sdk:publishToMavenLocal
.\gradlew.bat :yuuka-bot-host:bootJar
$env:YUUKA_AUTH_TOKEN = '<管理密钥>'
java -Dyuuka.home="D:\path\to\runtime" -jar .\yuuka-bot-host\build\libs\yuuka-bot-host-0.1.0-SNAPSHOT.jar
```

Linux 使用 `./gradlew` 与 POSIX 路径。宿主是 Servlet 应用，没有适配器或插件时仍由 Web 服务器维持运行，直到收到管理关闭请求或进程信号。

## 示例插件

示例位于独立仓库 [plugins/example-plugins](../plugins/example-plugins/README.md)，是 Gradle 多项目:

- `example-a`（子项目 `plugin-a`）：静态 `TimestampProvider.currentTimestamp()`，`unloadable: false`。
- `example-b` / `example-c`：各自 Bean 调用 A，分别返回 `B: <timestamp>` 与 `C: <timestamp>`。
- `example-d`：构造注入 B/C 的 Bean，容器初始化时输出两行 `D received: ...`。
- `example-e`：无依赖、可热重载，故意保留守护线程与其旧类加载器，验证 +5s/+30s 泄漏告警；同时演示类型化配置与公开/受保护插件路由。

示例先发布宿主契约再在插件仓构建:

```powershell
cd ..\plugins\example-plugins
.\gradlew.bat clean build --console=plain
```

产物为 `plugin-*/build/libs/plugin-*-1.0.0.jar`。它们只含自身类、目录条目与 JAR 根 `plugin.json`，没有打包任何宿主库。将目标 JAR 原样复制到运行目录 `plugins/` 即会在下次启动时自动加载。

## 构建与测试

```powershell
.\gradlew.bat clean test bootJar --console=plain
```

测试覆盖契约、元数据校验/拒绝、依赖图与拓扑、可选依赖、循环与重复 ID、配置深冻结/diff/全有或全无、作用域事件总线、调度器、多 parent Spring 注入、泄漏检测、完整 HTTP 认证/CSRF、配置、批量操作、重扫加载及真实插件 JAR 的端到端热重载。测试临时文件强制落在各模块 `build/tmp`，运行目录默认在 `build/test-home`。

Linux 使用 `bash ./gradlew clean test bootJar --console=plain`。`.github/workflows/ci.yml` 在 `windows-latest` 与 `ubuntu-latest` 上用 Temurin JDK 25 执行同一构建与测试。
