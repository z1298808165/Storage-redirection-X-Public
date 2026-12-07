# 构建流程

本文描述 `srx_core` 的常用构建命令、产物检查和 Windows 相关注意事项。环境依赖请先参考 [构建环境](build-environment.md)。

## 构建命令

### 模块二进制构建

本地 Rust 编译在 WSL 中执行。Windows PowerShell 入口可以调用 WSL 构建；设备安装与场景执行使用 Windows ADB。用于刷入设备的常规构建：

```bash
cargo build --target aarch64-linux-android --release --locked
```

产物位于 `target/aarch64-linux-android/release/libsrx_core.so`。

模块二进制不再区分 debug/release 两套日志能力。`FileMonitorOp`、native 详细日志和概览页轻量运行时生效计数通过 `srx_daemon` 私有 datagram 通道落盘，避免默认常驻 `logcat` 以及普通日志反复经过 Android `logd`。运行时生效计数始终启用；需要普通 Rust/Java 调试日志和诊断快照时，在管理 App 的设置页“模块设置”中打开“详细日志”，详细模式仅保留 Java/崩溃上下文所需的一条合并 `logcat` 管道。

### 管理 App release 构建与签名

管理 App 的 release 构建会按以下优先级读取签名配置：

1. `SRX_APP_SIGNING_*` 环境变量；
2. Gradle property `srx.signing.*`；
3. 仓库根目录的 `keystore.properties`；
4. 用户目录私有配置 `~/.srx_core/signing/keystore.properties`。

推荐本地使用第 4 种方式：把 `srx-manager-release.jks` 和 `keystore.properties` 放在同一个用户目录私有文件夹中，并让 `storeFile` 使用相对文件名。这样仓库文档、提交历史和终端日志都不需要出现本机绝对路径。

```properties
storeFile=srx-manager-release.jks
storePassword=<keystore 密码>
keyAlias=srx-manager
keyPassword=<key 密码>
```

仓库根目录的 `keystore.properties`、`*.jks` 和用户目录私有配置都不应提交。若需要临时指定其他配置文件，可设置 `SRX_APP_SIGNING_PROPERTIES` 或 Gradle property `srx.signing.propertiesFile`。

```bash
./gradlew --console=plain :app:assembleRelease
```

本地连续构建默认复用 Gradle daemon 和配置缓存。首次构建、构建脚本变化或缓存失效后，
Kotlin、R8 和 Lint 可能需要数分钟；缓存命中后通常会显著缩短。CI 仍使用 `--no-daemon`，
避免一次性 runner 留存进程。需要排查停顿时可临时增加 `--info`，并查看当前 daemon：

```bash
./gradlew --status
./gradlew --console=plain --info :app:assembleRelease
```

本地构建只读取 `.github/build-version-baseline.json` 计算下一个 CI 风格版本，不会回写该文件。
该基线仅由 CI 在成功发布构建资产后更新；它只作用于模块版本与检测版本，App 版本另走日期时间线（见下方「App 版本」），
`-SkipBuild` 也不会仅因复用现有产物而推进版本。

### 发布范围

CI 通过 `.github/scripts/resolve_release_scope.py` 比较基线与当前提交，分别决定发布构件和要运行的验证。

| 改动路径 | 发布构件 | 验证 |
|---|---|---|
| 管理器产品代码、Gradle 配置 | App | 管理器单测、测试 APK 和发布 APK |
| `src/`、`native/`、`vendor/`、`assets/zygisk_module/`、`assets/ebpf/`、Cargo 配置、`.github/scripts/package_module.sh` | 模块 | 模块打包与设备场景 |
| `java_src/` | 模块 | 设备场景与引用 Hook 代码的管理器测试 APK |
| `app/src/test/`、`docs/config-fixtures/` | 无 | 对应主机测试与管理器单测 |
| `app/src/androidTest/` | 无 | 管理器单测、测试 APK 与设备烟测 |
| AvdLite 启动、镜像准备、设备验证入口及其工作流 | 无 | 设备测试流 |
| `tests/`、`.github/tests/`、原生测试及场景构建脚本 | 无 | 设备测试流 |
| 文档、`patches/aosp/`、普通维护脚本 | 无 | 质量检查 |
| 无法归类的路径 | App 与模块 | 两侧验证 |

