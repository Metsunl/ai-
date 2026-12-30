# AI 简报桌面端（Electron）

AI-Briefing 的 Windows 桌面卡片：无边框、置顶、跳过任务栏，默认停靠在主屏工作区右下角；
失焦自动隐藏到托盘。渲染进程不直接联网、不接触令牌，所有后端调用经 preload → IPC → 主进程
原生 `http` 客户端转发给本地 Java 服务。

## 快速开始

```powershell
cd desktop
npm.cmd install      # 首次会安装 Electron 45.8.2 与 electron-builder 26.18.0
npm.cmd start        # 启动桌面端（会自动启动 Java 后端）
```

首次需要 `server/target/briefing-server-0.1.0.jar` 已构建（或通过 `BRIEFING_SERVER_JAR` 指定）。
若 Electron 45 首次懒下载二进制失败，可设置镜像后重试：

```powershell
$env:ELECTRON_MIRROR = "https://npmmirror.com/mirrors/electron/"
node node_modules/electron/install.js
```

## 开机自启动

右键托盘图标，在菜单中选择“开机自启动”即可切换。该开关写入当前 Windows 用户的登录项。
开发模式下名称为 `AI Briefing (Dev)`，打包版为 `AI Briefing`；关闭时会移除对应登录项。
开启后应用按正常启动方式显示卡片，不会静默启动。

## 内容偏好与点击记录

首次启动会显示话题选择弹窗，默认勾选 AI/编程/产品；之后可点击卡片右上角的滑杆图标重新调整。
偏好保存到 `<BRIEFING_DATA_DIR>/preferences.json`，新闻点击记录追加到同目录的 `interactions.jsonl`。

在线采集生成简报时，本地 Java 后端会按已选话题和近期点击频率对候选新闻排序，再交给本地摘要或 LLM；
偏好/点击字段不会作为结构化数据发送给模型，但模型会看到已排序的候选列表，列表顺序本身会体现个性化。
整个过程不依赖推荐服务器；离线 fixture 是固定演示数据，个性化主要作用于启用 `BRIEFING_OFFLINE=false` 后的在线采集模式。
点击记录只保留标题、摘要与来源，不保存结构化 URL 字段；摘要原文若包含 `https://` 等链接文本，会按文本原样保留。
点击日志超过 1MB 时会轮转，只保留最近 1000 条；Java 后端每次读取最近 1000 条。
偏好文件缺失但 `interactions.jsonl` 仍存在时，点击权重仍会参与排序，首次引导不会因此跳过。
同一篇新闻命中多个已选话题时偏好分会累加；如果全选所有话题，基础偏好分会普遍提高。

## 目录

