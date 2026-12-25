# EGBox 内部契约（实现必须遵守）

> 版本 1.0.0-egbox · 2026-12-22
> 本文件是各模块（Rust 日志桥 / egbox-core / egbox-ui / app）之间的接口契约。
> 改动接口必须同步本文件。

## 0. 总体分工

- `app/`：termux-app fork 外壳（applicationId `eg.box.app`，Java 包名保持 `com.termux.*`），
  `dev.eg.box.EgboxApplication`（继承 TermuxApplication）、`dev.eg.box.EgboxMainActivity`（Compose 宿主）、
  `dev.eg.box.TermuxLauncherActivity`（可选）。只由集成者改。
- `egbox-core/`：Kotlin 胶水 + 身体 + 日志 + MCP + 容器/安装器（包 `dev.eg.box.core`，namespace `dev.eg.box.core`）。
  - EGM（`com.elegantgeek.egm:egm:0.2.0`）做 MCP 服务端，强制 Bearer token（`egm_…`），默认 `EgmNetworkMode.Loopback`。
  - EGK（`egbox-core/libs/egk-3.2.0.aar`）做后台保活（固定通知模板 `.projectName("EGBox")` → `EGBox 服务 / 后台保活运行中 / 停止保活`）（`com.elegantgeek.egk.*`，看 EGK README）。
  - EGLC 0.16 由 Rust crate `rust/egbox-log` 编译 `libegbox_log.so`，Kotlin 类 `EgLogNative`（JNI）。
- `egbox-ui/`：Compose + EGUI 0.6.1（唯一依赖 `implementation("com.elegantgeek.egui:egui:0.6.1")`，
  Miuix 由它传递；不要声明 miuix-* 坐标）。包 `dev.eg.box.ui`。
- `rust/egbox-log/`：Rust cdylib（EGLC 0.16 + jni），产物 `egbox-core/src/main/jniLibs/arm64-v8a/libegbox_log.so`。
- `scripts/egbox/` + `egbox-core/src/main/assets/catalog.json`：容器与安装器脚本/配方。

## 1. 路径

```
filesDir        = Context.getFilesDir()                 (/data/data/eg.box.app/files)
homeDir         = TermuxConstants.TERMUX_HOME_DIR_PATH  (/data/data/eg.box.app/files/home)
prefixDir       = TermuxConstants.TERMUX_PREFIX_DIR_PATH (/data/data/eg.box.app/files/usr)
sdcardDir       = /sdcard (Environment.getExternalStorageDirectory())
egboxDir        = $homeDir/.egbox
logsDir         = $egboxDir/logs            # EGLC .lgc 分段
bridgeJson      = $egboxDir/bridge.json     # 0600
stateJson       = $egboxDir/state.json
appsJson        = $egboxDir/apps.json
catalogCache    = $egboxDir/catalog-cache.json
binDir          = $egboxDir/bin             # 容器内包装器/脚本
exportDir       = $sdcardDir/EGBox          # 导出日志/截图
```

## 2. Rust 日志桥（`rust/egbox-log` ↔ `dev.eg.box.core.EgLogNative`）

EGLC 配置：`app_id = "egbox"`、`app_version = "1.0.0-egbox"`、`dir = logsDir`、`max_files = 8`、
`max_total_bytes = 64 MiB`、`queue_capacity = 0`（同步写）、`console = false`、`tz_offset_min = 480`。
`Core::open` 只做一次（进程内单例），`install_panic_hook()` 要装。

Kotlin 侧声明（`EgLogNative.kt`）：

```kotlin
object EgLogNative {
    init { System.loadLibrary("egbox_log") }
    external fun nOpen(appId: String, dir: String, version: String): Int
    external fun nEvent(action: String, phase: String, message: String, fieldsJson: String): Int
    external fun nDiag(target: String, level: String, message: String, fieldsJson: String): Int
    external fun nQuery(queryJson: String): String      // -> EGLC Page::to_json()
    external fun nStats(): String                        // -> {"stats":<Stats JSON>,"health":<health JSON>}
    external fun nExport(host: String, outDir: String): String  // -> {"ok":true,"path":"...","count":N}
    external fun nClear(beforeNs: Long): String          // -> 删除段数（字符串数字）
    external fun nTriage(): String                       // -> 现场结论 JSON
    external fun nVersion(): String                      // egbox-log/eglc 版本
    external fun nLastError(): String
}
```

