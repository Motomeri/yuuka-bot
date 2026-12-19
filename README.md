# YuukaBot

一个基于 Kotlin 与 Spring 的插件化 Bot 核心系统，插件系统将在后续阶段按架构基线实现。

## 当前实现

当前阶段已落地架构基线中的日志与 Bot 模块，构建为多模块宿主工程：

| 模块 | 职责 |
|------|------|
| `yuuka-bot-api` | 命名空间标识、强类型 ID、可扩展消息模型与内置消息段、事件总线契约、Bot/适配器 SPI 与 `BotBus` |
| `yuuka-bot-core` | 同步类型化事件总线、内置消息段解析、Bot 注册与连接生命周期、去重、会话成员观察、按会话串行消息管线、出站分流、`BotBus` 实现、宿主路径解析与 Spring 生命周期 |
| `yuuka-bot-host` | `YuukaBotApplication` 入口、非 Web 空转保活、Logback 滚动日志配置与启动集成测试 |

本次范围**不包含**插件系统、网络端点、控制面板以及任何真实适配器或插件。`AdapterHost` 的宿主侧实现保留在 `core` 内部，供测试与后续插件系统装配，不作为公共接入服务暴露。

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