| 路径 | 说明 |
|---|---|
| `main.js` | 主进程入口：数据目录/AppUserModelId、窗口、托盘、通知、打开固定日志文件、后端托管与 IPC 注册 |
| `preload.js` | `contextBridge` 暴露有限的 `window.briefing` API（不暴露 `ipcRenderer`/令牌/路径） |
| `lib/api-client.js` | 原生 `http` 客户端：`X-Briefing-Token`、无 `Origin`、统一包络解析、错误归一化 |
| `lib/autostart.js` | 开机自启动：封装 Electron 登录项读写，区分打包版/开发期参数，兼容 Windows `launchItems` 状态 |
| `lib/preferences.js` | 内容偏好与点击记录的本地文件存储、话题目录与输入校验 |
| `lib/backend-manager.js` | 生成 64 位 hex 令牌、端口预检、启动 Java 子进程、归属确认式就绪探测、stderr 诊断、日志脱敏、超时/退出/重试、传递 `BRIEFING_LLM_PROMPT_PATH` |
| `lib/ipc-handlers.js` | IPC 通道（含内容偏好、点击记录、`app:openLogs`）、入参校验、外链策略调用、通知文案、来源校验（与 Electron 解耦便于单测） |
| `lib/url-policy.js` | 外链协议白名单（仅 `http:`/`https:`） |
| `lib/runtime-paths.js` | 开发期/打包期资源路径解析（server jar、fixtures、prompt、bundled JRE、cwd 与显式 env 优先级） |
| `renderer/` | 原生 HTML/CSS/JS 界面（无框架）；`format.js` 为可单测的纯展示逻辑 |
| `assets/` | `tray.png`（16×16）、`tray@2x.png`（32×32）、`icon.png`（256×256）、`icon.ico`（多尺寸 Windows 图标，`scripts/generate-ico.ps1` 生成） |
| `scripts/` | `build-jre.ps1`（jlink 精简 JRE）、`package-windows.ps1`（Maven + jlink + electron-builder）、`generate-icons.ps1`、`generate-ico.ps1` |
| `test/` | Node 单测（`*.test.mjs`）、模拟后端、冒烟钩子与启动器、打包产物冒烟 `run-packaged-smoke.cjs` |

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `BRIEFING_DATA_DIR` | `%APPDATA%\briefing-card` | 应用数据目录（同时设为 Electron `userData` 并传给后端） |
| `BRIEFING_SERVER_JAR` | 开发期 `..\server\target\briefing-server-0.1.0.jar`；打包期 `resources\server\briefing-server-0.1.0.jar` | Java 后端 jar（显式 env 优先） |
| `BRIEFING_FIXTURES_DIR` | 开发期 `..\data\fixtures`；打包期 `resources\data\fixtures` | 传给后端的离线演示 fixture 目录（显式 env 优先） |
| `BRIEFING_LLM_PROMPT_PATH` | 开发期 `..\prompts\morning.txt`；打包期 `resources\prompts\morning.txt` | 在线模式 LLM 提示词路径；显式 env 优先于 bundled/dev 路径，由主进程传给 Java 子进程 |
| `BRIEFING_PORT` | `18080` | 本地后端端口；托管模式下启动前会预检占用，被占用时提示改用其它端口 |
| `BRIEFING_OFFLINE` | `true` | 传给 Java 后端的离线开关：默认 `true` 使用离线 fixture；设为 `false` 时以在线模式启动（启用在线采集 8.3+ 与 LLM 摘要生成 8.4） |
| `BRIEFING_LLM_API_KEY` / `DEEPSEEK_API_KEY` | 未设置 | 在线模式下 Java 后端调用 LLM 的密钥；由 Electron 子进程从启动环境原样继承（桌面端不读取、不记录、不传给渲染进程） |
| `BRIEFING_LLM_BASE_URL` | 未设置 | 在线模式下 LLM 服务地址（OpenAI 兼容接口，由 Java 后端读取） |
| `BRIEFING_LLM_MODEL` | 未设置 | 在线模式下使用的模型名（由 Java 后端读取） |
| `BRIEFING_STARTUP_TIMEOUT_MS` | `30000` | 等待后端就绪的超时（就绪 = `/api/health` + 用本次令牌访问受保护接口成功） |
| `BRIEFING_EXTERNAL_SERVER=1` | 未设置 | 不启动 Java；令牌取 `BRIEFING_LOCAL_TOKEN`（64 位 hex）、端口取 `BRIEFING_PORT` |
| `BRIEFING_JAVA` | 开发期 `java`；打包期 `resources\jre\bin\java.exe`（存在时，否则回退 `java`） | Java 可执行文件（显式 env 优先） |
| `BRIEFING_KEEP_OPEN=1` | 未设置 | 开发用：关闭“失焦隐藏” |
| `BRIEFING_START_HIDDEN=1` / `BRIEFING_NO_TRAY=1` / `BRIEFING_DEVTOOLS=1` | 未设置 | 启动时不显示 / 不创建托盘 / 允许 DevTools |

启动 Java 时传入：`BRIEFING_LOCAL_TOKEN`（主进程每次启动新生成的 32 字节随机令牌）、
`BRIEFING_DATA_DIR`、`BRIEFING_FIXTURES_DIR`、`BRIEFING_PORT`、`BRIEFING_OFFLINE`、`BRIEFING_LLM_PROMPT_PATH`。
其中 `BRIEFING_OFFLINE` 未设置或不是 `false` 时固定向子进程传 `true`（默认离线 fixture）；
只有桌面端自身环境变量 `BRIEFING_OFFLINE=false`（忽略大小写与首尾空白）时才向子进程传 `false` 启用在线采集。
令牌只存在于主进程/子进程环境变量与请求头中，不进入日志、IPC 返回值或页面；在线/离线模式不改变请求的 token/无 Origin 安全边界。