- `phase`：`start` / `end` / `fail` / `none`（对应 EGLC `Phase::Start/End/Fail/None`，其它值按 None）。
- `level`：`trace` / `debug` / `info` / `warn` / `error` / `fatal`（其它按 info）。
- `fieldsJson` 必须为 JSON 对象字符串（空/非法则用 `{}`）；绝不写入 token/密码/手机号/cookie。
- `queryJson` 键（全部可选）：`kind`(event|diag)、`min_level`、`max_level`、`from_ns`、`to_ns`、
  `action_prefix`、`keyword`、`session`、`cursor`、`limit`(默认 200，上限 10000)、`order`(oldest|newest)。
- `nExport(host, outDir)`：`host` 缺省 `"egbox"`；`outDir` 非空时导出到 `outDir/egbox-<YYYYMMDD>-<HHMMSS>.jsonl`（同秒不覆盖），
  空则用 `Core::export_default` 到 `<logsDir>/exports/`。
- `nTriage()` 返回 JSON：`{"generated_at_ns","coverage":{"from_ns","to_ns","records","segments","bytes"},
  "fatal":[最近 fatal 记录（≤10）],"errors":[最近 error 记录（≤10）],"recent_sessions":[{"session","count","errors","last_ns"}],
  "health":{...},"last_event_action":"..."}`（记录用 `Record::to_json_line()` 同构对象）。
- 未 `nOpen` 前所有写入为 no-op 返回非 0；`nLastError` 返回最近错误文本。

## 3. 本地服务（Kotlin `EgboxServer`）

- **MCP**：EGM `com.elegantgeek.egm.EgmServer`，host `127.0.0.1`，port **7787**（被占则 7788–7889 顺延，REST 用其后一位），
  path `/mcp`，server name `egbox-body`，version `1.0.0`，token = `bridge.token`（32 hex，首次生成持久化），
  `auditPersistPath = $egboxDir/mcp-audit.jsonl`，`auditRingSize = 1024`，`maxConcurrent = 16`。
  `start()/stop()/destroy()` 只能在后台线程调用。
- **REST 桥**：纯 Kotlin 轻量 HTTP（`com.sun.net.httpserver.HttpServer` 不可用！Android 没有；用
  `java.net.ServerSocket` 手写 HTTP/1.1 最小实现或复用 EGBody `McpServer.java` 的 Socket 循环），
  host `127.0.0.1`，port = MCP 端口 + 1（被占继续顺延）。所有接口都要求 `Authorization: Bearer <token>`。
  - `GET /health` → `{"ok":true,"version":"1.0.0","caps":{...}}`
  - `POST /tap` `{x,y}` 或 `{id}` → `{"ok":true,...}`
  - `POST /long_press` `{x,y}` 或 `{id}`、`POST /swipe` `{x1,y1,x2,y2,ms}`、`POST /type_text` `{text,id?}`、
    `POST /key` `{action}`、`GET /screenshot?max_width=720`、`POST /ocr` `{path|base64}`(未实现返回 501)、
    `GET /ui?max=300&depth=40`、`GET /apps?q=`、`POST /launch` `{target}`、`GET /state`、
    `GET /logs?limit=50&kind=&level=&keyword=`、`GET /logs/triage`、`GET /logs/stats`、`POST /logs/export`。
  - 错误码 `401 BAD_TOKEN`、`503 A11Y_OFF`、`400 BAD_REQUEST`、`501 NOT_IMPLEMENTED`。
- **bridge.json**（0600，启动/换令牌后写）：
  `{"host":"127.0.0.1","mcp_port":7787,"rest_port":7788,"mcp":"http://127.0.0.1:7787/mcp","rest":"http://127.0.0.1:7788","token":"<32hex>","version":"1.0.0","pid":<android.os.Process.myPid()>}`
