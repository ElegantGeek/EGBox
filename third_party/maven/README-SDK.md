# EGUI SDK 0.6.1 — 本地 Maven 仓库说明

本压缩包只包含 EGUI SDK 自身发布物（`com/elegantgeek/egui/**`），解压到任意目录即可作为本地 Maven 仓库使用：

```kotlin
repositories {
    maven { url = uri("/path/to/EGUI-0.6.1-maven") }
}

dependencies {
    implementation("com.elegantgeek.egui:egui:0.6.1")
}
```

## 坐标与结构

- 根模块：`com.elegantgeek.egui:egui:0.6.1`（`.pom` / `.module` / `-sources.jar`）。
- Android 目标模块：`com.elegantgeek.egui:egui-android:0.6.1`（`.aar` / `.pom` / `.module` / `-sources.jar`）。
  这是 KMP 标准发布：Gradle 通过根 `.module` 的 `available-at` 自动把 `com.elegantgeek.egui:egui:0.6.1` 解析到 `egui-android` 变体，消费者只需声明根坐标 `com.elegantgeek.egui:egui:0.6.1`。
- 包名 / namespace：`com.elegantgeek.egui.ext`；公共 API 前缀 `Eg*`。
- SDK 不包含 App、EGLC、JNI、MCP、LogPage、EgDebugTrace；Demo APK 仅用于展示全部组件组装效果。
- 0.6.1 同步包含 Demo 牌堆过渡修复反哺到 SDK 的组件改动：展开互补交接曲线、稳定模糊遮罩、逐卡视差与整卡压暗、提交期工具栏同步、恢复卡直接就位、预览态按钮正常配色。

## Miuix 传递依赖（消费者需自行解析）

SDK 的 POM / `.module` 声明：

- `top.yukonga.miuix.kmp:miuix-ui:0.9.5`（api / compile；并传递 `miuix-core`、`miuix-squircle`、`miuix-material` 等）
- `top.yukonga.miuix.kmp:miuix-blur:0.9.5`（runtime）
- `org.jetbrains.compose.foundation:foundation:1.13.0`
- `org.jetbrains.kotlin:kotlin-stdlib:2.5.0`

本压缩包**不包含 Miuix 发布物**。消费者需保证能解析 Miuix `0.9.5` 坐标：可配置对应的 Miuix Maven 仓库，或在 EGUI 源码仓库中使用其 vendored Miuix 模块本地发布：

```bash
./gradlew -Prelease \
  :miuix-core:publishAllPublicationsToLocalRepository \
  :miuix-squircle:publishAllPublicationsToLocalRepository \
  :miuix-material:publishAllPublicationsToLocalRepository \
  :miuix-ui:publishAllPublicationsToLocalRepository \
  :miuix-blur:publishAllPublicationsToLocalRepository \
  --no-daemon --console=plain
```

（各 Miuix 模块发布到各自 `build/repository/local` 的 `top/yukonga/miuix/kmp/**`，可合并到本仓库目录。`-Prelease` 输出 `0.9.5` 正式版本，非 SNAPSHOT。）

## 重新发布（源码仓库）

```bash
./gradlew -Prelease :egui:publishAllPublicationsToLocalRepository --no-daemon --console=plain
# 输出到 /home/user/egui/build/repository/local/com/elegantgeek/egui/**
# 或 publishToMavenLocal 输出到 ~/.m2/repository/com/elegantgeek/egui/**
```

发布约定不要求 signing 或云端凭据；POM 元数据为 EGUI（Apache-2.0，https://github.com/ElegantGeek/egui）。