**8.4 在线模式与 LLM**：`BRIEFING_OFFLINE=false` 时，日报摘要由 Java 后端调用 LLM 生成（失败时按后端规则回退到旧快照并标记 `is_stale`）。
Electron 启动 Java 子进程时会继承当前环境，因此 `BRIEFING_LLM_API_KEY`（或 `DEEPSEEK_API_KEY`）、`BRIEFING_LLM_BASE_URL`、
`BRIEFING_LLM_MODEL` 等 `BRIEFING_LLM_*` 变量会原样传给后端；桌面端不读取、不打印这些变量，也不把它们暴露给渲染进程或改变 token/无 Origin 边界。
晚报的“今日还有 N 项未完成 / 今日待办已全部完成”提醒由桌面端本地模板根据待办未完成数量拼接，不调用 LLM，也不写入简报 payload。

## 测试

```powershell
cd desktop
npm.cmd test                     # Node 单测，不需要 Electron 二进制或 Java 后端
npm.cmd run test:smoke:mock      # Electron 端到端冒烟（内置模拟后端，不需要 Java）
npm.cmd run test:smoke           # Electron + 真实 Java 后端；jar 不存在时打印 SMOKE_SKIPPED 并退出 0
npm.cmd run test:smoke:packaged  # 打包产物 dist/win-unpacked 端到端冒烟（需先打包）
```

- `npm test`（当前 93 项）覆盖：外链白名单（`url-policy`）、API 客户端请求头/无 `Origin`/包络与错误（本地 http 测试 server）、
  `test/autostart.test.mjs`（打包/开发期登录项参数、Windows `launchItems` 状态匹配与错误回退；开发模式 `launchItems.args` 为空时仍能识别并关闭）、
  `test/preferences.test.mjs`（本地偏好文件、话题过滤、点击记录字段与输入校验、版本校验、emoji 安全截断、点击日志轮转）与内容偏好/点击 IPC 通道、
  后端管理器令牌/启动/超时/退出/重试（注入假进程与默认注入的 `checkPort`）、离线/在线开关解析（默认离线、仅 `BRIEFING_OFFLINE=false` 在线）与子进程环境传递、`BRIEFING_LLM_PROMPT_PATH` 传递与显式 env 优先级、启动诊断信息不含令牌、端口占用预检与 stdout/stderr 端口错误映射、
  健康检查归属确认（仅公开 `/api/health` 成功但受保护探测失败不算就绪、子进程退出不算就绪）、
  日志行缓冲脱敏（含 `(x86)`/空格/逗号/分号路径、编码 URI、POSIX 路径、已知路径优先替换、JVM 警告丢弃）、
  exit 后 close 前尾部输出仍写入并在 close/stop/启动失败时 flush 清理、`app:openLogs` IPC 与来源校验、
  晚报待办提醒纯函数（晚报未完成数/全部完成/非晚报/待办未加载或失败隐藏）、
  运行时路径解析（`lib/runtime-paths.js`：开发期/bundled 路径、JRE 存在才启用、显式 env 优先、空白值回退）、
  preload 暴露面（vm 沙箱执行）、全部 `contract/fixtures/briefing-latest.*.json` 的展示状态与 AQI/天气格式化规则。
- `npm run test:smoke:mock` 依次运行：`happy`（渲染、桥接、外链拒绝、待办增删改与持久化、409、刷新与轮询）、
  `states`（用契约 fixture 切换 stale/running/evening/manual/empty/first-failed/generating 状态并校验文案；
  evening 预置 2 条待办断言“今日还有 1 项未完成”，勾选完成后变为“今日待办已全部完成”，晨报/手动刷新隐藏提醒）、
  `backend-down`（无后端时的降级界面、“重试”与“查看日志”、日志文件创建且冒烟下不拉起外部编辑器）。
  设置 `BRIEFING_SMOKE_SCREENSHOT_DIR=<目录>` 可保存各状态截图（含 `09-backend-down.png`）。
