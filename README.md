# YuukaBot

一个基于 Kotlin 与 Spring 的插件化 Bot 核心系统，插件系统将在后续阶段按架构基线实现。

## 当前实现

当前阶段已落地架构基线中的日志与 Bot 模块，并完成面向插件/适配器接入的边界加固。构建为多模块宿主工程：

| 模块 | 职责 |
|------|------|
| `yuuka-bot-api` | 命名空间标识、强类型 ID、可扩展消息模型与内置消息段、事件总线契约、Bot/适配器 SPI 与 `BotBus` |
| `yuuka-bot-core` | 同步类型化事件总线、内置消息段解析、Bot 注册与连接生命周期、入口去重、会话成员观察、按会话串行消息管线、出站分流、`BotBus` 实现、受信连接工厂、宿主路径解析与 Spring 生命周期 |
| `yuuka-bot-host` | `YuukaBotApplication` 入口、非 Web 空转保活、Logback 滚动日志配置、启动与关闭进程级测试 |

本次范围**不包含**插件系统、网络端点、控制面板以及任何真实适配器或插件。`AdapterHost` 的宿主侧实现保留在 `core` 内部；core 级受信连接接口供未来插件管理器装配，业务插件仍只依赖 api。

## 适配器接入边界

`core.bot` 提供窄接口供未来的宿主插件管理器与真实适配器衔接，不把注册表、管线或适配器引用暴露给业务插件：

- `AdapterOwner`：由宿主在验证插件元数据与加载结果后创建的可信插件身份，不是插件可自报的字符串参数。
- `BotConnectionFactory.open(owner, adapter)`：绑定共享注册表与生产入站管线，创建唯一连接身份；Spring 宿主注册该工厂 Bean。
- `BotConnection`：继承 `AdapterHost` 并增加幂等 `close()`。插件管理器持有连接句柄，适配器 `start` 只得到 `AdapterHost` 视图。
- `BotRegistry.releasePlugin`（core 内部）：插件卸载时关闭仍然活动的连接并释放其 BotId 租约。

连接关闭会原子移除该连接的全部 Bot 绑定并为原先在线 Bot 发布离线事件；同一 `adapterPluginId` 的新连接可立即接管相同 `BotId`，其它插件在租约释放前仍不能抢占。旧连接保持终止状态，不能重新注册或发布。`yuuka-bot-host` 的参考适配器测试只使用公共契约与上述稳定边界验证注册、入站、出站、关闭和接管。

## Bot 数据流语义

- 入站顺序为：来源连接所有权检查 → 入口校验 → 原子去重 → 有界会话队列 → 刷新成员观察 → 同步事件分发。
- 重复事件在占用等待队列前丢弃；关闭导致入队失败或溢出淘汰最旧等待项时，会精确撤销对应去重登记，使后续合法重试不被误判为重复。
- 同一会话由单个虚拟工作线程按 FIFO 串行处理，不同会话并行；等待队列默认容量 256，溢出丢弃最旧等待项并告警。
- 出站 `SendCheck.Denied` 保留适配器给出的具体 `reason`；预检抛异常时返回 `Failed(PLATFORM_ERROR, cause=异常)`。随机路由会忽略预检故障候选，存在健康候选时继续发送；不重试、不跨候选回退。
- 监听器或队列处理器只隔离普通 `Exception`；`Error` 交给线程未捕获异常处理，`InterruptedException` 恢复中断标志并结束当前分发/工作循环。
- `Message` 构造时复制消息段列表并包装为运行时不可修改视图，外部修改原列表不会影响已创建消息。

## 技术栈

| 组件        | 版本   |
|-------------|--------|
| Java        | 25     |
| Kotlin      | 2.4.21 |
| Gradle      | 9.9.3  |
| Spring Boot | 4.2.0  |
| Jackson     | 3.1.8  |
| Logback     | 由 Spring Boot 管理 |

没有新增架构基线之外的外部库，也不携带数据库驱动、Web 容器或模板引擎。

## 构建与测试

Windows:

```powershell
.\gradlew.bat clean test
```

Linux:

```bash
./gradlew clean test
```

构建可执行宿主 JAR:

```powershell
.\gradlew.bat :yuuka-bot-host:bootJar
```

产物位于 `yuuka-bot-host/build/libs/`。宿主以非 Web 方式启动，没有适配器时保持空转并等待容器关闭；收到正常关闭信号时停止接收新消息，在有界时间内排空管线并停止清理任务。

测试除单元/集成用例外，还包括：

- 受信连接工厂的参考适配器端到端测试；
- 独立子进程启动真实 Spring 上下文后正常 `close`，断言退出码 0、排空与停止日志落盘；
- 临时目录中的小阈值 Logback 配置，验证按天/大小归档、保留期与总量上限清理。

## 持续集成

宿主仓的 `.github/workflows/ci.yml` 配置 GitHub Actions，在 `windows-latest` 与 `ubuntu-latest` 两个平台使用 Temurin JDK 25 执行 `clean test bootJar`，并上传 JUnit 测试报告与 HTML 报告。当前本地验收环境为 Windows；Linux 由同一构建配置和 CI 工作流覆盖。

## 运行目录与日志

`YUUKA_HOME` 按以下顺序解析，命中即止：

1. JVM 系统属性 `-Dyuuka.home=...`
2. 环境变量 `YUUKA_HOME`
3. 进程工作目录

日志默认写入 `$YUUKA_HOME/logs/yuuka-bot.log`，也可用系统属性 `-Dyuuka.paths.logs=...`（或环境变量 `YUUKA_PATHS_LOGS`）覆盖。相对路径以 `YUUKA_HOME` 为基准。目录在 Logback 初始化前创建，日志同时输出到控制台。

文件默认单文件上限 20 MB，按天与大小滚动为 `yuuka-bot.yyyy-MM-dd.N.log.gz`，保留 30 天且归档总量不超过 1 GB。默认级别为 INFO，可用 `logging.level.root`（例如在 `application.yaml` 或命令行）调整。日志格式包含 `pluginId` MDC，宿主自身日志显示 `pluginId=host`；当前没有插件系统，因此没有插件作用域调用。

示例（在运行目录执行）:

```powershell
java -Dyuuka.home="$PWD\runtime" -jar "yuuka-bot-host\build\libs\yuuka-bot-host-0.1.0-SNAPSHOT.jar"
```

宿主入口不读取完整的 `config/yuuka-bot.json`，也不提供配置文件管理。