- 日志事件（EGLC event）：`app.start`、`app.stop`、`mcp.start`/`mcp.stop`/`mcp.fail`、`mcp.token.rotate`、
  `rest.start`/`rest.stop`、`tool.call`（fields: `{tool, ok, ms}`）、`tool.error`、`log.export`、`log.clear`、
  `log.query`（fields: `{kind,count,ms}`，不要带 keyword 原文可带长度）、`service.start`、`a11y.connected`/`a11y.disconnected`、
  `keepalive.enabled`/`keepalive.disabled`、`container.*`、`app.install.*` 等。
  diag：`diag("egbox", level, msg, fields)` 用于开发诊断，不写敏感数据。

## 4. MCP 工具（EGM `@EgmTool`，名字/语义对齐肉身 0.9.7）

常驻 14：`ping` `guide` `device_info` `perm_open` `root_status` `apps` `recent_apps` `launch` `open`
`triage` `query_logs` `sessions` `stats` `export_logs`
无障碍 12：`ui_tree` `find` `tap` `long_press` `swipe` `type_text` `key` `screenshot` `screenshot_node` `wait_for` `body_state` `events_since`
shell 11：`shell` `input_tap` `input_swipe` `input_text` `input_key` `ui_dump` `pkg_list` `pkg_stop` `settings_get` `settings_put` `screencap`
root 6：`adb_open` `adb_close` `adb_status` `port_fix` `submit_key` `key_list`
（共 43。日志类 5 个工具直接走 EGLC：`triage` `query_logs` `sessions` `stats` `export_logs`；其余按 EGBody 0.9.7 `McpServer.java` 移植。）

## 5. Kotlin 门面（UI 唯一入口）`dev.eg.box.core.Egbox`

UI 只依赖 `Egbox.snapshotJson(ctx)` 轮询 + 下列方法（全部同步返回，耗时操作内部丢后台线程）。

```kotlin
object Egbox {
    fun init(app: Application)                       // EgLog 打开、默认事件、初始化状态
    fun onForegroundActivity(activity: Activity)     // EGK onForegroundActivity
    fun snapshotJson(ctx: Context): String           // 见下
    fun startServer(ctx: Context)                    // 启动前台服务 EgboxService → MCP + REST（返回即已排队）
    fun stopServer(ctx: Context)
    fun isServerRunning(ctx: Context): Boolean
    fun rotateToken(ctx: Context): String            // 新 token（并落盘/重启服务）
    fun aiPrompt(ctx: Context): String               // 给 AI 的连接提示词（含端点和 token）
    fun setKeepAlive(ctx: Context, enabled: Boolean)
    fun openPermissionPage(ctx: Context, target: String)  // a11y|battery|notification|usage|appinfo|wireless|shizuku|phantom
    // 日志
    fun logQuery(ctx: Context, queryJson: String): String        // EGLC Page JSON
    fun logExport(ctx: Context): String                          // {"ok":true,"path":"...","count":N}
    fun logStats(ctx: Context): String
    fun logTriage(ctx: Context): String
    fun logClear(ctx: Context): String
    fun logEvent(ctx: Context, action: String, message: String, fieldsJson: String = "{}")
    fun logDiag(ctx: Context, level: String, tag: String, message: String)
    // 容器（子代理 I 实现；初始化/重建/删除为异步，进度写 state.json 的 container）
    fun containerInstall(ctx: Context)
    fun containerRebuild(ctx: Context)
    fun containerDelete(ctx: Context)
    fun containerEnterCommand(): String              // 给宿主 Shell Activity 执行的命令（proot-distro login debian）
    fun containerExec(ctx: Context, script: String): String   // 在容器内执行一段 sh（同步，后台线程调用）
    // 应用安装器（catalog 驱动）
    fun installApp(ctx: Context, id: String)         // 异步；进度写 apps.json
    fun updateApp(ctx: Context, id: String)
    fun uninstallApp(ctx: Context, id: String)
    fun loginApp(ctx: Context, id: String)
    fun runAppCommand(ctx: Context, id: String): String       // 容器内运行的命令（如 dcli）
    fun addCustomApp(ctx: Context, name: String, installCmd: String, runCmd: String, loginCmd: String): String // 返回 id
    fun refreshCatalog(ctx: Context): String
    // UI 动作（toast/弹卡用）
    fun toastEvent(msg: String)                      // 可选：UI 监听
}
```

`snapshotJson`（JSON 对象）：