- `npm run test:smoke` 以临时数据目录与随机端口启动 Electron → 托管 Java 后端 → 运行 `happy` 场景。
  模拟模式下可用 `node test/run-smoke.cjs --mock --scenario=happy|states|backend-down` 单独运行某个场景。
  真实模式默认宽松校验首屏内容（允许后端启动即补跑），但要求手动刷新成功；
  `BRIEFING_SMOKE_ALLOW_REFRESH_FAILURE=1` 可放宽刷新成功断言，`BRIEFING_SMOKE_STRICT=1` 让缺少 jar 时以退出码 2 结束。
  失败时保留临时目录（含 `result.json`、失败截图、`data/logs/server.log`）便于排查。
- `npm run test:smoke:packaged` 启动 `dist/win-unpacked/AI-Briefing.exe` 前会清空宿主环境中的所有 `BRIEFING_*` 变量
  （以及 `DEEPSEEK_API_KEY`、`ELECTRON_RUN_AS_NODE`），再只设置测试显式需要的值（如 `BRIEFING_SCHEDULER_ENABLED=false`
  关闭调度器/补跑，避免时间依赖与外网采集），依次运行三个场景：
  `happy`（临时数据目录 + 随机端口，复用构建进 asar 的 `test/smoke-hook.cjs` 验证首屏/待办/刷新，断言实际启动的是
  `resources\jre\bin\java.exe` + `resources\server\...jar` + `resources\data\fixtures` + `resources\prompts\morning.txt`、
  cwd 为 `resources`，并检查临时目录生成 `data.db`（含业务表）、`logs/server.log`、`run-*.jsonl` 及退出后本次启动的进程树无残留
  （按根 PID 追踪后代进程，不会把同时运行的其它 AI-Briefing 实例误判为残留））；
  `packaged-env`（`BRIEFING_OFFLINE=false` 启动，断言传给子进程的 `offline=false` 且 `BRIEFING_LLM_PROMPT_PATH`
  指向打包内置 prompt，然后立即退出）；`packaged-prompt`（传入相对 `BRIEFING_LLM_PROMPT_PATH`，断言 runtimeInfo、
  launchInfo 与子进程 env 三处均为 `path.resolve()` 后的同一个绝对路径，不会按 Java 子进程 cwd 二次解析）。
  可用 `BRIEFING_PACKAGED_DIR` 指向安装后的目录复测。

## Windows 打包（8.5）

### 前提

- Windows x64；Node.js ≥ 22.12（实测 Node 24.18，`npm.cmd install` 安装 `electron@45.8.2` 与 `electron-builder@26.18.0`）。
- JDK 21+ 且包含 `jlink`（实测 Amazon Corretto 26；脚本优先 `JAVA_HOME\bin\jlink.exe`，否则 PATH 中的 `jlink`）。
- Maven（构建 `server/` jar；默认命令 `mvn`，可用 `$env:MAVEN_CMD` 指向 `mvn.cmd`）。
- 首次打包需联网下载 Electron 与 NSIS 等二进制并缓存到本机；产物不提交 git（`dist/`、`desktop/build/jre/` 已在 `.gitignore` 忽略）。

### 命令

```powershell
cd desktop
$env:MAVEN_CMD = 'C:\path\to\mvn.cmd'   # 可选；默认使用 PATH 中的 mvn
npm.cmd install
npm.cmd run package:win   # Maven 构建 server jar -> jlink 生成 JRE -> electron-builder NSIS + win-unpacked
npm.cmd run package:dir   # 只生成 dist/win-unpacked（不生成 NSIS 安装包）
npm.cmd run generate:jre  # 可选：仅重建 desktop/build/jre
npm.cmd run test:smoke:packaged
```