单侧发布只会生成被改动那一侧的构件。为了让发布页始终能一次拿全，发布前会把上一版发布里未重编那一侧的构件复制到本轮发布（`.github/scripts/release_assets.py`）；清单里该侧仍沿用上一版的版本号，只是下载地址指向本轮发布的这份拷贝。复制失败时该侧地址回退到上一版（仍可下载），下一轮会从那里重新接上；首次发布没有可复制的构件时留空，不伪造资产。

需要人工覆盖时，在提交正文写 `Release-Scope: app|module|both|none`，优先级高于路径推断；取值非法会被 `scripts/validate-commit.ps1` 在提交时拒绝。发布资产也只挂实际构建的一侧，弹窗与 `update.json` 都按同一份范围写入。

需要人工覆盖时，在提交正文写 `Release-Scope: app|module|both|none`，优先级高于路径推断；取值非法会被 `scripts/validate-commit.ps1` 在提交时拒绝。涉及的测试仍按路径执行，手动触发时使用指定范围、留空则跑全量；单组件发布在 `update.json` 中保留另一组件最近同版本的下载地址。

### 集成测试流构建

测试流 APP 已集成在本仓库 `tests/storage-redirect-test/`，Gradle 模块名为 `:storageRedirectTestApp` 和 `:storageRedirectTestMediaFileApi`。在 WSL 中运行管理 App 与测试 APP 单元测试，并构建测试 APK：

```bash
./gradlew --no-daemon --console=plain --stacktrace :app:testDebugUnitTest :storageRedirectTestApp:testDebugUnitTest :storageRedirectTestMediaFileApi:testDebugUnitTest :storageRedirectTestApp:assembleDebug
```

本地完整验证分为两个阶段：在 WSL 中构建并测试，随后在 Windows PowerShell 中用 Windows ADB 运行设备套件。WSL 阶段可复用完整构建入口，但必须关闭设备场景，避免在 WSL 侧调用 ADB：

```bash
RUN_DEVICE_SCENARIOS=0 bash scripts/verify-test-flow.sh
```

可在主机运行的 Rust fixture 测试需在 WSL 中单独执行：

```bash
cargo test -p native-config-fixtures --locked
```