```json
{
  "version": "1.0.0-egbox",
  "pkg": "eg.box.app",
  "prefix": "/data/data/eg.box.app/files/usr",
  "device": {"model": "...", "android": "15", "sdk": 35},
  "bootstrap": {"installed": true},
  "keepAlive": {"enabled": true, "running": true},
  "server": {"running": true, "starting": false, "error": "",
             "mcpPort": 7787, "restPort": 7788,
             "mcpUrl": "http://127.0.0.1:7787/mcp", "restUrl": "http://127.0.0.1:7788",
             "token": "…", "prompt": "…", "tools": 43, "a11y": true},
  "perms": {"a11y": true, "root": {"granted": false, "detail": "未授权"}, "shizuku": false,
            "notif": true, "batteryIgnored": false, "usage": false, "installedApps": true},
  "logs": {"dir": "…", "records": 120, "bytes": 34567, "segments": 2,
           "from_ns": 0, "to_ns": 0, "dropped": 0, "level": "info"},
  "container": {"state": "none|installing|ready|error", "rootfs": false, "qemu": false,
                "node": false, "detail": "", "logTail": ""},
  "apps": [{"id": "doubao-cli", "name": "豆包 CLI", "installed": true, "version": "2.41.1",
            "busy": false, "status": "ready|installing|update|error", "note": "", "run": "dcli",
            "runtime": "qemu-x64|node|native|script"}],
  "catalog": [{"id": "…", "name": "…", "vendor": "…", "runtime": "…", "note": "…", "login": "qr|terminal|url"}]
}
```

## 6. 容器与安装器（`scripts/egbox/*` + `assets/catalog.json`）

需求（用户明确）：**通用** —— 任何 CLI 都能装能跑：npm 全局包、pip/pipx、apt 包、curl|sh 安装脚本、
直接下载 arm64 二进制、自定义命令/安装脚本；容器默认装好 Node LTS + npm、Python3/pip、git、curl、常见解压工具。
新增 CLI 只改 `catalog.json`，不改代码。

`catalog.json` 结构（数组或 `{"apps":[...]}` 均可，推荐后者带 `"schema": 1`）：

```json
{"schema": 1, "apps": [
  {"id": "doubao-cli", "name": "豆包 CLI", "vendor": "字节跳动",
   "runtime": "qemu-x64", "type": "npm", ... },
  {"id": "workbuddy", "name": "WorkBuddy Code", "vendor": "腾讯",
   "runtime": "node", "type": "npm-global", "pkg": "@tencent-ai/codebuddy-code", "bins": ["codebuddy", "cbc"], ...},
  {"id": "coder", "type": "npm-global", "pkg": "@tjcoder/cli", "bins": ["coder"], ...},
  {"id": "claude-code", "type": "npm-global", "pkg": "@anthropic-ai/claude-code", "bins": ["claude"]},
  {"id": "codex", "type": "npm-global", "pkg": "@openai/codex", "bins": ["codex"]},
  {"id": "opencode", "type": "npm-global", "pkg": "@opencode/cli", ...} or "type": "curl-sh", "url": "...",
  {"id": "gemini-cli", "type": "npm-global", "pkg": "@google/gemini-cli", "bins": ["gemini"]},
  {"id": "custom", "type": "custom", ...}
]}
```
统一 recipe 类型（`type`）：
- `npm-global`：`pkg`、`bins`、可选 `versionCmd`；容器内用 Node 24（`/opt/egnode`）`npm i -g` 到 prefix `/opt/egbox-npm`（或 `$HOME/.egbox/apps/<id>/`）。
- `npm-tarball`（豆包 CLI）：`pkg` + `resolve`（npm registry 元数据 → 平台资产 URL + sha256）→ 下载解压到 `apps/<id>/current` → wrapper。
- `pipx` / `pip`：`pkg`、`bins`、可选 `pipArgs`。
- `apt`：`pkg`（apt-get install -y）。
- `curl-sh`：`url`（或 `scriptUrl`）、可选 `args`、`bins`、`env`。
- `binary`：`urlTemplate`（arm64）/ `sha256` / `asset` 解压方式 `strip`、`binPath`、`bins`；支持 `{{version}}`、`{{arch}}`。
- `git`：`repo` + `buildCmd`/`runCmd`。
- `custom`：`installCmd`、`runCmd`（= bins[0]）、`loginCmd`、可选 `uninstallCmd`、`updateCmd`。
每个 recipe 字段：`id,name,vendor,type,runtime(bins 运行时: node|python|native|qemu-x64|script),pkg,bins[],versionCmd,login{type:qr|terminal|url,cmd},updateCmd,uninstallCmd,notes,source{}`。
`apps.json`（已装记录）：`{"apps":{"doubao-cli":{"id","name","version","installedAt","installDir","bins":[],"status"}}}`。