- 不需要重新构建后端 jar 时可传 `-SkipServerBuild`，已有 `build/jre` 时可传 `-SkipJre`：
  `npm.cmd run package:win -- -SkipServerBuild -SkipJre`（脚本不会硬编码本机 Node 路径，使用 PATH 中的 `npx`；
  因此请通过 npm script 运行，或自行把 Node 加入 PATH）。
- 脚本设置 `CSC_IDENTITY_AUTO_DISCOVERY=false`、`--publish never`，不做代码签名。若 GitHub 下载 Electron/NSIS 二进制失败
  （`ECONNRESET` 等），可设置镜像后重试：

```powershell
$env:ELECTRON_MIRROR = "https://npmmirror.com/mirrors/electron/"
$env:ELECTRON_BUILDER_BINARIES_MIRROR = "https://npmmirror.com/mirrors/electron-builder-binaries/"
npm.cmd run package:win
```

### 产物与布局

- `dist/AI-Briefing-Setup-0.1.0.exe`：NSIS 安装包（x64，非一键安装、可选安装目录、创建桌面与开始菜单快捷方式；
  实测约 184 MB；`dist/win-unpacked` 约 409 MB）。
- `dist/win-unpacked/AI-Briefing.exe`：免安装目录版（exe 名 `AI-Briefing.exe`，窗口/产品名为 AI Briefing）。
- 打包后 `resources/` 布局（`app.asar` 仅包含 `main.js`、`preload.js`、`lib/`、`renderer/`、`assets/`、`package.json` 与
  `test/smoke-hook.cjs`，不包含 node_modules 源码或其它测试）：

```text
resources/
  app.asar
  server/briefing-server-0.1.0.jar
  data/fixtures/briefing-latest.json (+ README.md)
  prompts/morning.txt
  jre/bin/java.exe (+ 精简运行时，约 63 MB)
```

### 打包运行时路径

`main.js` 通过 `lib/runtime-paths.js` 解析路径（`app.isPackaged` 区分开发/打包），优先级为 **显式环境变量 > bundled > 开发期仓库路径**：

| 资源 | 显式 env | 打包默认（`process.resourcesPath` 下） | 开发默认 |
|---|---|---|---|
| 后端 jar | `BRIEFING_SERVER_JAR` | `server\briefing-server-0.1.0.jar` | `..\server\target\briefing-server-0.1.0.jar` |
| fixtures | `BRIEFING_FIXTURES_DIR` | `data\fixtures` | `..\data\fixtures` |
| LLM prompt | `BRIEFING_LLM_PROMPT_PATH` | `prompts\morning.txt` | `..\prompts\morning.txt` |
| Java | `BRIEFING_JAVA` | `jre\bin\java.exe`（文件存在时；缺失则回退 PATH 的 `java`） | `java` |
| 子进程 cwd | — | `process.resourcesPath`（绝不指向 `app.asar`） | 仓库根 |

- 主进程把 `runtime-paths.js` 解析后的绝对 prompt 路径通过 `promptPath` 选项传给 `BackendManager`，后者直接将其作为
  `BRIEFING_LLM_PROMPT_PATH` 交给 Java 子进程（不再读取原始环境变量二次解析，避免相对路径按 Java cwd 解析不一致；
  `promptPath` 为空时不设置该变量并清除继承值）。显式相对/绝对 `BRIEFING_LLM_PROMPT_PATH` 的优先级与 `path.resolve()`
  统一由 `runtime-paths.js` 负责，`getRuntimeInfo`、`getLastLaunchInfo` 与子进程 env 使用同一个绝对路径。
  其它 `BRIEFING_LLM_*`（API key/base URL/model 等）继续通过继承环境传递。
- 数据目录仍默认 `%APPDATA%\briefing-card`（可由 `BRIEFING_DATA_DIR` 覆盖）；离线/在线开关（`BRIEFING_OFFLINE`）、令牌、无 `Origin`、
  日志脱敏、`openLogs`、外链白名单、窗口/托盘等行为与开发期一致。

### JRE 与图标