接着在 Windows 上使用构建产物，并直接运行 PowerShell 设备脚本；安装和设备场景步骤见[设备侧测试说明](device-testing.md#本地完整验证)。不要把 Windows ADB 转发给 WSL。CI/Release 继续在 Linux runner 中使用完整 shell 测试流，在其 Android 模拟器上运行设备场景。

也可从 Windows PowerShell 运行 `scripts/verify-test-flow.ps1`：该入口先在 WSL 中完成上述 build/test 阶段，再回到 Windows 使用本机 ADB 执行设备阶段，见[设备侧测试说明](device-testing.md#总体流程)。

默认目标是 `aarch64-linux-android` / `arm64-v8a`。若在 WSL 中构建 x86_64 模拟器产物：

```bash
SRX_TEST_TARGET_TRIPLE=x86_64-linux-android \
SRX_TEST_MODULE_ABI=x86_64 \
RUN_DEVICE_SCENARIOS=0 bash scripts/verify-test-flow.sh
```

CI/Release 共用一次 x86_64 测试模块和测试 APK 构建，并在测试流全部通过后发布资产、更新 `update.json` 或创建正式 Release。测试矩阵、场景选择、清理策略和[超时预算](device-testing.md#超时预算四层嵌套)统一见[设备侧测试说明](device-testing.md)。

CI 预发布使用 `ci-build-<run_id>` 作为 Release 标签，**不掺 `run_attempt`**：任务级重跑（`gh run rerun --failed`）会让 `run_attempt` 递增，而创建草稿 Release 的 `init-ci-release` 首轮已经成功、重跑时不再执行，标签一旦带 attempt，重跑后的发布步骤就按新标签查不到草稿并直接失败（实测报 `release not found`）。草稿 Release 是模块 zip 与管理 APK 的唯一副本，因此**本轮草稿永不删除**——测试流偶发失败时优先重跑失败任务续接发布，不必重跑整轮。

其余草稿由 `.github/scripts/prune_ci_drafts.py` 逐条判定。同一个版本号可能同时存在多份失败草稿（连续几轮都失败时序号不推进），所以判定按 Release 逐条进行，不按版本号去重：

- 版本严格低于本轮、且创建时间早于本轮的草稿：本轮已在同一基础版本里构建更大的序号，旧那一轮的代码已被取代，直接删除；
- 本轮发布成功时，同版本号的旧草稿一并删除，不留下同版本号不同内容的副本；
- 本轮没发布成功时，其余草稿保留 24 小时续发窗口（单轮 CI 上限 2 小时），超过窗口仍未被任何一轮接走的视为废弃；
- 创建时间晚于本轮的草稿可能是并行轮次正在使用，一律保留；版本号解析不出来时只按 24 小时窗口处理，宁可多留一天也不误删。

### 版本号规则

版本号采用语义化版本 `主版本.次版本.修订号`（MAJOR.MINOR.PATCH）：缺陷修复递增修订号，新增功能或较大优化递增次版本，不兼容变更或核心架构重写递增主版本；纯文档、CI 与测试流变更不递增版本号。本项目自 `v2.0.0` 起使用独立版本线，与上游项目的版本号相互独立。次版本或修订号达到 99 时必须进位到更高一位（见下方 `versionCode` 布局）。

`Cargo.toml` 中的 `[package].version` 是当前目标基础版本。提交前需要进入下一轮测试时，先手动修改 `Cargo.toml` 版本并提交；CI 不再自动把补丁号加 1。

CI 和本地测试构建默认生成预发布版本：

```text
<Cargo.toml version>-ci.N
```

`N` 是该基础版本的构建次数，与提交数量无关：取 `.github/build-version-baseline.json` 与已发布 `update.json` 中记录的最高 `N`，下一次构建加 1。同一个基础版本首次构建时两者都没有记录，从 `ci.1` 开始。因此一次推送包含多少个提交都不影响序号，一次构建只推进一个序号。

`.github/build-version-baseline.json` 是构建序号基线：成功发布测试构建并更新 `update.json` 时会把本次 `N` 写入该文件，下一次构建总是从已用过的最高 `N` 继续加 1。

本地脚本按同一规则解析：工作区干净时说明当前提交对应的构建已经产出，直接复用记录中的最高序号，`-SkipBuild` 复用现有产物也不会推进版本；存在未提交改动时才算作下一次构建，避免本地测试包与最后一次 CI 包版本号冲突。

CI 版本名中的 `N` 不设上限，可以连续生成 `2.0.0-ci.100`、`2.0.0-ci.101` 等版本。Android `versionCode` 规则仍确保正式版可覆盖安装：正式版使用 `major * 1000000 + minor * 10000 + patch * 100`；`ci.1` 到 `ci.99` 使用 `baseCode - 100 + N`；`ci.100` 及以后固定使用 `baseCode - 1`。因此超过 99 后版本先后由完整的 SemVer 版本名判断，正式版 `versionCode` 始终高于同一基础版本的 CI 包。

### App 版本

管理 App 不复用模块版本：App 版本取构建提交的 UTC 时间到秒（`yyyyMMddHHmmss`，例如 `20261128081516`），`versionCode` 是自 2020-01-01 UTC 起的秒数。两者形态完全不同，界面上一眼能分出哪个是 App、哪个是模块，秒精度也避免同一分钟内两次发布得到同一个 App 版本。

CI 与正式 Release 都由 `prepare` 统一计算 `app_version` / `app_version_code` 再传给 Gradle；本地 `scripts/build-local-app.ps1` 默认用构建时刻的 UTC 时间。

`update.json` 里因此有三个版本字段并存：顶层 `version` 是旧客户端唯一的检测版本（仍沿用上面的 `-ci.N` 序号，必须每次发布严格递增），`app.version` 与 `module.version` 各自记录最近一次真正重编的版本；本次没有重编的一侧沿用上一版清单里的值。

正式 Release 仍使用纯基础版本，例如 `2.0.0`，tag 必须是 `v2.0.0`。如需查看当前仓库会解析出的版本，可运行：

```powershell
py .github\scripts\resolve_build_version.py --include-dirty --format json
```

从 CI 转正式版时保持同一目标基础版本：例如 `Cargo.toml` 为 `2.0.0` 时，CI 产出 `2.0.0-ci.N`，正式发布仍使用 `2.0.0` 和 tag `v2.0.0`，不额外增加补丁号。正式版发布完成后，如果继续触发普通 CI，才把 `Cargo.toml` 提升到下一个目标版本（按语义化版本判据递增对应位），例如改为 `2.0.1` 并从 `2.0.1-ci.1` 开始。`.github/scripts/validate_ci_transition.py` 会在 CI `prepare` 和本地公开同步前检查这一转换；跳过 CI 的提交不执行检查。

### 更新清单

管理 App 的“检查更新”不再直接请求 GitHub Releases API，而是读取仓库分支上的静态 `update.json`，避免未认证 GitHub API 的每出口 IP 频率限制导致 `HTTP 403`。

CI 与 Release 发布完成后会从对应 GitHub Release 回读最终 Markdown 正文，移除 `提交列表` 和完整变更对比，再写入 `update.json` 的 `releaseNotes` 字段。管理 App 读取该正文，按 `模块更新`、`App 更新`、`其它更新` 分区展示；旧清单没有该字段时仍可正常检查更新，只是不显示更新日志。

默认清单地址由构建时的仓库和分支生成：

```text
https://raw.githubusercontent.com/<owner>/<repo>/<branch>/update.json
```

构建脚本会优先使用 `srx.updateManifestUrl` / `SRX_UPDATE_MANIFEST_URL` 指定的完整地址；未指定时使用 `srx.releaseRepository` / `SRX_RELEASE_REPOSITORY` / `GITHUB_REPOSITORY` / git remote 推断仓库，再用 `srx.releaseBranch` / `SRX_RELEASE_BRANCH` / `GITHUB_REF_NAME` / 当前本地分支推断分支。

本地在 `SRX-R` 分支构建下游仓库时，默认会检查该下游仓库 `SRX-R` 分支的 `update.json`。如果需要临时固定到某个来源，可以显式指定：

```bash
export SRX_UPDATE_MANIFEST_URL="https://raw.githubusercontent.com/z1298808165/Storage-redirection-X-Public/SRX-R/update.json"
./gradlew --no-daemon --console=plain :app:assembleRelease
```

CI 构建成功后会把测试版信息写入 `beta`；正式 Release 成功后会把正式版信息写入 `stable`。下游同步本文件后，只要在自己的仓库运行同样的 CI/Release，`update.json` 会自动写成下游自己的 `GITHUB_REPOSITORY` 和资产地址，使用下游编译出的 App 仍会检查下游仓库的更新。

`update.json` 的基本结构：

```json
{
  "schema": 1,
  "repository": "owner/repo",
  "stable": {
    "version": "2.0.0",
    "tag": "v2.0.0",
    // quality-allow(chinese-language): Storage Redirect X 是产品名，示例保留真实发布标题格式。
    "title": "Storage Redirect X v2.0.0",
    "url": "https://github.com/owner/repo/releases/tag/v2.0.0",
    "prerelease": false,
    "downloadUrl": "https://github.com/owner/repo/releases/download/v2.0.0/storage-redirect-x-manager-v2.0.0.apk"
  },
  "beta": null,
  "releases": []
}
```

## 编译后验证

编译完成后建议验证以下两点：

1. **Hooker.dex 正确嵌入**，大小应大于等于 10KB：

   ```bash
   ls -la target/aarch64-linux-android/release/build/srx_core-*/out/Hooker.dex
   # 正常应为 ~12KB。如果是 0 字节或 < 1KB，说明 dex 编译失败
   ```

2. **LSPlant 正确链接**，so 大小应大于等于 1.8MB：

   ```bash
   ls -la target/aarch64-linux-android/release/libsrx_core.so
   # 正常 release 构建约 1.8-2.1MB
   # 如果明显偏小（< 500KB），说明 LSPlant 未链接
   ```

如果 Hooker.dex 编译失败，Android release 构建会直接失败，避免产出缺少 Java hook 的模块。仅在 host/debug 开发场景，或显式设置 `SRX_ALLOW_EMPTY_HOOKER_DEX=1` 时，构建脚本才会写入空文件并输出 warning；此类产物不应用于日常刷入或发布。

### 关闭路径元数据修复的编译开关（`srx_no_path_metadata_repair`）

仓库支持用 `RUSTFLAGS="--cfg srx_no_path_metadata_repair"`（或等价 `[build] rustflags`）编出
「不做任何路径元数据修复」的调试构建，用于二分定位「属主/权限修复引发的问题」。

该开关关闭的是**全部**元数据修复，其中包含 `Android/{data,media,obb}/<pkg>` 创建时对齐系统视图
创建口径（`(mode & ~0777) | 0664` / `| 0775`）这一步：关掉之后 app-private 新建条目会退回
`mode & !umask` 的语义，应用 umask 077 会把 `-wal`/`-shm` 落成 owner-only `0600`——这正是
「MediaProvider 打不开自己边车」的原始成因。**该构建只用于诊断，不要用于发布**；若必须在真机
长期使用，请同时在日志里确认没有出现 `SQLITE_CANTOPEN`。

该开关还影响自有私有目录的恢复：`Android/{data,obb}/<包名>` 的后端目录缺失时，模块不会在
「没有原生创建口径」的构建里强行补建（那会落成 root 属主的目录、应用反而写不进去），而是
warn（`own private backend absent and metadata repair disabled, restore skipped`）并跳过本次恢复，
应用暂时留在沙盒镜像里。看到这条 warn 就说明当前构建的落点与原生不一致，不是权限故障。

## 主机与 Windows 注意事项

### 在主机上直接运行 `cargo test`

根库通过 crate-level `cfg(target_os = "android")` 限定为 Android，主 crate 的依赖（包括 `srx_hook`）也只声明在 Android target dependencies 中。因此 Windows 或 WSL host 不会编译 Android-only 部分。WSL 中用 `cargo test --target aarch64-linux-android --no-run --locked` 编译 Android 测试二进制，用 `cargo build --target aarch64-linux-android --release --locked` 构建设备模块；可在主机执行的 fixture 测试用 `cargo test -p native-config-fixtures --locked` 运行。

### d8 内部类文件名问题

`build.rs` 在 Windows host 上直接通过 `java -cp d8.jar com.android.tools.r8.D8` 调用 D8，避免 `d8.bat` 处理内部类文件名中的 `$`。WSL 构建使用 SDK 的 `d8` 可执行文件，无需修改源码。

### JDK 版本兼容

`build.rs` 已使用 `javac --release 11` 生成 Java hook 字节码。本地 Gradle 构建使用 WSL 中的 JDK 21，与 CI 保持一致。