脚本（`scripts/egbox/`，装到 `$HOME/.egbox/bin/`）：`init-container.sh`、`enter-container.sh`、`container-status.sh`、
`install-runtimes.sh`、`install-app.sh`、`update-app.sh`、`uninstall-app.sh`、`login-app.sh`、`common.sh`。
容器内 Linux 侧脚本（由 install-app.sh 写/传进 rootfs 执行，或经 proot-distro login 直接跑 sh -s）。

## 7. 版本矩阵（构建环境）

- JDK 21：`/home/user/tools/jdk-21.0.13.1+2`
- Gradle 9.9.4（`GRADLE_USER_HOME=/home/user/egui-build/gradle-home` 已有缓存）· AGP 9.5.3 · Kotlin 2.5.0 · Compose 1.13.0
- compileSdk 37 · minSdk 26 · targetSdk 28 · NDK 28.2.13676358（`/home/user/Android/Sdk/ndk/28.2.13676358`）
- Android SDK：`/home/user/android-sdk`
- Rust 1.100 + aarch64-linux-android；EGLC SDK `/home/user/eglc/SDK`（0.16.0）；crates 走 rsproxy（默认 ~/.cargo 已配置）。

### 登录 / 运行 / 通知补充约定（2026-12-23）
- 豆包 CLI 登录直接执行官方 `doubao login --qr=png`（禁止预启动 `--type=service` 后死等 socket）。
  - 防呆：容器未就绪自动 `ContainerManager.install` 并展示实时 `detail`；应用未安装或二进制不可执行自动跑 `install-app.sh` 修复。
  - 每次登录拥有独立世代号 `_gen` 与目录 `/mnt/egbox/tmp/login-<gen>/`，结果写 `result.json`；重新获取立即取代旧尝试，互不覆盖。
  - `ok` 仅在真正登录完成时为 true；二维码待扫为 `ok=false, pending=true, qrPath=...`，弹窗自行 600ms 轮询 `loginState` 且仅在 `ok && !pending` 时自动关闭。
- 应用「运行」按钮走 `Egbox.runApp` 无头后台执行（豆包用官方 `dcli --service-start` 并保持 proot 主进程存活），不启动 `TermuxActivity`，结果写 `runResult` 并 Toast「运行成功」或失败原因；未登录自动发起扫码登录；登录成功后自动触发一次后台运行。
- 桥服务（EGM MCP + REST）直接进程内启停，不再使用独立前台服务 `EgboxService`；启动时清理旧通知 4100 与渠道 `egbox_bridge`，只保留 EGK 固定模板保活通知。

### x86_64 CLI 容器兼容约定（豆包 CLI SIGILL / TTNet / 共享内存修复）
- 背景：ARM64 proot 容器内运行 x86_64 的豆包 CLI 时存在三处底层不兼容：
  1. 后端子进程 `execve` x86_64 ELF 被 proot `-L` loader 直接映射到 ARM64 CPU 导致 `SIGILL`（`service_unavailable: 共享服务启动期间退出（退出码：-1）`）；
  2. TTNet 的 `libsscronet.so` 缺 x86_64 `libnss3:amd64`、`libnspr4:amd64`、`libglib2.0-0t64:amd64`；
  3. 后端写 `/dev/shm`（Android tmpfs `noexec`/权限受限）报 `EACCES` 触发 Chromium FATAL。