- `scripts/build-jre.ps1` 使用 `jlink` 生成 `desktop/build/jre`，模块包括：
  `java.base, java.sql, java.naming, java.management, java.instrument, java.logging, java.xml, java.desktop, java.net.http,
  java.security.jgss, java.security.sasl, jdk.unsupported, jdk.crypto.ec, jdk.zipfs, jdk.localedata, jdk.charsets, jdk.naming.dns`
  （`java.security.jgss` 为 Tomcat realm 所需，已用精简 JRE 实测启动 Spring Boot + SQLite + Flyway + 离线手动刷新）。
  脚本在 JDK 26 使用 `--compress=zip-6`（约 63 MB），若旧 JDK 不支持则自动回退无压缩。打包后若 `resources\jre\bin\java.exe`
  缺失，运行时自动回退到系统 PATH 的 `java`。
- `scripts/generate-ico.ps1` 由 `assets/icon.png` 生成 `assets/icon.ico`（16/24/32/48/64/128 为 32 位 BMP 条目，256 为 PNG 条目），
  `win.icon` 指向该文件；electron-builder 使用 `assets/` 作为构建资源目录。

### 安装包与无签名说明

- `nsis` 配置：`oneClick: false`、`perMachine: false`、`allowToChangeInstallationDirectory: true`、创建桌面/开始菜单快捷方式。
  可用安装包静默安装到临时目录验证（`AI-Briefing-Setup-0.1.0.exe /S /D=<目录>`，卸载执行安装目录下 `Uninstall AI-Briefing.exe /S`），
  测试时请勿污染真实桌面/开始菜单。
- 未配置代码签名证书（`CSC_IDENTITY_AUTO_DISCOVERY=false` 跳过签名）；Windows 可能对未签名安装包/程序显示 SmartScreen 提示。
- 打包后应用内部仍调用 `app.setName('briefing-card')` 与 `app.setAppUserModelId('com.aibriefing.briefingcard')`（与 `build.appId` 一致），
  默认数据目录仍为 `%APPDATA%\briefing-card`。

## 关键设计

- **后端不可用不白屏**：窗口立即加载，先显示“正在启动本地服务…”，再由主进程轮询就绪；
  超时/端口占用/进程退出/连接失败时显示“后端不可用”面板，并提供“重试”与“查看日志”按钮：
  - “重试”调用 `app:retryBackend` 重启子进程并重新生成令牌；
  - “查看日志”调用 `app:openLogs`，主进程只打开固定路径 `<DATA_DIR>/logs/server.log`（不存在时创建空文件/非敏感提示，
    再用 `shell.openPath` 打开；失败返回 `{ok:false,error:{code:'LOG_OPEN_FAILED',message:'无法打开日志文件'}}`；
    `BRIEFING_SMOKE_TEST=1` 时只确保文件存在并返回成功，不拉起外部编辑器），渲染进程拿不到任意路径。
- **端口占用诊断与就绪归属确认**：
  - 托管模式 spawn 前用 `node:net` 在 `127.0.0.1` 上预检端口；若被占用则不 spawn，直接 failed：
    `端口 <port> 已被占用，请关闭占用该端口的程序，或通过 BRIEFING_PORT 换一个端口`；外部模式不预检；
  - 仍捕获子进程 stdout/stderr（有限内存缓冲；Spring Boot 默认把启动失败日志写到 stdout，Tomcat/JVM 也可能写 stderr），
    识别 `Port ... was already in use`、`Address already in use`、`Web server failed to start`、`PortInUseException` 等，
    退出时同样映射为上述提示（即使输出晚于 exit 事件到达）；其它退出仍保留“退出码/信号”提示；
  - 就绪检查除公开 `/api/health` 外，还使用本次启动的令牌请求 `GET /api/todos` 并校验返回为数组；
    并且只有本次启动的子进程仍存活时才进入 ready，避免把占用端口的其它服务误判为就绪。
