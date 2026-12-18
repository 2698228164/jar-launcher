# Jar 启动工具

本地 jar 服务管理工具。上传网关等可执行 jar 后，可在浏览器中启动、停止、重启服务并查看实时日志。界面采用 Material Design 3 风格，支持深浅模式。

零依赖实现：单个 Java 源文件，基于 JDK 内置 HTTP 服务，无需构建工具和第三方库。

## 环境要求

- JDK 17 或更高版本（`java -version` 确认）。工具自身用当前 Java 运行；启动服务时使用的 JDK 按「服务指定 > 全局指定 > `JAVA_HOME` > `PATH`」顺序解析，可在设置页或单个服务的启动参数中手动指定，填 JDK 根目录或 `java` 可执行文件完整路径均可
- 被启动的 jar 需为可执行 jar（`MANIFEST.MF` 含 `Main-Class`），Spring Boot 打包的 jar 满足该条件

## 启动

双击启动脚本即可：Windows 用 `start.bat`，macOS 用 `start.command`（首次运行如被系统拦截，右键选择「打开」），Linux 用 `start.sh`。脚本自动从 `JAVA_HOME` 或 `PATH` 查找 Java。

也可以命令行启动：

```bash
java JarLauncher.java
```

启动后自动打开浏览器；未自动打开时手动访问 http://localhost:17890 。

可选参数：

```bash
java JarLauncher.java --port 17890 --data-dir ./jar-launcher-data
```

- `--port`：工具自身的监听端口，默认 17890
- `--data-dir`：数据目录，默认当前目录下的 `jar-launcher-data`

退出工具使用 Ctrl+C，退出时自动停止所有子服务。

## 功能

- **上传 jar**：拖拽或点击选择，流式写入磁盘，大文件不占用内存；上传时校验 `Main-Class`
- **服务管理**：启动、停止、重启、删除；停止时终止整个进程树
- **JDK 路径**：设置页可填全局 JDK 路径并检测，界面显示实际使用的 `java` 路径、来源与版本；单个服务可单独指定，留空则用全局设置。路径无效时保存与启动前都会报错，不会等到进程启动失败
- **启动参数**：服务名称、端口、Spring Profile、JVM 参数、应用参数、JDK 路径，逐个服务独立配置
  - 端口以 `--server.port` 传入，Profile 以 `--spring.profiles.active` 传入，端口填 0 或 Profile 留空则不传
  - 应用参数追加在 jar 之后，可用于指定外部配置文件，如 `--spring.config.location=file:./application.yml`
- **状态监控**：运行状态、PID、运行时长、退出码；启动时预检端口占用，端口可连通后标记为运行中
- **实时日志**：子进程标准输出与错误输出合并采集，页面每秒增量拉取；支持暂停滚动与导出
- **配置持久化**：全局 JDK 路径与服务列表、参数保存在数据目录的 `config.json`，工具重启后自动恢复（运行状态不恢复）；旧版纯数组格式的 `config.json` 可直接读取

## 数据目录

```
jar-launcher-data/
├── config.json   服务配置
├── jars/         上传的 jar 文件
├── logs/         每个服务的日志文件（按服务 ID 命名，追加写入）
└── work/         每个服务的工作目录
```

服务进程的工作目录为 `work/<服务ID>/`，相对路径的配置文件请放在该目录下，或在应用参数中使用绝对路径。

## 安全说明

- 工具仅监听 `127.0.0.1`，不对外提供服务
- 上传文件名经清洗后存储，拒绝路径穿越
- 启动命令以参数数组方式构造，不经过 shell

工具本身没有身份认证，请勿通过端口转发等方式暴露到局域网或公网。

## 已知限制

- 健康状态以端口连通为准，未调用 `/actuator/health`；非 Web 服务请将端口填 0，此时以进程存活判定运行中
- 日志在页面保留最近 2000 行，完整日志见数据目录 `logs/`
- 工具退出时子服务随之停止，不支持后台守护与开机自启
- 内存占用未采集，卡片中显示的是 jar 文件大小
