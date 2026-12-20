# YuukaBot

基于 Kotlin 2.4、Java 25、Spring Boot 4.2、Spring Framework 7、PF4J 3.16 与 Jackson 3 的插件化 Bot 运行时。当前分支落地 **v2 适配器/Bot 契约**：长期平台桥 + 动态逐 Bot 挂接、逐 Bot 串行读模型、订阅级事件去重、显式/自动路由分离、带票据的幂等动作，以及宿主管理的 WebSocket 入站设施。旧 `BotAdapter` / `AdapterHost` / `AdapterProvider` / `BotBus` SPI 已退役，不提供并行兼容层。

## 模块

| 模块 | 职责 |
|------|------|
| `yuuka-bot-api` | 命名空间标识、消息模型、v2 `PlatformAdapter` / `AdapterRuntime` / `BotAttachment` SPI、`BotCatalog`、`BotViewQuery`、`BotOperations`、`BotRouting`、动作票据/结果语义、全部公共事件与 `EventDeduplication`、受管入站 API |
| `yuuka-bot-sdk` | `AbstractYuukaPlugin`、`PluginRuntimeContext`（提供目录/读模型/动作/路由与调度器）、`PluginBridge`、`ConfigView`、`PluginWebRoutes` 等；不依赖 core/host |
| `yuuka-bot-core` | 插件运行时、v2 `BotSystem`（围栏/目录/读模型/串行 lane/幂等账本/路由）、受管入站 `ManagedIngressService`、事件分发去重门、配置、插件 Spring 桥接、管理 Web |
| `yuuka-bot-host` | Boot 入口、配置与 Logback；不含真实业务插件或数据库插件 |

架构与契约以工作区 [ARCHITECTURE.md](../docs/ARCHITECTURE.md) 与 [DESIGN_mock-chat.md](../docs/DESIGN_mock-chat.md) 为准。

## v2 关键语义

- 适配器实现 `PlatformAdapter`，通过 `PlatformAdapterProvider` 暴露；`start(runtime)` 注册长期桥，运行期收到每个 Bot 的鉴权连接后调用 `runtime.attachBot(spec, actions)`。连接 ID 由宿主生成，同 Bot 新挂接立即围栏旧连接。
- `BotAttachment`：`installSnapshot` / `submit` / `activate` / `detach` 与 `forceResyncBot` 的视图清理共用每 Bot 一条串行 lane。`submit` 返回 `Accepted` 表示校验、视图推进与同步分发尝试已完成；`AcceptedDuplicate`、`SequenceGap`、`ResyncRequired`、`StaleConnection`、`InvalidObservation(reason)`、`Busy/InProgress` 有独立语义。
- `BotCatalog`：一个 Bot 一条当前记录，状态 `SYNCING → ACTIVE` 仅由宿主接受 `activate` 推进；`BotOperations.bot(botId)` 仅返回当前 `ACTIVE` 项。`BotRouting.sendAuto` 是唯一不指定 Bot 的发送入口，失败不回退、不重抽。
- `EventBus.subscribe(type, priority, deduplication, listener)`：默认 `DISTINCT_LOGICAL_EVENT`，按 `(platform, installationEpoch, logicalEventId)` 在**每个订阅**各自原子去重；`ALL_OBSERVATIONS` 收到每个已接受 Bot 副本。每个 Bot 副本始终完成入站校验、读模型更新与 ACK。
- 动作：`BotHandle` 调用 `send/recall/uploadImage/group/friend/retry/resolve`；新意图由宿主签发 `ActionTicket`，同一 ticket 绑定宿主实例、Bot、安装代次、流、commandId 与请求摘要。连接层失效不会把 `OutcomeUnknown` 覆盖为确定失败。
- 受管入站：`AdapterRuntime.ingress.listen(IngressConfig, handler)`；默认 `127.0.0.1:27182/mock-bridge/v1`，非回环需要显式 `allowNonLoopback=true`，绑定失败同步抛 `IngressBindingException`，桥停止/卸载/宿主关闭回收监听与连接。

## 宿主管理端点

所有 `/api/v1/**` 需要 Bearer 管理密钥或控制台会话（`GET /api/v1/health` 公开）：

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/health` | 公开存活响应 |
| GET | `/api/v1/bots` | 当前连接目录只读快照 `BotCatalogEntry` |
| GET | `/api/v1/bots/{botId}` | 单个目录条目 |
| GET | `/api/v1/bots/{botId}/view` | 宿主物化 `BotView` 只读诊断 |
| POST | `/api/v1/bots/{botId}/force-resync` | `{"reason":"..."}`；记录审计、围栏旧连接、放弃逐条续传 |
| GET | `/api/v1/bots/audit` | `forceResyncBot` 审计记录 |
| POST | `/api/v1/adapters/{pluginId}/restart` | 保留宿主视图/水位重建长期平台桥 |
| GET | `/api/v1/plugins`、`/{id}` | 插件视图/健康与失败原因 |
| POST | `/api/v1/plugins/{id}/load`、`/unload`、`/reload`、`/rescan` | 插件生命周期；含 `PlatformAdapterProvider` 且 `unloadable=true` 的插件会被拒绝 |
| PUT/GET | `/api/v1/config/...`、`/api/v1/shutdown` | 原有配置与优雅关闭端点 |

管理鉴权、Cookie/CSRF、RFC 9457 错误、安全头与路径默认拒绝保持原有实现。

## 运行与构建

`YUUKA_HOME` 解析顺序：`-Dyuuka.home` → `YUUKA_HOME` → 工作目录；默认 `config/`、`plugins/`、`data/`、`logs/`。配置在 `config/yuuka-bot.json`，推荐 `YUUKA_AUTH_TOKEN` 环境变量提供管理密钥。

```powershell
.\gradlew.bat clean test bootJar --console=plain
# 独立适配器插件依赖发布到 Maven Local:
.\gradlew.bat :yuuka-bot-api:publishToMavenLocal :yuuka-bot-sdk:publishToMavenLocal
```

启动示例：

```powershell
$env:YUUKA_AUTH_TOKEN = '<管理密钥>'
$env:MOCK_ADAPTER_BRIDGE_SECRET = '<桥密钥，与 mock-chat 一致>'
java -Dyuuka.home="D:\path\to\runtime" -jar .\yuuka-bot-host\build\libs\yuuka-bot-host-0.1.0-SNAPSHOT.jar
```

将 `mock-adapter` 的薄 JAR 放入 `$YUUKA_HOME/plugins/`；它只包含自身类与 `plugin.json`，宿主提供 Kotlin/Spring/Jackson/PF4J/API/SDK。`BotOnlineEvent` / `BotOfflineEvent` / `BotStateResynchronizedEvent` 由宿主生命周期在对应 `activate`/失效/快照路径发布。适配器桥运行期健康由受管监听状态监测，异常时围栏当前挂接但保留未撤销读模型供 `restart` 续传。

测试覆盖包括原有插件系统/配置/安全端点，以及新的 `BotSystemTest`（v2 围栏、可见性、订阅去重、显式/自动路由、未知结果重提、句柄/票据绑定、强制重同步与快照重建）。