- **日志脱敏与生命周期**：子进程 stdout/stderr 按行缓冲写入 `<DATA_DIR>/logs/server.log`（UTF-8 跨 chunk 安全）。
  写入前先按 `dataDir`/`serverJar`/`fixturesDir`/日志路径等已知路径整段替换，再以起点查找 + 边界扫描替换完整路径段：
  - Windows 盘符绝对路径（支持空格、`(x86)` 等括号、逗号/分号，如 `C:\Program Files (x86)\AI Briefing\server.jar` 整段变为 `<path>`）；
  - `file:` / `jar:file:` / `jar:nested:` 中的本地路径（含 `%20` 编码与嵌套 `!` 后缀）与 UNC 路径；
  - 常见本机 POSIX 根目录（`/home`、`/Users`、`/tmp`、`/var`、`/opt`、`/etc`、`/usr` 等）下的绝对路径；
  - 丢弃包含 `restricted method` / `native-access` 的 JVM 警告行；
  - `/api/...` 接口路径、`http(s)://` URL（含查询串）、日期、版本号与普通 Java 栈不受影响；令牌不会写入日志。
  - `exit` 事件只做状态判定与端口冲突映射，不立即关闭日志；`close` 事件（stdio 全部结束）时 flush 剩余行缓冲、关闭日志流并清理诊断缓存，
    因此退出后到达的管道尾部输出仍会进入 `server.log`。显式 `stop()`、spawn `error`、启动失败/超时会立即清理；另有 1s 兜底定时器防止 `close` 缺失时泄漏。
- **统一 IPC 返回**：`{ ok: true, data }` 或 `{ ok: false, error: { code, message } }`；主进程校验待办入参、
  ID 与外链协议，并只信任主窗口 `webContents` 的调用。`window.briefing` 方法：`getLatestBriefing`、`refresh`、`getJob`、
  `listTodos`、`createTodo`、`updateTodo`、`deleteTodo`、`openExternal`、`notifyReady`、`getBackendStatus`、`retryBackend`、
  `openLogs`、`hideWindow`、`onBackendStatus`、`onWindowShown`。
- **渲染安全**：`contextIsolation: true`、`nodeIntegration: false`、`sandbox: true`；CSP 禁止联网与内联脚本；
  所有后端文本用 `textContent`/文本节点渲染，无 `innerHTML`；外链点击经 `window.briefing.openExternal` 由主进程再次校验。
- **状态机**：正常/旧快照（`is_stale`）/刷新中（有快照且 `last_attempt` 为 `queued`/`running`）/暂无/首次失败/生成中；
  后端已有进行中任务时自动每 1.8s 静默轮询 `latest`，完成后自动恢复。
- **晚报待办提醒（本地模板）**：仅当最新简报 `slot === 'evening'` 且待办已成功加载时，在 hero 卡片内显示提醒：
  未完成数 N > 0 显示“今日还有 N 项未完成”，N = 0 显示“今日待办已全部完成”；非晚报、待办尚未加载完成或加载失败时隐藏。
  纯计算位于 `renderer/format.js` 的 `eveningTodoReminder()`；新增/勾选/编辑/删除待办、切换 latest、重载 todos 后都会刷新，文本只通过 `textContent` 写入。
  提醒不来自简报 payload，也不调用模型。
- **手动刷新**：`generate` 成功后每 400ms 轮询 `/api/briefing/jobs/{id}`（上限 90s，避免在线模式下排队 + 两次 LLM 尝试各约 20s 时前端过早超时）；成功或失败后重新加载
  `latest` 与 `todos`，成功时调用 `app:notifyReady`（标题“简报已更新”，点击通知显示窗口）；409 显示冲突提示并重新加载/自动轮询。

## 已知边界

- Electron 45 不再在 `npm install` 时自动下载二进制（首次运行时懒下载）；失败时按上方镜像命令手动安装。
- 托盘左键切换依赖窗口失焦事件与点击事件的先后顺序（250ms 保护窗口）；在极端缓慢的输入设备上行为可能表现为“总是显示”。
- 通知在未安装开始菜单快捷方式的开发环境可能被 Windows 静默丢弃（`Notification.isSupported()` 为 true 但系统不展示），
  不影响 IPC 返回与业务闭环。