- 修复组件（全部固化进 `assets/egbox/`，`ensureScripts` 自动释放）：
  - `libegbox-qemu-exec.so`（x86_64 `LD_PRELOAD` shim，源码见 `scripts/egbox/libegbox-qemu-exec.c`）：拦截 `execve/execv/execvp/execvpe/posix_spawn/posix_spawnp`，仅对 `e_machine=EM_X86_64` 的 ELF（及 `/proc/self/exe`）改道 `qemu-x86_64-static`，ARM64 二进制和脚本原样放行；向孙进程透传 `LD_PRELOAD`。
  - `eg_qemu_compat.py`（幂等适配模块）：部署 shim 到 `/usr/local/lib/libegbox-qemu-exec.so`，缺库时自动 `apt-get install` amd64 网络库（t64 包名自动回退），重写 `/usr/local/bin/doubao` 与 `dcli` wrapper（导出 `LD_PRELOAD`、`EG_QEMU_BIN`、`EG_QEMU_TARGET_EXE`、`LD_LIBRARY_PATH`），并检查 `/dev/shm` 可写。登录（`container-login.py`）、安装（`container-install.py`）、无头运行（`AppInstaller.startHeadlessRun`）三条路径执行前都会自动调用，老容器无需手动重装即可自动补齐。
  - `proot-distro`：`cmd_login` 自动创建宿主 `$EGBOX_TMP_DIR/dev-shm`（权限 777，属主 App UID）并追加 `--bind=$EGBOX_TMP_DIR/dev-shm:/dev/shm`，给容器私有可写共享内存。
  - `container-bootstrap.sh`：新容器初始化时预装上述 `:amd64` 库并预置 shim。
  - 二维码过期防呆：`container-login.py` 在二维码 60 秒过期后自动重新执行登录换新码（新文件名 `qrcode-<id>-r<N>.png` 触发 Compose 重载，总预算 6 分钟，失败才返回友好中文 error）；关闭登录弹窗调用 `Egbox.cancelLoginApp` 递增世代并写 `login-current-<id>.txt=-1` 立即终止后台登录进程。
  - 单飞防重入：`Egbox.loginApp(ctx, id, force=false)`（卡片「登录」与未登录自动拉起）在已有登录线程存活时直接复用现有二维码/进度，绝不重复拉起 `doubao login`；仅弹窗「重新获取」传 `force=true` 强制新开，且新开前通过 `cleanup-login.sh` 清理本 App UID 遗留的 `login-app.sh`/`container-login.py`/`doubao login` 进程（不动 `dcli --service-start`）并等 2 秒释放锁；`doLogin` 直接持有 `Process` 句柄并用带时间戳的 `login-<gen>-<ts>` 独立目录，取消/关窗/世代过期都会 `destroy()` 旧进程。


## 后台无头运行「停止」契约（1.0.4-egbox）

- 卡片已安装行固定提供 `更新` / `运行` / `停止` 三个按钮：运行或启动中可点「停止」，未运行时置灰；点击后立即本地置为「停止中…」防连点。
- 每次新启动注入唯一 `EGBOX_RUN_TOKEN`（写入外层命令、内层 `bash` 环境与 `runResult.runToken`）。
- `Egbox.stopApp(ctx, id)` / `AppInstaller.stopApp(ctx, id)`：
  1. 立即作废 `activeRunTokens` 世代并 `interrupt()` 启动线程，旧 `startHeadlessRun` 不再回写「运行成功」也不触发自动登录；
  2. 后台执行 `$EGBOX/bin/stop-run.sh <token|-> <appId> <cleanDaemon> <javaPid>`：只匹配当前有效 UID（bash `-O`）的 `/proc/<pid>`，杀带 token 进程及其 proot 父进程；`cleanDaemon=1`（豆包且当前无登录任务）同时清理旧包遗留的未带 token 豆包后台（`dcli`/`doubao`/`sleep 86400`）；严格跳过 EGBox 主进程、MCP 桥、`login-app.sh`、`container-login.py`、`doubao login` 与 `apt/dpkg`；
  3. 结束后写入 `running=false`、`message="已停止"`（残留则给出「可再点一次停止」提示）并 Toast「已停止」。
- 保活进程自带监听线程：进程自行退出时自动将 `runResult.running` 置回 `false`（「运行已结束（后台进程已退出）」）；卡片读取时也会对带 token 的稳定运行态做一次 `/proc` 存活校正。
