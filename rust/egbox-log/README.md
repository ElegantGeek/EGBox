# egbox-log

EGBox 的 EGLC 日志桥：Rust `cdylib`（`libegbox_log.so`）通过 JNI 暴露给
Kotlin 单例 `dev.eg.box.core.EgLogNative`。对接 EGLC SDK 0.16.0（零依赖、
`#![forbid(unsafe_code)]`，JNI 安全壳全部位于本 crate，未改动 EGLC 源码）。

## 目录结构

```
rust/egbox-log/
├── Cargo.toml          # cdylib name=egbox_log；依赖 eglc(path) / jni / serde_json
└── src/
    ├── lib.rs          # JNI 薄壳：符号导出、字符串转换、panic/错误兜底
    ├── bridge.rs       # 进程内单例 Core、open/event/diag/query/stats/export/clear
    ├── parse.rs        # queryJson 解析、level/phase 映射、fields 归一化（纯函数）
    └── triage.rs       # 现场结论 JSON 组装（fatal/error/sessions/coverage/health）
```

JNI 层只做字符串转换与分发；可测逻辑全部在 `bridge` / `parse` / `triage`，
不依赖 JVM，可在宿主机直接单测。

## 构建

### 宿主机测试（不依赖 JVM / Android）

```bash
cd rust/egbox-log
cargo test
```

覆盖：queryJson 解析（含大小写兼容、limit 钳制、非法 JSON）、fields 归一化、
event/diag 写入、查询、stats、JSONL 导出（显式目录 + 默认目录）、triage 组装、
clear 清理、导出失败的错误 JSON 路径。

### 交叉编译 Android arm64

```bash
bash scripts/build-rust.sh
```

产物复制到：

```
egbox-core/src/main/jniLibs/arm64-v8a/libegbox_log.so
```

脚本可用环境变量覆盖：`EGBOX_CRATE_DIR`、`EGBOX_JNI_DIR`、`NDK_CLANG`、
`CARGO_TARGET_DIR`。默认 NDK clang 为
`/home/user/Android/Sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang`，
目标 `aarch64-linux-android`，release 构建，并加 `-Wl,-z,max-page-size=16384`
兼容 16 KB 页。

## JNI 契约（CONTRACT §2）

Kotlin 侧（`object EgLogNative`）external 方法带单例 receiver `jobject`，
JNI 第二参数是 `jobject`（不是 `jclass`）。所有字符串参数 `null` 按空串处理。

| JNI 符号 | Kotlin 签名 | 返回 |
|---|---|---|
| `Java_dev_eg_box_core_EgLogNative_nOpen` | `nOpen(appId: String, dir: String, version: String): Int` | `0` 成功，`-1` 失败（写 last_error） |
| `Java_dev_eg_box_core_EgLogNative_nEvent` | `nEvent(action: String, phase: String, message: String, fieldsJson: String): Int` | `0` / `-1` |
| `Java_dev_eg_box_core_EgLogNative_nDiag` | `nDiag(target: String, level: String, message: String, fieldsJson: String): Int` | `0` / `-1` |
| `Java_dev_eg_box_core_EgLogNative_nQuery` | `nQuery(queryJson: String): String` | EGLC `Page::to_json()` |
| `Java_dev_eg_box_core_EgLogNative_nStats` | `nStats(): String` | `{"stats":...,"health":...}` |
| `Java_dev_eg_box_core_EgLogNative_nExport` | `nExport(host: String, outDir: String): String` | `{"ok":true,"path":"...","count":N}` / `{"ok":false,"error":"..."}` |
| `Java_dev_eg_box_core_EgLogNative_nClear` | `nClear(beforeNs: Long): String` | 删除段数（十进制字符串），失败 `"-1"` |
| `Java_dev_eg_box_core_EgLogNative_nTriage` | `nTriage(): String` | 现场结论 JSON |
| `Java_dev_eg_box_core_EgLogNative_nVersion` | `nVersion(): String` | `egbox-log/<ver> eglc/0.16.0` |
| `Java_dev_eg_box_core_EgLogNative_nLastError` | `nLastError(): String` | 最近一次桥接错误文本 |

### EGLC 配置（`nOpen`）

`app_id="egbox"`（传入空串时回退）、`app_version="1.0.0-egbox"`（同上）、
`dir=logsDir`、`max_files=8`、`max_total_bytes=64 MiB`、`queue_capacity=0`
（同步写，审计不丢）、`console=false`、`tz_offset_min=480`。进程内单例，
重复 `nOpen` 幂等；打开时装 EGLC panic hook。

### 枚举映射

- `phase`：`start` / `end` / `fail` / `none` → `Phase::Start/End/Fail/None`，
  其它值按 `None`。
- `level`：`trace` / `debug` / `info` / `warn` / `error` / `fatal`，其它按 `Info`。
- `fieldsJson`：空串、非对象、非法 JSON 统一归一为 `{}`。

### queryJson 键（全部可选）

`kind`(event|diag)、`min_level`、`max_level`、`from_ns`、`to_ns`、
`action_prefix`、`keyword`、`session`、`cursor`、`limit`（默认 200，上限 10000）、
`order`(oldest|newest)。字符串解析大小写兼容。

### nExport

`host` 空串用 `egbox`；`outDir` 非空时写到
`<outDir>/<host>-<YYYYMMDD>-<HHMMSS>.jsonl`，同秒重复导出由 EGLC 追加
`-2`、`-3`… 不覆盖；空串走 `Core::export_default` 到 `<logsDir>/exports/`。
导出为全量记录、按时间正序（`OldestFirst`）。

### nTriage 字段

```json
{
  "generated_at_ns": 0,
  "coverage": {"from_ns": 0, "to_ns": 0, "records": 0, "segments": 0, "bytes": 0},
  "fatal": [/* ≤10 最近 fatal 记录 */],
  "errors": [/* ≤10 最近 error 记录 */],
  "recent_sessions": [{"session": "", "count": 0, "errors": 0, "last_ns": 0}],
  "health": {"queued": 0, "dropped": 0, "failed_writes": 0, "last_failure": "none", "last_failure_ns": 0},
  "last_event_action": ""
}
```

记录对象与 `Page::to_json()` 的 `items` 同构（经 `Record::to_json_line()`
序列化）。所有数值来自真实 EGLC stats / health / query，不编造。

## 限制与注意事项

- **隐私**：桥接层不做字段裁剪。调用方不得把 token、密码、手机号、cookie、
  证件号、精确位置写进 `message` / `fieldsJson`；需要白名单裁剪时用
  `eglc::filter_fields`。
- **panic 边界**：JNI 闭包由 `with_env` 包 `catch_unwind`，业务错误一律进
  `last_error` 并以非 0 / 错误 JSON 返回，不允许 panic 穿过 FFI。
- **单例**：Core 是进程内单例；EGLC `Session` 是线程本地的，跨线程不携带。
- **未接入**：`install_log_bridge`（`log` 门面）未启用；support bundle
  （`export_bundle`）当前未通过 JNI 暴露。
