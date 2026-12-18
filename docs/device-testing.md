# 设备侧测试说明
**重要：设备侧排障时请在管理 App 的设置页打开“详细日志”。**

CI 和发布流程保留 API 35、36、37.0 的 4 KiB 分片，另设 API 37.2 的 16 KiB 定向分片。资产名称、镜像清单、启动后的 `getconf PAGE_SIZE` 和最终回执必须一致。16 KiB 分片执行场景 1、2，分别验证真实与私有文件落点；同时核对活动模块和管理 APK 摘要、冷启动、`pageSizeCompat=0`、无兼容性告警及 SAF 授权。发布时还核验同一次构建的发布 APK，而非只看 debug 测试结果。不得用旧回执、系统弹窗确认或另一种页大小的结果代替。

CI Build 和正式 Release 都会产出单个模块 zip：`storage.redirect.x-v<version>.zip`。默认保留文件监视记录和概览页轻量运行时生效计数；打开“详细日志”后，会立即启用 Rust、Java 和诊断采集日志，关闭后立即停止相关记录。

设备侧回归测试流已经集成在本仓库内，测试 APP 源码位于 `tests/storage-redirect-test/`，场景脚本位于 `.github/tests/`。测试 APP 来自 `https://github.com/z1298808165/StorageRedirectTest`，合入本仓库后随核心代码一起审查、构建和运行，不再在 CI 或推送流程里动态拉取外部测试项目。

测试 APP 包名：

```text
me.fakerqu.test.storageredirect
```

测试 APP 通过 `TestService` 运行用例，服务 action 为：

```text
me.fakerqu.test.storageredirection.TEST_CASE
```

## 总体流程

本地 Rust 编译、Rust 测试和 Gradle APK 构建/测试在 WSL 中执行；设备侧场景在 Windows PowerShell 中通过 Windows ADB 直接运行。两个阶段共享仓库里的构建产物，不需要把 Windows ADB 转发给 WSL。普通排障也可以只针对设备当前已安装的模块运行 Windows 设备脚本。

在 WSL 中构建模块、编译 Android 测试二进制、运行 Gradle 单元测试并打包模块 zip：

```bash
RUN_DEVICE_SCENARIOS=0 bash scripts/verify-test-flow.sh
```

也可以从 Windows PowerShell 启动完整本地流程：

```powershell
.\scripts\verify-test-flow.ps1
```

该入口先在 WSL 中执行同一构建和测试阶段，并强制关闭设备场景；成功后由 Windows PowerShell 使用本机 ADB 安装产物，依次执行 native 测试和设备场景。默认会安装模块并重启设备；设置 `$env:SRX_TEST_INSTALL_MODULE = "0"` 可跳过模块安装和重启。ADB 不会转发到 WSL。

另行运行可在主机执行的 Rust fixture 测试：

```bash
cargo test -p native-config-fixtures --locked
```

CI/Release 仍由 Linux runner 在 Android 模拟器上运行完整 shell 测试流。

安装脚本每次请求重启前先由 root 执行 `sync`，失败则中止；重启后继续检查关键模块文件非空和模块就绪状态。

MediaProvider 的 hook 就绪记录按 PID 分开保存，并同时核对 boot id 和进程启动时钟；另一用户的进程不会覆盖已有记录，同一 boot 内复用的 PID 也不能沿用旧凭据。无后缀记录保留最新诊断；缺少进程启动时钟的旧记录不会被当作当前进程已就绪。

场景主动重启 MediaProvider 后，先给 emulated 存储最多 45 秒恢复，再检查 Provider 查询和 hook；存储仍未恢复时场景失败，不触发额外重挂。

存储故障现场 `storage-bad-state-*.txt` 在其他存储探针之前采集 MediaProvider 原生线程栈，单个进程最多等待 6 秒；采集失败仍继续保留其他诊断。CI 与 Release 的 Android 15/16 测试工件包含这份现场。

公开仓库 PR、CI Build 和 Release 共用测试流。全量模式先构建一次 x86_64 模块和测试 APK，再按页大小在各 Android 版本执行对应场景。发布前由 test-flow-required 核对所有计划分片的回执。

完整设备侧通过标准是：

- `basic/all` 通过。
- native Rust 单元测试与 ZN 回调夹具通过，输出 `ZN_FIXTURE_SUMMARY` 且 `failed=0`。
- 当前模块跑完 scenario 1-46。场景脚本不按 FUSE 支持能力跳过场景，后端按各场景配置选择，实际后端由运行时日志和 mountinfo 记录。
- 脚本最后输出 `ALL_SCENARIOS_PASSED`。
- PowerShell 入口在应用停止后确认进程退出及旧独占 FUSE 子进程回收；死进程的状态账本由 daemon 按五分钟节流异步清理，不以账本文件立即消失作为退出判据。
- 本地完整回归退出前执行白名单清理，恢复原全局配置、测试 APP 配置和一次性设备权限快照，并按平台条件处理 MediaProvider；CI/Release 使用临时模拟器并设置 SRT_SKIP_FINAL_CLEANUP=0，清理任一步非零都会输出 FAIL [cleanup] 并让整轮返回非零。

场景 40 分别验证 shell 执行者、应用经 MediaProvider 中转的来源，以及 shell 不套用应用沙盒规则。场景 42 以未重定向的链接操作作对照，再比较各路由的链接结果；平台原生拒绝不等同于模块失败。未开启 fail-fast 时，组合场景会保留失败并继续执行其他独立子项；冻结 daemon 的探测在退出时执行恢复。

PowerShell 的测试应用活动启动命令设置 90 秒超时。准备阶段异常也会保留场景终态与汇总；关闭 fail-fast 后继续后续场景，异常清理失败不会覆盖原始错误。

本项目不使用参考实现中的 `/dev/srx_config` 共享挂载作为模块加载信号。配置目录固定为 `/data/adb/modules/storage.redirect.x/config`，运行期通过 inotify 和指纹轮询热更新；安装阶段只验证模块目录未禁用、关键文件存在、当前 boot 的 `.boot_ok` 或 `logs/boot_<boot_id>.marker` 已写入，以及 `srx_daemon` 正在运行。具体重定向、挂载和配置热更新是否生效由后续场景，尤其是 scenario 29，进行端到端验证。

## 本地完整验证

先设置 `ANDROID_SERIAL`，并确认测试设备专供本轮使用。独占 AvdLite 副本设置 `SRT_DISPOSABLE_DEVICE=1`；已经手动准备权限的专用测试设备可设置 `SRT_DEDICATED_DEVICE=1`，不自动提升权限。未确认设备用途的入口会在改动设备前退出。不要把这些标记用于正在日常使用的设备。后台启动成功只表示已派发，结果以本次退出回执和完整终态为准。

默认面向 arm64 真机或 arm64 模拟器：

```powershell
adb devices
$Serial = "<Windows ADB serial>"  # 换成实际设备序列号
```

完整设备套件的顺序是：安装并重启 WSL 构建的模块、安装 WSL 构建的测试 APP、再按“运行完整回归”一节从 Windows PowerShell 启动设备场景。只针对当前已安装模块复测时，可以跳过构建和模块安装。

## 构建并刷入模块

模块二进制和测试流 zip 由 WSL 构建入口生成。需要在 Windows 单独打包已有 Android target 产物时，使用 `-SkipBuild`，避免在 Windows 调用 Cargo；如不传 `-NoAdb`，脚本会询问是否通过 `ksud module install` 刷入并重启。

```powershell
# 只打包 WSL 已生成的 target 产物，不执行 cargo build，也不访问设备
.\scripts\build-local-module.ps1 -SkipBuild -NoAdb
```

手动刷入 zip 时，必须推送完整 zip，不要直接覆盖 `/data/adb/modules/storage.redirect.x` 下的 `.so` 或 daemon：

```powershell
adb -s $Serial push build\test-flow\assets\storage.redirect.x-v<version>-arm64-v8a.zip /data/local/tmp/storage.redirect.x-local.zip
adb -s $Serial shell "su -c 'rm -rf /data/adb/modules_update/storage.redirect.x'"
adb -s $Serial shell "su -c '/data/adb/ksu/bin/ksud module install /data/local/tmp/storage.redirect.x-local.zip'"
adb -s $Serial reboot
adb -s $Serial wait-for-device
adb -s $Serial shell 'while [ x$(getprop sys.boot_completed) != x1 ]; do sleep 1; done; echo booted'
adb -s $Serial shell "su -c 'cat /data/adb/modules/storage.redirect.x/module.prop'"
```

刷入前建议额外确认 zip 至少包含 `module.prop`、`zygisk/arm64-v8a.so`、`bin/srx_daemon`、`service.d/debug_collectors.sh`、`service.d/media_state.sh`、`service.d/app_status.sh`，并且 zip entry 使用 `/` 而不是 `\`。

## 构建并安装测试 APP

测试 APP 已作为主 Gradle build 的独立模块接入。在 WSL 仓库根目录构建并运行单元测试：

```bash
./gradlew --no-daemon --console=plain --stacktrace :storageRedirectTestApp:testDebugUnitTest :storageRedirectTestMediaFileApi:testDebugUnitTest :storageRedirectTestApp:assembleDebug
```

在 Windows 中用 ADB 安装 WSL 生成的 APK：

```powershell
adb -s $Serial install -r tests\storage-redirect-test\app\build\outputs\apk\debug\storageRedirectTestApp-debug.apk
```

两个场景入口在获取设备锁后，先按 Android 版本核对测试 APP 的运行时权限和包／UID 两层 AppOps。默认只检查，不给共享设备提权。独占、可丢弃的模拟器才可设置 `SRT_DISPOSABLE_DEVICE=1` 允许授予测试权限；CI 自建的 AvdLite 使用此模式，物理设备不接受该模式。

脚本回读权限及 AppOps 状态；授权失败时在修改测试配置和运行场景前终止，并释放设备锁。系统特权权限不通过 `pm grant` 补入。PowerShell 下载服务会验证 Python 解释器可运行且版本至少为 3.7，避免误用未安装解释器的 Windows 应用执行别名。

## 运行完整回归

### Native 单元测试与 ZN 回调夹具

构建入口通过 `.github/scripts/build_native_tests.sh` 将 Cargo 本次报告的 `srx_core`、`srx_daemon` 测试可执行文件和 `zn-runtime-fixture` 放入 `build/test-flow/native/`。本地完整入口与 CI/Release 在场景开始前将它们推送到设备；Android Rust 测试在设备上执行，不仅检查能否编译。

`run-zn-runtime-fixture.sh` 使用与场景套件相同的设备锁，先准备测试 APP 存储权限，再备份配置、运行 Rust 测试和回调用例。夹具加载已安装模块的 `.so`，调用实际导出的 `zn_module` 和 `zn_companion_module`，以测试 APP UID 执行特化回调，验证直通、映射物理落点、空映射、全隔离、共享 namespace 拒绝、未知包拒绝、连接失败、注册后运行时禁用、禁用配置、运行中配置重载与监视记录。结束时恢复配置并清理本次目录；预期拒绝会按预期退出码记为通过。

该夹具用模拟 API 表调用真实模块回调，在 root 测试进程中建立 namespace 后降 UID/GID；它不验证 Hyos 加载器本身、应用 SELinux 域或设备是否提供独立 namespace。配置隔离视图要求目标进程独占挂载 namespace；无法满足时回调以 126 退出，避免在共享 spawner 视图中挂载。未配置且未启用监视时允许直通；仅监视时共享 namespace 会跳过挂载，挂载失败也不终止进程，身份核验失败仍拒绝。

Hyos 客户端先在五秒内读取 companion 回复。需要挂载时，companion 先回复本次规划的等待预算，再执行挂载并返回最终状态；预算覆盖进程就绪、宿主登记、屏障和挂载子进程等待。协议回归验证延迟超过原五秒窗口仍能收到成功、预算不能重复延长，以及失败或不完整回复不会被视为成功。

模块在 `system_server` 中始终安装包事件接收器与查询端，自动配置新应用仍由模板设置控制。Android 13 及更新版本按 PackageManager 状态版本使包查询缓存失效；Android 12 仅在包快照有效时按快照对象身份缓存，失效或重建期间直接查询。包事件也会使缓存失效；下次请求时再取当前 PM 状态。用户清单 `T` 与全用户包清单 `L` 始终实时查询，因为增删用户不保证推进 PM 包代次或触发包广播。companion 身份校验与 daemon 进程扫描不依赖 shell 异步生成的 UID 文件。连接验证 UID 与 SELinux 域，请求受两秒截止点和回复大小上限约束；服务未就绪或查询失败时不使用旧版本缓存身份。

`srx_daemon package-query` 输出完整用户 UID；`package-query P <user> <package>` 查询单包，`package-query U <uid>` 查询共享 UID 的全部包，`package-query S <uid>` 查询该完整 UID 的真实共享用户标签（无法确定时输出为空）。shell 保留完整 UID，原子更新 hook 使用的 `system_writer_uids.list`，避免不同用户的安装记录混用。FUSE 热路径读取该快照；它不是 companion 的授权依据。系统服务重启后随注入重建查询端。

身份回归覆盖普通应用与非特权 native 子进程、root/应用 fsuid、shell、已知特权域、非特权域变化、UID/PID 不匹配、PID 复用、嵌套作用域与 Binder 身份恢复。日志回归检查终止边界及共享组标签不会经命令行、UID、路径提示或 UI 回退成为具体应用，失败操作与低可信度记录不派生高可信度公共路径提示。设备场景结束后可对照原始 `file_monitor.log` 的请求字段与管理 App 解析结果；文件落点仍以实际后端文件为准。

异步目录回归需区分宿主内部调用与外部 Binder 请求，并检查提示冲突、过期、任务退出和凭据变化；原始 UID/PID、启动时钟及域不能被宿主身份替代。共享 UID 的只读回归分别检查显式成员、无具体成员及另一成员的近期路径提示。在管理 App 中验证不同请求保留、重复请求去重及请求/观察关联，日志字段往返后 `unverified` 必须仍为未知来源。套接字队列满时，身份查询与日志回复都应有界返回。

### 应用场景

完整回归优先使用本仓库内置脚本。bash 版是 CI 使用的主入口：

```bash
ANDROID_SERIAL=<serial> bash .github/tests/run-storage-redirect-scenarios.sh
```

Windows PowerShell 也可以运行同等语义的脚本：

```powershell
.\.github\tests\run-storage-redirect-scenarios.ps1 -Serial $Serial
```

脚本会写入不同 SRX 配置、启动测试 APP、隔离每个服务用例、清理结果目录，并在失败时抓取模块日志和相关 logcat。默认脚本结束时会按白名单清理测试 APP 结果目录、`srt_file_tests`、场景固定目录、随机 `srt_*` 媒体文件、固定测试媒体文件以及 MediaProvider 可能留下的 `.pending-<数字>-srt_*` / `.trashed-<数字>-srt_*` 临时名和同名冲突 ` (数字)` 后缀；不会递归删除整个公共媒体目录。CI、Release 和本地默认都执行最终清理。只有本轮清理已确认，才可继续在同一设备执行后续阶段。

如果只想跳过 `basic/all`，只跑场景脚本：

```powershell
.\.github\tests\run-storage-redirect-scenarios.ps1 -Serial $Serial -SkipBasicAll
```

只跑部分场景时可以用 PowerShell 参数或环境变量：

```powershell
.\.github\tests\run-storage-redirect-scenarios.ps1 -Serial $Serial -SkipBasicAll -Scenarios 9,17,19,22,23,24,26,28

$env:SRT_SCENARIOS = "9,17,19,22,23,24,26,28"
.\.github\tests\run-storage-redirect-scenarios.ps1 -Serial $Serial -SkipBasicAll
Remove-Item Env:SRT_SCENARIOS
```

常用调试开关：

| 变量或参数 | 用途 |
| --- | --- |
| `-SkipBasicAll` | 跳过 `basic/all`，只跑场景脚本。 |
| `-Scenarios 9,17` / `SRT_SCENARIOS=9,17` | 只跑指定场景，范围为 1-46。 |
| `SRT_SCENARIOS=all` | 按当前场景清单执行全部场景；当前等价于 1-46。与其它场景号混用会报错。不设置时默认也是全场景。 |
| `SRT_VERSION_SCENARIO_EXCLUDE=39` | 版本级场景排除：从已确定的范围里剔除指定场景（默认仍是全场景）。它是剔除而不是替换，因此不会收窄 `SRT_SCENARIOS` 或 dispatch 输入的范围；仅用于某个版本确实无法验证的场景，当前矩阵未使用。 |
| `-FreshAppPerCase` / `SRT_FRESH_APP_PER_CASE=1` | 显式要求每个服务用例前都冷启动测试 APP，用于验证最严格的冷启动覆盖。本地 PowerShell 默认跟随 CI 矩阵：Android 35/36 默认复用应用进程；Android 37 默认只对 1,2,29,32,33 逐用例冷启动。需要调试复用进程时可设 `SRT_FRESH_APP_PER_CASE=0`；scenario 29 会临时保持同一进程以验证配置热更新。 |
| `SRT_FAIL_FAST=1` | 某个场景失败后立即停止当前 Android 测试 job。CI/Release 默认开启，便于尽快暴露首个失败点。 |
| `SRT_SCENARIO_TIMEOUT_SECONDS=300` | 设置单个场景超时秒数。CI/Release 默认 300 秒，本地默认 600 秒。 |
| `SRT_SKIP_FINAL_CLEANUP=1` | 跳过 Bash 运行器的最终白名单清理，不生成可复用回执。仅在测试后直接丢弃设备时使用；CI 和 Release 设为 `0`。 |
| `SRT_FILE_MONITOR_ENABLED=1` | 调试非监控场景时也开启全局文件监控；正式回归通常保持默认。 |
| `SRT_STEP_TIMING=1` | 按阶段（`transition` / `fixtures` / `restart` / `case` / `finalize`）打印每个场景的耗时毫秒数，只用于定位时间花在哪里，不改变任何判据与等待逻辑。仅 PowerShell 入口支持。 |
| `SRT_RESULT_POLL_MS`、`SRT_APP_LAUNCH_SETTLE_MS`、`SRT_SERVICE_CASE_SETTLE_MS`、`SRT_MOUNT_CONFIRM_TIMEOUT_MS` | 调整结果轮询、启动缓冲、用例间缓冲和等待 mount 日志的时间。 |

本地 PowerShell 全量默认按设备 SDK 对齐 CI 矩阵，不再对所有服务用例执行冷启动：Android 35/36 默认复用应用进程；Android 37 默认只对 1,2,29,32,33 逐用例冷启动。这样普通本机全量验证与 CI 单版本 job 的覆盖和耗时口径一致，目标控制在 20 分钟以内。需要执行更严格的“全部逐用例冷启动”终验时，显式传 `-FreshAppPerCase` 或设置 `SRT_FRESH_APP_PER_CASE=1`，此时 40–60 分钟属于预期成本。

### 超时预算（四层嵌套）

测试流的超时是四层，必须严格满足 `job > step > (基础设置 + 场景看门狗) > 单场景`。顺序一旦颠倒，先触发的
那一层会直接硬杀进程，脚本自己的模拟器清场与残留进程快照就跑不到，只剩一条「超时」结论。

| 层 | 预算 | 来源 | 作用 |
| --- | --- | --- | --- |
| 单场景 | CI/Release 300 秒，本地默认 600 秒 | `SRT_SCENARIO_TIMEOUT_SECONDS` | 单个场景卡死时按退出码 124 失败并留下现场 |
| 基础设置 | 900 秒（15 分钟） | `SETUP_BUDGET_SECONDS`（`run-android-test-flow.sh`） | 场景循环之前的一切准备：设备健康检查、模块安装、包服务恢复。各等待函数自身的上限会被压进该预算，预算耗尽立即失败，而不是再等一整个默认上限 |
| 场景看门狗 | `900 + 90 × 场景数` 秒（15 + 1.5n 分钟） | `run-android-test-flow.sh` | 覆盖场景脚本本体。场景失败后 adb 调用可能无限阻塞，超时以 124 退出并标注场景范围，交给重跑而不是占满 runner |
| 步骤级 | `33 + 1.5n` 分钟，上限 345 分钟 | `.github/scripts/parse_scenario_scope.py` | 兜住编排脚本之外的挂起（runner 卡在设备等待或安装阶段），由 `prepare` 按本次实际场景数产出 |
| job 级 | 步骤级 + 15 分钟作业开销，上限 360 分钟 | 同上 | 保证 job 严格大于 step；360 分钟是 GitHub 的硬上限，抬不动 |

- 场景数按场景清单条目数取，**不能**数字面 token：全量时 `SRT_SCENARIOS` 的值是 `all`，按 token 数只能算出 1，看门狗会被压到 990 秒而把全量跑腰斩。
- 步骤级与 job 级由 `prepare` 的 `Resolve scenario scope` 步骤按同一次范围产出，CI 与 Release 共用同一份解析脚本，所以场景数增长时两边一起自适应，不必手工同步数字。
- 步骤预算在基础设置与场景看门狗之外预留 3 分钟；模拟器启动也占用步骤预算，单独的 `emulator-boot-timeout`（A15/A16 1500 秒、A17 1800 秒）不扩大步骤预算。
- 嵌套关系在约 209 个场景时失效（step 已触顶 345 分钟，看门狗仍在按 1.5n 增长）。当前 46 个场景远未到边界，但场景加到 200 个之前必须把矩阵拆成多个 test-flow job 分片，而不是继续抬高上限。

### 场景范围的触发条件

范围只由运行参数决定，仓库里不写死场景清单（矩阵字段只用于「某版本确实无法验证」的剔除，且当前未使用）：

| 触发入口 | 写法 | 实际范围 |
| --- | --- | --- |
| 默认（push、未传参） | — | 全场景 1-46 |
| 手动触发 workflow | `workflow_dispatch` 的 `scenarios` 输入：`29`、`29,34`、`all` | 指定场景；`all` 表示全量 |
| 提交信息标记 | 标题或正文写「单场景 29」「单场景 29,34」 | 只跑指定场景 |
| 本地运行 | `SRT_SCENARIOS=29`（sh）或 `-Scenarios 29`（PowerShell） | 同上 |
| 环境级限制（可选） | `SRT_VERSION_SCENARIO_EXCLUDE=39` 或矩阵字段 `version_scenario_exclude` | 从已确定范围里剔除，不改变范围定义 |

优先级：`workflow_dispatch` 输入 > 提交信息标记 > 全量；范围确定后脚本再应用版本级剔除。范围受限时 `prepare` 会把 `publish_ci` 置为 false，CI 资产与 `update.json` 都不发布，只做验证。非法范围（非数字、越界、空元素、`all` 与具体编号混用）直接失败，不会静默回退全量。

具体操作与判据：

```bash
# 方式一（有代码改动时首选）：提交信息带标记，推送后直接用同一轮 push CI
git commit -m "修复：修正挂载确认日志读取 单场景 24"
# 多场景：单场景 3,24

# 方式二（只复跑既有提交、没有新代码）：手动派发公开仓库的测试流
gh workflow run ci.yml --repo z1298808165/Storage-redirection-X-Public --ref SRX-R -f scenarios=24
# 多场景：-f scenarios=3,24；全量：-f scenarios=all
# Actions 页面点 "Run workflow" 填写 scenarios 输入，效果相同

# 确认实际范围（权威来源是 prepare 输出的范围与脚本启动打印）
gh run view <run-id> --log | grep -E "scenario_scope|Resolve scenario scope"

# 本地验证（不经 CI）
SRT_SCENARIOS=24 bash .github/tests/run-storage-redirect-scenarios.sh
```

- 一次验证只选一种入口，禁止「带标记推送 + 手动派发」同时进行；出现两轮 run 时先确认事件来源，不要用取消第二轮掩盖范围错误。
- 窄场景验证不产生可发布资产（`publish_ci=false`），不能作为发布门禁通过的依据；合并或发布前必须有一次全量 1-46 通过记录。

4 KiB 分片在 Android 15/16/17 执行编号场景 1-46，16 KiB 分片执行场景 1、2 并验证管理器页大小；普通全量还执行基础套件以及 `android-contracts.json` 中不需要额外设备准备的仪器用例。窄跑和探针不冒充全量。纯管理端设备验证运行 Android 15 和 16 KiB 烟测；每个实际设备分片上传绑定提交、运行、构件摘要和场景编号的终态回执，门禁核对预期分片。仪器用例同时校验 AndroidJUnitRunner 返回的具体方法及其终态。

手动派发可勾选 `device_audit` 在独占 Android 15 追加有准备条件的测试，不发布。这条链创建单独用户，运行按用户的清单和配置编辑、原生／受限媒体权限、映射预览、实际系统选择器、跨进程 WAL、包生命周期及恢复检查。共享 FUSE 的隔离用户和 namespace bind 分开运行。机器不满足前提、没有预期挂载、用例意外跳过或清理失败时，不能签发成功回执。不要在真实用户设备上运行故障或升级审计。

单独验证覆盖升级时，使用测试结束后可丢弃的独立 KernelSU AvdLite 副本，先安装候选构件和测试 APK；运行 `.github/tests/run-module-upgrade-test.py --disposable --discard-guest-after-uninstall --serial <serial> --previous <旧版ZIP> --previous-sha256 <旧版摘要> --candidate <候选ZIP> --candidate-sha256 <候选摘要> --output <新目录>`。脚本不下载旧版。它先在隔离暂存目录检查备份和还原失败后的文件，再由候选 ZIP 分别生成两份只在对应复制步骤报错的测试 ZIP。两次 KernelSU 安装都必须返回预期错误；还要确认没有待激活模块、重启仍加载旧版并保留配置。最后使用未修改的候选 ZIP 验证升级、禁用和重新启用，并实际卸载模块、检查应用写入回到系统存储。卸载会删除模块配置和统计数据；不要在需要保留的设备上运行。

定向复核不需要运行全部编号场景。在已校验模块、APK 和序列号的专用模拟器上，可向 `.github/tests/run-android-contracts.py --profile standard --output <新目录>` 重复传入 `--method 类名#方法名`，或向 `.github/tests/run-disposable-audit.py` 重复传入 `--step` 选择扩展阶段。定向结果不代替发布回执。清单与编辑器测试要求管理应用自身取得 root；宿主 ADB 能取得 root 不代表应用已经获准。Windows 分离子进程继承父进程选择的 ADB 服务端和设备，不应通过重启共享服务端恢复测试。

CI/Release 统一由 KernelSU-AVD 打 ramdisk 补丁，使用 ksud 依次安装 Zygisk Next 与 SRX，root shell 走 `su 0 sh -c`（`ADB_ROOT_MODE=su0`）。Zygisk Next 与 KernelSU 在恢复缓存前查询 GitHub 最新稳定版，按版本和上游 SHA-256 选择缓存；缓存和下载文件均校验摘要与归档内容，校验通过后才交给安装器。

Android Emulator 在恢复缓存前查询 Google 稳定渠道 revision，安装后核对 `source.properties`。系统镜像使用 [PuerNya/AvdLite 的 images release](https://github.com/PuerNya/AvdLite/releases/tag/images) 中与分片匹配的 `AvdLiteWithoutKsu` ZIP（35、36、37.0 为 4 KiB，37.2 为 16 KiB）；每轮先查询资产 SHA-256，再选择缓存，资产被替换时自动使用新缓存键。导入前核对 API、架构、预期页大小和上游启动报告，资产内导入器验证文件摘要并创建独立 AVD；开机后再次核对 `PAGE_SIZE` 是该分片要求的 `4096` 或 `16384`。CI/Release 共用本仓库启动器，避免 SDK 安装步骤覆盖 AvdLite。只缓存原始 ZIP，不缓存打过 KernelSU 补丁的镜像或 AVD 数据。版本查询或校验失败时停止准备，不回退到旧版。项目依赖、Rust/Gradle 与 NDK/libcxx 仍使用仓库锁定版本。

Android 17（API 37.0）有三处执行环境差异：

- **设备侧图形读回保护**：Android 17 系统镜像的 `mapper.ranchu` gralloc 未实现 DMA 颜色缓冲读回，而 emulator 的 gfxstream 后端仍会广播 `ReadColorBufferDMA` 特性。SystemUI 的 `RegionSampling` 与 system_server 的 `TaskSnapshotPersister` 触发读回后会命中 `Assertion failed: !rcEnc->featureInfo()->hasReadColorBufferDma`，并连带重启 framework。测试脚本在设备 SDK 版本为 37 时先执行 `service call window 137 i32 0` 关闭 task snapshot，再 `pm disable-user com.android.systemui` 关闭 SystemUI，并在模块安装重启 framework 后重新应用，直到确认 task snapshot 已关闭且 SystemUI 处于 disabled 状态才继续。该缺陷与 GPU 模式无关，保护逻辑仅在检测到 `ro.build.version.sdk = 37` 时生效。保护过程写入设备侧 `test-flow-graphics-state.txt`（该文件目前不在任何 job 的 artifact 上传清单内，排障需结合 job 日志中的 `android17:` 行）。
- **启动参数**：Android 17 的模拟器启动超时放宽到 1800 秒并保留系统动画（其余版本为 1500 秒、关闭动画），GPU 模式固定 `swiftshader_indirect`。
- **用例粒度**：Android 17 矩阵条目覆盖 `SRT_FRESH_APP_PER_CASE=1`（每个服务用例前冷启动应用），并经 `SRT_FRESH_APP_SCENARIOS` 收窄到配置切换与生命周期场景（1,2,29,32,33）；其余版本显式设为 0。

完整脚本覆盖以下场景：

| 场景 | 目的 |
| --- | --- |
| `basic/all` | 默认开启重定向后，验证 MediaStore 创建、读、写，以及文件 API 的 list/create/read/write/stat/access/truncate/ftruncate；不自动执行 MediaStore 删除、缩略图、query-path、chmod、link 或 symlink 用例。 |
| 1 | 无应用配置时保持真实路径写入。 |
| 2 | 默认重定向写入应用私有空间。MediaStore 写入分别验证公共父目录原先缺失和原先为空的情况，校验沙盒文件落点、缺失目录保持缺失、已有目录的设备号、inode、权限和属主保持一致且目录仍为空。 |
| 3 | `path_mappings` 将 `Download/SrtProbe` 映射到 `Download/Test`。 |
| 4 | 路径映射叠加真实路径放行时，映射优先。 |
| 5 | `allowed_real_paths=["Download"]` 时保持真实路径写入。 |
| 6 | `mapping_mode_only=true` 且未命中映射时保持真实路径写入；后端属主必须仍是注入的 1023，被静默修好即按回归失败。属主漂移的可见性按数据面形态判定：bind 布局由内核按应用凭据做 DAC，期望拒绝；FUSE 布局由会话服务，期望放行（与原生 MediaProvider 服务 emulated 视图同理），并输出 `owner_drift_layout form=` 便于事后判断走的是哪条（2026-11-07 FUSE 优先后：属主漂移不再必然 EACCES）。形态判据必须同时满足「视图根 dev 与 init 不同」且「`Android/data/<pkg>` 没有被单独 bind 回来」（`private_bind=`），只看 dev 会在「根 FUSE + 私有树系统视图 bind」的混合视图上误判（2026-11-09 A14 CI 腿实证）。 |
| 7 | `mapping_mode_only=true` 且命中映射时写入映射目标。 |
| 8 | `mapping_mode_only` 加 `sandboxed_paths=[".xlDownload"]` 时验证 `.xlDownload`/`.xldownload` 沙盒化。 |
| 9 | `read_only_paths` 允许读取、`stat`、`access`，但拒绝写入、truncate、ftruncate、chmod、fchmod、link、symlink、删除、mkdir、rename；拒绝操作后回读原文件，校验内容未变。 |
| 10 | 映射目标为只读路径时，映射请求写入被拒绝。 |
| 11 | `allowed_real_paths` 内联排除和通配符排除：放行路径保持真实写入，排除目录和 `*.part` 写入应用私有空间。 |
| 12 | `excluded_real_paths` 旧字段兼容：并入真实路径放行的排除规则。 |
| 13 | `allowed_real_paths` 的 `?` 通配符：单字符匹配放行，多字符不匹配时进入应用私有空间。 |
| 14 | 多条 `path_mappings` 同时命中时使用最长前缀映射。 |
| 15 | 字符串形式 `sandboxed_paths` 与同路径 `path_mappings` 同时命中时，映射优先于局部沙盒。 |
| 16 | 自动模式下，普通放行和 `*`/`?` 通配放行并存；普通应用和 MediaStore 系统代写命中时保持真实路径，不命中时进入应用私有空间，并记录最终后端。 |
| 17 | FUSE 数据面下，`read_only_paths` 支持 `!` 排除优先：父路径只读，排除子路径可写，未排除子路径拒绝写入。 |
| 18 | FUSE 数据面下，路径映射和只读规则共同存在时，写权限由映射最终目标决定。 |
| 19 | FUSE 数据面下，同一父级多个通配规则互不污染：分别放行、只读和未命中路径按各自规则处理。 |
| 20 | 自动模式下，`allowed_real_paths` 的 `*`/`?` 通配规则执行动态匹配或 namespace 回退，命中路径保持真实路径，并记录最终后端。 |
| 21 | namespace 数据面下，`read_only_paths` 通配规则执行具体路径回退，并保持读取允许、写入拒绝语义。 |
| 22 | namespace 数据面下，路径映射和只读规则共同存在时仍由映射最终目标决定写权限。 |
| 23 | 启用 `file_monitor_enabled` 且测试 APP 配置 `enabled=false` 时，普通公共路径写入和 MediaStore 系统代写成功后仍应记录成功监控日志；同时断言该形态**不会**被接入模块视图（`st_dev` 与系统视图一致、根列表无 `.transforms`/`.picker_transcoded`）——monitor-only 只对完全没有配置的应用成立，停用配置走的是 `Disable`。 |
| 24 | 启用文件监控且使用 namespace 数据面时，普通应用映射成功、最终只读失败、只读排除成功。 |
| 25 | 启用文件监控且使用 FUSE 数据面时，普通应用直写覆盖放行成功、映射成功、最终只读失败、只读排除成功。 |
| 26 | 启用文件监控且使用 namespace 数据面时，MediaStore 系统代写覆盖放行成功、映射成功、最终只读失败、只读排除成功。 |
| 27 | 启用文件监控且使用 FUSE 数据面时，MediaStore 系统代写覆盖放行成功、映射成功、最终只读失败、只读排除成功。 |
| 28 | 启用 `read_only_paths=["Pictures/SrtReadOnlyMedia"]`，预置真实图片并扫描进 MediaStore，验证测试 APP 通过 MediaStore 查询仍能看到只读真实路径下的图片行。 |
| 29 | 配置热更新：测试 APP 已运行时，先验证默认重定向写入应用私有空间，再不重启应用改为 `path_mappings`，要求同一进程后续写入切换到映射后的真实目录。 |
| 30 | 以应用结果中的 UID、PID 对照用户 0 已发布的媒体提供器，核对同一线程上的 `openTypedAssetFile` 集合 URI 请求和直通记录。 |
| 31 | 关闭应用重定向后，缩略图和完整图片仍可从真实 MediaStore 路径读取。 |
| 32 | 真实后端端点短暂恢复后，应用重启仍能完成挂载，不要求重启 MediaProvider。 |
| 33 | MediaProvider 热重启后保留应用挂载，并继续完成图片保存。 |
| 34 | 启用重定向时，当前应用自己的 `Android/data|media|obb/<包名>` 子树保持真实路径，不再次套入应用沙盒；并断言恢复源：`data`/`obb` 必须落在 f2fs 后端（`dev` 等于 `/data/media/<user>`、不经 MediaProvider），`Android/media/<包名>` 必须留在 MediaProvider 视图且新建文件带组位；另验证应用按 umask 077 落的 owner-only SQLite 边车在挂载时被补上组位（`own_private_sqlite_sidecar_normalized`），以及平台自身拒绝 MediaStore 以 `Android/data/<包名>` 相对路径代写（`data/obb` 直连后端这一取源的前提）。 |
| 35 | 任意路径映射矩阵：验证公共存储、`Android/data|media|obb/<包名>`、`/data/user`、`/data/data` 及公共路径之间的相对/绝对映射；公共到应用私有目录从空沙盒开始，目标文件必须存在，公共源和沙盒不得残留文件。 |
| 36 | 映射应用私有别名后，仍可写入 MediaProvider 已创建的现有文件。 |
| 37 | 父路径先映射到中间目录后，中间目录下的子路径继续命中下一条映射并落到最终目录；应用通过请求路径枚举目录时必须看到最终目标中的文件。 |
| 38 | 下载提供器自身 `sandboxed_paths` 接管标记：companion mount 成功（`perf companion mount pkg=... ok=true`）或进程内 system-writer hook（`hook install done profile=system-writer pkg=...`）其一即可；`sandbox=0` 请求、`attach skipped ... policy_registration_failed` 或提供器自建模块 FUSE 会话判为回归。该场景脚本只检查接管拓扑，不提交提供器原生写入；实际沙盒落点需由单独设备用例验证，CI 模拟器不含所需 XL 引擎。 |
| 39 | 下载提供器（共享 uid 代写者）经 DownloadManager 异步下载公共路径时，按发起者（测试 APP）的 `path_mappings` 把目标改写到映射目标落盘，真实请求路径零穿透；文件出现在真实请求路径或下载失败即按源归因回归（2026-10-24 真机：误归因组内成员、行数据反查未触发）。 |
| 40 | 系统 uid 的 FUSE 写入按发起服务归因；应用经 MediaProvider 中转创建的文件归因到源头应用；系统 uid 的沙盒目标缺失时零穿透，不得落到真实路径。 |
| 41 | 沙盒根（重定向根 `Android/data/<包名>/sdcard`）在应用重启时由模块重建：属主必须是应用、**组不得是应用自己的 uid**，只能取父目录的组（setgid 继承）或 `media_rw`(1023)/`ext_data_rw`(1078)；other 位不得可写，mode 只允许 `02770`/`02771`。随后应用自己写一个文件、再由 MediaProvider 代写一条 `Documents/SrtSandboxRootProbe`，两者都必须落在沙盒内，真实公共路径不得出现该目录或文件（2026-11-09 真机：沙盒根 gid 被写成应用 uid，系统代写 EACCES 后回退到真实公共路径，公共存储凭空长出 `Documents/ringtone/...`）。 |
| 42 | 在沙盒、真实路径放行、映射和前缀相邻路径验证文件与目录变更、打开描述符、权限及链接边界，并检查物理落点与零穿透。 |
| 43 | 存储视图根的条目集合必须与系统视图逐项一致：根级不出现 MediaProvider 内部目录（`.transforms`、`.picker_transcoded`）与模块探针残留，readdir 不返回 `.`/`..`，名字级的对照点目录仍可见，深层同名目录仍可见；配置变更触发 reconcile 后内容保持不变。 |
| 44 | 监视接管链路：应用没有任何配置、只开文件监视，冷启动停在系统视图；改「另一个应用」的规则触发 reconcile 后它被接入模块视图，此时根条目集合仍须与系统视图逐项一致（无内部目录、无点条目、单层挂载）。接管后还会在应用私有树里造一次覆盖挂载（源目录 bind 到 `/data/media/<user>/Android/data/<包名>/files/SrtOverlayBacked`，等价系统把下载暂存目录 bind 到 `.siexternal`），该目录经可见路径 `/storage/emulated/<user>/...` 的模块视图必须与 init 侧 `/data/media/<user>` 的视图逐项一致。 |
| 45 | SQLite 名称幽灵与 media bind 恢复：默认重定向（空规则）下经 MediaProvider 视图在 `Android/media/<包名>` 建出 `.db` 与 `-journal`，让 MP 记住这两个名字；随后**绕过视图**从后端 `/data/media/<user>/...` 分别删掉 `-journal` 和 `.db`，每次都先断言后端确实不存在（幽灵态成立，排除「删除根本没生效」的空转），再经视图同名 `O_CREAT` 必须成功且后端出现同名文件。MP 把已消失的名字记成不可创建时，边车补位必须让名字重新可解析；场景还删除后端 Android/media/<包名> 父目录、保留 MP 视图，执行 srxctl reconcile-app 后要求恢复 bind，并验证 SQLite 主库只落在真实后端、沙盒镜像无同库文件。主库重建覆盖「删库后建不回来、只能重启 MP」这一用户可见形态（2026-12-02/12-12 XRadiant 现场）。 |
| 46 | FUSE 双视图尺寸一致性（Issue #26/#28 回归护栏）：映射 `Download/SrtProbe26` → `Download/Test26`，应用经 FUSE 视图创建 0 字节 `.probe26_dual_view.bin`，root 绕过视图经 `/data/media` 后端直写 1 MiB，视图内 `file_stat` 与 `file_read` 必须立刻分别返回 `size=1048576` 与 `bytesRead=1048576`；紧接着在 10 秒 attr 有效期内再次追加到 2 MiB，`file_stat`/`file_read` 必须返回 `size=2097152` 与 `bytesRead=2097152`。再创建 1 MiB `.probe28_mmap.bin`，重新打开后映射 `READ_WRITE`，先触达首页触发 readahead，再立即访问 256 KiB 边界页并写尾页；进程不得 SIGBUS，应用与后端都必须仍为 1 MiB。旧版把 attr 缓存冻结在打开时的 0 字节（旧构建实测 `size=0`）或把大于 256 KiB 的 READ 短应答缩成 EOF（Issue #28 真机复现 SIGBUS），场景据此抓到回归。 |

场景 46 是 Issue #26/#28 双视图尺寸冻结与大读回一致性的设备回归护栏：应用经模块 FUSE 视图建出 0 字节文件后，另一路直接写后端使文件长到 1 MiB，再在 attr 有效期内追加到 2 MiB，两次都要求视图内 stat/read 立刻看到真实尺寸与完整字节数。随后以 1 MiB 稀疏文件的 `READ_WRITE` mmap 覆盖 Issue #28：打开文件触发页缓存失效，首页访问触发内核 readahead，随后立即访问 256 KiB 边界页，利用 readahead 对页的锁定同步等待回包；若 daemon 把超过 256 KiB 的 READ 请求截短，非 writeback 内核会把 `i_size` 缩到短应答长度，边界页访问即以 SIGBUS 杀死进程。视图侧修复（禁用 `FUSE_WRITEBACK_CACHE`、`ATTR_TTL` 归零、去掉 `FOPEN_KEEP_CACHE`、直通 backing 按 `(dev, ino)` 复用、INIT 收敛 `max_readahead` 且 read 不回短）中，writeback 禁用、attr 归零、backing 复用、`max_readahead` 与 read 完整性由 `.github/tests/test_fuse_cache_consistency.py` 源码守卫锁定；设备场景只断言可观测行为，不依赖 runner 清空 `running.log` 后会话初始化行是否仍在日志里。

场景 45 复刻「后端目录被绕过视图删除，但 MP 仍保留同名节点」的现场，并同时验证自有 media 恢复 bind。配置刻意用默认重定向的空规则：自有 `Android/media/<包名>` 走系统 MP FUSE 视图，MP 的节点簿记才会卷入，这与业务映射规则无关。步骤是先用 `sqlite_open` 建库、显式触碰同名 `-journal` 边车并记录应用视图路径与后端落点，再直接删掉整个后端包目录；删完必须**先**断言后端不存在，随后执行 `reconcile-app` 并等到当前 MP FUSE 恢复 bind 出现。第二次 `sqlite_open` 必须复用第一次的同一库路径并再次触碰同名 `-journal`，从应用视图重新建出同名数据库与边车，并再次回查后端落点、确认 namespace 沙盒镜像里没有同库文件。最后同时清理视图与后端夹具：视图侧删除在 FUSE 会话失效时会静默失败，清理不干净会让下一轮误判，因此清理失败单独归因，不能伪装成产品缺陷。

场景 44 复刻「没开重定向的应用在别人改规则后突然看见内部目录」的现场。它与场景 43 互补而不是重复：43 的应用**有配置**（通配放行整根），启动即被模块会话接管；44 的应用**没有任何配置**，应用侧只在 `should_redirect` 时为真才发挂载请求，因此冷启动一定停在系统视图，接管发生在 daemon 因**别的应用**规则变化而做全量 reconcile 的那一刻——这正是 MT 的现象链。断言先用 `st_dev` 锁定基线（必须仍等于系统视图，否则说明上一轮会话没清干净、断言会失去意义），再用一份与目标应用无关的配置（`com.srx.test.monitor.trigger.json`）触发 reconcile，随后复用 43 的逐项一致性断言；结束时删除触发器配置。接管后追加一条覆盖挂载断言：在应用私有树里把源目录 bind 到 `/data/media/<user>/Android/data/<包名>/files/SrtOverlayBacked`（形状等价 HyperOS 每次下载把 `/data/apk-tmp/<pkg>/download` bind 到 `/data/media/<user>/Android/data/<pkg>/files/.siexternal`），要求经可见路径 `/storage/emulated/<user>/...` 读到的模块视图与 init 侧 `/data/media/<user>` 的视图逐项一致。bind 必须**建在 `/data/media/<user>` 写法上**：覆盖挂载表按该写法登记挂载点，建在 `/storage/emulated/<user>` 上只会遮蔽那个 FUSE 挂载自己的视图，f2fs 侧与覆盖表都看不到，断言就退化成验证不了改写。bind 还必须**在接入之后**才建——宿主会话的数据面是 `/data/media/<user>` 的非递归 bind 锚点，建会话那一刻定型，事后新增的覆盖挂载只能靠后端路径改写补偿；这条断言就是该补偿链的回归护栏（2026-11-17 真机：改写用的查询串丢了 `<user>` 段，覆盖表恒不命中，商店校验读不到刚下载的包，安装不发起）。

场景 43 用「通配放行整根」（`allowed_real_paths=["*"]`）让视图根由模块 FUSE 接管，同时根目录枚举逐条落到真实后端——只有走真实后端枚举，根级隐藏判据才会被触发（`.transforms` 泄漏的现场路径）。断言先用 `/storage/emulated/0` 的 `st_dev` 确认应用确实被模块会话接管（未接管时两侧天然一致，断言会空转），再要求视图根 `/storage/emulated` 上**只有一层**挂载（接入按「替换而非叠加」实现，叠加与基线不一致且让上层归属不可判定），然后逐项比对应用命名空间与系统视图的 `ls -a` 结果；`.SrtRootDotVisible` 是反向对照，防止把根级过滤写成「藏掉所有点条目」。视图根上提后用户根在视图里是 `<user>` 这一级，根级判据必须按归一后的存储相对路径判空，否则整条隐藏会被跳过（2026-11-14 回归）。配置变更触发 reconcile 后会再断言一次，保证内容与挂载层数都不随重挂变化。

场景 42 验证独占创建、二进制读写、追加、截断与零扩展、文件和非空目录改名、子孙路径与打开描述符在改名后的读写、旧路径重用、前缀相邻目录隔离、原子覆盖、覆盖/删除后的描述符读回及同名文件重建隔离。覆盖非空目录、移入自身子目录和删除非空目录必须被拒绝；`chmod`/`fchmod` 分别校验 `0440`/`0220` 的后端模式。

场景 42 先关闭测试应用的重定向，在原生共享存储上记录链接创建或拒绝结果，再启用场景配置。符号链接成功时校验 `readlink`、跟随读取和物理落点；只有未重定向对照与真实路径放行对照都返回 `EACCES` 时，其余路径才接受相同拒绝，且不得创建或泄漏链接。硬链接成功时校验后端落点、同一 inode 和内容；`EPERM` 必须由未重定向对照复现，`EACCES` 必须由两个对照复现，且均不得创建目标；其它错误均失败。各目标最终只保留 `complete.txt`、`metadata.txt`、`link-target.txt` 和创建成功的链接，由 root 校验物理落点及其余路径零残留。

服务用例以 `OBSERVED [...] app_status=PASS/FAIL` 保留 APP 的实际结果和错误细节，并将原始文本保存在产物目录的 `scenario-*-result.txt` 中。`PASS/FAIL [...] assertion=app_result` 表示该项 APP 结果是否符合断言；由调用方继续校验的结果先输出 `PENDING`。链接操作完成全部路由、对照和物理断言后，才输出 `PASS [file_symlink_boundary]` / `PASS [file_link_boundary]`，并以 `outcome=created` 或 `outcome=denied` 区分实际创建与拒绝边界通过；后者不代表验证过成功创建。`PASS/FAIL [scenario] id=N` 是整个场景的最终判定，错误、超时、残留或对照不符均不得通过。最终清理失败会输出 `FAIL [cleanup]` 并返回非零退出码；PowerShell 入口仅在场景和清理全部成功后输出 `ALL_SCENARIOS_PASSED`。

PowerShell 入口固定使用 UTF-8 输出，重定向到文件时不依赖宿主控制台代码页。设备命令跑在一条持久 `adb shell` 会话里（单条命令约 3 ms，一次性 `adb shell` 约 90 ms），会话退出时自动重建；shell 入口仍逐条调用 adb，只用于 CI/Linux。场景 40 的 shell 执行者探针经同一 FUSE 可见路径删除、重建目录，避免直删后端留下正目录项缓存；判定同时检查命令退出码、真实落点与沙箱落点，缺少真实目录不会被描述为已经路由到沙箱。

APP 将消息和元数据中的控制字符转义为 `\uXXXX`，避免诊断内容伪造结果行；每份结果以 `__SRT_RESULT_END__=N` 记录条数，随后以 `__SRT_RESULT_TOKEN__` 回传本次调用的 `result_token`，并在写入临时文件后原子重命名发布。采集器只接受严格晚于本次标记文件、调用令牌与用例标识匹配、条数相符且没有重复或额外行的完整结果；`all` 正常执行时必须包含全部 25 个独立用例，任一失败均使聚合断言失败。服务启动或聚合执行异常产生的单条 `FAIL [all]` 直接判失败，不等待超时；单条 `PASS [all]` 和混入聚合结果的致命错误记录均不接受。更新采集器时必须同步安装测试 APP。

文件列举失败不得按空目录处理。拒绝类文件用例捕获到异常时，只接受明确的访问拒绝；MediaStore 创建异常向调用方传播，单独返回 `null` 不能证明权限拒绝。`EIO`、`ENOENT` 和 `ENOSPC` 等错误均不能冒充拒绝成功。

场景脚本会同时检查测试 APP 视角和 root 视角的物理落点或拒绝结果；文件监控场景还会检查 `/data/adb/modules/storage.redirect.x/logs/file_monitor.log` 中的成功或失败记录。默认情况下，非文件监控场景会关闭 `file_monitor_enabled`，文件监控场景会显式开启它。

## 存储视图恢复专项回归

在支持 root ADB 或 KernelSU `su 0` 的模拟器上，使用 `build_native_tests.sh` 生成的 `storage-view-fixture`。该夹具只修改测试应用命名空间中的存储入口和别名。运行时保留应用 PID 和命名空间，通过正常的周期检查观察恢复；无需强制重挂或重启 MediaProvider。

```powershell
python .github/tests/run-storage-view-recovery.py --serial emulator-5554 --fixture build/test-flow/native/storage-view-fixture --output temp/storage-view-recovery # 保存各入口的观测和回执
```

| 模式 | 故障与对照 | 通过条件 |
|------|------------|----------|
| 默认共享 FUSE | 系统视图先就绪时分别在 0、5、30 秒后启用规则。已接入时依次覆盖、替换、移除挂载，并单独覆盖主入口或用户别名。 | 恢复后栈高为一、可达挂载与账本一致，读写落到沙盒。原先返回 `EACCES` 的别名仍拒绝访问，未知挂载保持原样。 |
| `--namespace-bind` | 从新应用进程的健康基线分别构造父入口覆盖、子 bind 丢失、重复覆盖和未知父树。 | 逐个入口用 `fdinfo.mnt_id` 确认可达层，并核对账本、实际文件和既有文件的元数据。挂载表中仍有被父入口遮住的旧记录不能证明恢复。 |

`--user <id>` 选择已安装测试应用的用户。共享 FUSE 模式还可指定 `--isolation-user <other-id>`，核对另一用户的进程、挂载和账本在故障期间保持稳定，且文件仍写入该用户自己的沙盒。

每个用户的解锁和存储就绪预算为 900 秒，存储授权与 AppOps 校验预算为 180 秒。启动测试服务后先记录同一进程的挂载，再验证基线写入；恢复观察预算默认 360 秒。输出目录保留原始 mountinfo、账本、应用结果和文件落点。单次写入成功只能证明该次 I/O 成功，不能替代挂载恢复证据。

## SAF 保存来源的人工复核

专属模拟器的 `picker` 扩展阶段分别检查取消、仅选择、写入及失效 URI。它使用系统选择器的无障碍控件，不把「已发出点击」当成「已收到选择结果」。需要核对实际设备的选择器和来源记录时，可按下面步骤人工验证：

1. 打开管理器 → 设置 → 备份 → 选择目录 → 点 `SAVE`；
2. 用 adb 读最近三条来源记录：

```text
adb -s <serial> shell "su -c 'grep -a identify_method=saf_provider /data/adb/modules/storage.redirect.x/logs/file_monitor.log | tail -3'"
```

期望：选择器返回目标时记录 `identify_method=saf_provider`、`op=saf_select`，实际写入另行核对。第三列是发起应用包名（不是
`com.google.android.documentsui`、不是 `-`），`caller_uid` 为该应用 UID。

不要用 `input tap` 驱动选择器：坐标依赖分辨率，且 `uiautomator` 会抢焦点导致点击
偶发失效。

## 手动运行用例

最小配置表示为测试 APP 开启完整隔离：

```powershell
$config = '{"users":{"0":{"enabled":true}}}'
adb -s $Serial shell "su -c 'mkdir -p /data/adb/modules/storage.redirect.x/config/apps'"
$config | adb -s $Serial shell "su -c 'cat > /data/adb/modules/storage.redirect.x/config/apps/me.fakerqu.test.storageredirect.json'"
adb -s $Serial shell am force-stop me.fakerqu.test.storageredirect
adb -s $Serial shell am start -W -n me.fakerqu.test.storageredirect/.MainActivity
```

运行默认回归用例：

```powershell
adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case all
```

常用单个用例：

```text
all
mediastore_query_image
mediastore_query_video
mediastore_query_audio
mediastore_query_file
mediastore_query_download
mediastore_query_read_only_image
mediastore_query_path_image
mediastore_query_path_video
mediastore_query_path_audio
mediastore_query_path_file
mediastore_query_path_download
mediastore_create_image
mediastore_create_video
mediastore_create_audio
mediastore_create_file
mediastore_create_download
mediastore_create_image_denied
mediastore_create_video_denied
mediastore_create_audio_denied
mediastore_create_file_denied
mediastore_create_download_denied
mediastore_read_image
mediastore_read_video
mediastore_read_audio
mediastore_read_file
mediastore_read_download
mediastore_write_image
mediastore_write_video
mediastore_write_audio
mediastore_write_file
mediastore_write_download
mediastore_delete_image
mediastore_delete_video
mediastore_delete_audio
mediastore_delete_file
mediastore_delete_download
mediastore_thumbnail_image
mediastore_thumbnail_video
file_list_dir
file_create
file_read
file_write
file_write_denied
file_delete
file_delete_denied
file_mkdir
file_mkdir_denied
file_rename
file_rename_denied
file_stat
file_access
file_readlink
file_truncate
file_truncate_denied
file_ftruncate
file_ftruncate_denied
file_chmod
file_chmod_denied
file_fchmod
file_fchmod_denied
file_link
file_link_denied
file_symlink
file_symlink_denied
```

File API 示例：

```powershell
adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case file_write --es file_path /storage/emulated/0/Download/SrtProbe/srt_ci_probe.txt --es payload "storage-redirect-test:file:manual" --es expected_payload "storage-redirect-test:file:manual"
```

拒绝类用例用于验证只读规则：

```powershell
adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case file_write_denied --es file_path /storage/emulated/0/Download/SrtReadOnly/write_denied.txt --es payload "blocked"

adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case file_rename_denied --es file_path /storage/emulated/0/Download/SrtReadOnly/srt_read_only_seed.txt --es target_file_path /storage/emulated/0/Download/SrtReadOnly/renamed.txt
```

MediaStore 读写类用例需要先运行对应 create 用例，从结果中的 `uri=` 取出 `content://...`，再作为 `media_uri` 传入：

```powershell
adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case mediastore_create_image

adb -s $Serial shell am start-foreground-service -n me.fakerqu.test.storageredirect/.TestService -a me.fakerqu.test.storageredirection.TEST_CASE --es test_case mediastore_read_image --es media_uri "content://media/external/images/media/12345"
```

支持参数：

| 参数 | 用途 |
| --- | --- |
| `media_uri` | MediaStore 读、写、删、缩略图用例的目标 URI。 |
| `file_path` | 文件读、写、删、创建、重命名源路径等用例的目标路径。 |
| `target_file_path` | `file_rename` / `file_rename_denied` 的目标路径。 |
| `file_dir` | 目录列表和 mkdir 类用例的目标目录。 |
| `file_name` | MediaStore 创建用例的文件名，或 `mediastore_query_path_*` / `mediastore_query_read_only_image` 用例用于定位目标行的文件名。 |
| `relative_path` | MediaStore 创建用例写入的相对目录，例如 `Download/SrtMonitor`；未传入时使用媒体类型默认目录。 |
| `keep_pending` | MediaStore 创建用例是否保留 `IS_PENDING=1`；支持 `1`、`true`、`yes`，用于创建后立即由同一测试 APP 继续读写 URI。 |
| `payload` | 写入内容。 |
| `expected_payload` | 读回校验内容。 |
| `expected_path` | `file_readlink` 的期望链接目标，或 `mediastore_query_path_*` / `mediastore_query_read_only_image` 的期望 cursor `DATA` 路径。 |
| `length` | `file_truncate` / `file_ftruncate` 的目标长度。 |
| `mode` | `file_access`、`file_chmod`、`file_fchmod` 的访问模式或权限模式；支持十进制、`0600` 八进制和 `0o600` 八进制写法。 |

## 查看结果和日志

### 测试产物落盘位置

测试流产生的宿主侧产物（场景结果文件 `scenario-*-result.txt`、诊断文件 `test-flow-*.txt`、`media-health.txt` 等）统一写入 `temp/test-flow/<启动时间戳>/`：

- 每次运行（完整回归、窄场景、单场景）各自创建一个独立的时间戳目录，同一天的多次运行互不覆盖；
- `run-android-test-flow.sh` 在启动时创建目录并通过 `SRT_ARTIFACT_DIR` 环境变量注入子脚本，场景脚本与诊断脚本共用同一目录；直接运行 `run-storage-redirect-scenarios.sh` 或 `run-storage-redirect-scenarios.ps1` 时由脚本自行创建；
- CI 的 `Upload test-flow artifacts` 步骤按 `temp/test-flow/**` 收集上传；
- 不得向仓库根目录或脚本当前目录新增产物落盘点（产物一律写入 `temp/test-flow/<时间戳>/`，`temp/` 已被 git 忽略，无需提交）。

设备侧结果文件可能出现在以下位置，场景脚本会自动查找：

```text
/sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result
/data/data/me.fakerqu.test.storageredirect/files/test_case_result
/data/media/0/Android/data/me.fakerqu.test.storageredirect/sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result
```

手动查看最近结果：

```powershell
$ResultPath = adb -s $Serial shell "su -c 'ls -t /sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result/result_*.txt /data/data/me.fakerqu.test.storageredirect/files/test_case_result/result_*.txt /data/media/0/Android/data/me.fakerqu.test.storageredirect/sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result/result_*.txt 2>/dev/null | head -1'"
adb -s $Serial shell "su -c 'cat $ResultPath'"
```

常用日志：

```powershell
# 测试 APP 日志
adb -s $Serial logcat -d -s StorageRedirectTest

# 模块相关 logcat
adb -s $Serial logcat -d -s StorageRedirect FileMonitorOp Stats srx_core

# 模块文件日志
adb -s $Serial shell "su -c 'echo ---running.log---; tail -120 /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null || true; echo ---app_status.log---; tail -120 /data/adb/modules/storage.redirect.x/logs/app_status.log 2>/dev/null || true; echo ---file_monitor.log---; tail -120 /data/adb/modules/storage.redirect.x/logs/file_monitor.log 2>/dev/null || true; echo ---media_provider_state.log---; tail -120 /data/adb/modules/storage.redirect.x/logs/media_provider_state.log 2>/dev/null || true'"
```

卡住或 ANR 时抓栈：

```powershell
adb -s $Serial shell pidof me.fakerqu.test.storageredirect
adb -s $Serial shell pidof com.android.providers.media.module
adb -s $Serial shell "su -c 'kill -3 <pid>'"
adb -s $Serial shell "su -c 'ls -t /data/anr/trace_* | head -1'"
adb -s $Serial pull /data/anr/trace_XX trace_storage_redirect.txt
```

## 判断失败归属

先按失败类型区分问题来源：

| 现象 | 优先怀疑 |
| --- | --- |
| `TestService` 未产出结果、脚本找不到结果文件、单个场景互相污染 | 测试 APP 或场景脚本隔离问题。 |
| `file_list_dir` 超时但文件实际存在 | 测试 APP 列目录方式、服务生命周期或 FUSE 状态污染。 |
| 直接 File API 写入路径落点错误 | `srx_core` 路径重定向、映射、放行或只读规则。 |
| `file_write_denied` / `file_mkdir_denied` 等拒绝类用例意外成功 | `srx_core` 只读规则或映射目标只读判断。 |
| `mediastore_read_*` 出现 `open failed: EAGAIN`、MediaProvider FUSE 线程卡住 | `srx_core` MediaProvider/系统代写读写回退链路。 |
| 脚本中后段场景失败，但单独 `-SkipBasicAll` 能过 | 前置 MediaStore 或服务卡住后的状态污染，先修根因再判断后续场景。 |

分类时不要只看测试 APP 的 PASS/FAIL。至少同时看：

- 结果文件中的失败用例和 metadata。
- `/data/adb/modules/storage.redirect.x/logs/running.log` 中的 redirect/open/read-only 日志。
- 目标路径在 `/data/media/0` 和 `/data/media/0/Android/data/me.fakerqu.test.storageredirect/sdcard` 下的实际落点。
- MediaProvider 是否有 ANR 或 FUSE 工作线程堆积。

## 修改目标与重启

| 修改目标 | 需重启 | 备注 |
| --- | --- | --- |
| 测试 APP | 否 | `adb install -r` 后 force-stop 再启动即可。 |
| SRX 模块 .so / daemon | 是 | 重新打包 zip 并 `ksud module install`，重启后生效。 |
| SRX 应用配置 JSON | 通常否 | 配置热重载会生效；已运行目标 APP 建议 force-stop 后重启。 |
| 全局设置 `fuse_fix_enabled` | 建议是 | MediaProvider FUSE 状态可能需要重启进程或设备才完全刷新。CI 模拟器显式设置 `SRT_FUSE_FIX_ENABLED=false`，只验证配置属性和函数判据；只有 MediaProvider 实际加载 `libfuse_jni` 且 Hook 安装成功，才可宣称 native 修复生效。 |

## 常见问题排查

### APP 无法打开或启动超时

1. 检查模块是否出现重复目录：

   ```powershell
   adb -s $Serial shell "su -c 'ls /data/adb/modules/ | grep storage | od -c'"
   ```

   正常只应有一个 `storage.redirect.x`。如果出现带 `\r` 的重复目录，按下面“模块目录出现重复”处理。

2. 检查模块运行状态：

   ```powershell
   adb -s $Serial shell "su -c 'ps -A | grep srx_daemon'"
   adb -s $Serial shell "su -c 'cat /data/adb/modules/storage.redirect.x/module.prop'"
   adb -s $Serial shell "su -c 'cat /data/adb/modules/storage.redirect.x/.boot_ok 2>/dev/null || true; ls /data/adb/modules/storage.redirect.x/logs/boot_*.marker 2>/dev/null | tail -1 || true'"
   ```

3. 临时删除测试 APP 配置，判断是否是模块 hook 影响 APP 启动：

   ```powershell
   adb -s $Serial shell "su -c 'rm -f /data/adb/modules/storage.redirect.x/config/apps/me.fakerqu.test.storageredirect.json'"
   adb -s $Serial shell am force-stop me.fakerqu.test.storageredirect
   adb -s $Serial shell am start -W -n me.fakerqu.test.storageredirect/.MainActivity
   adb -s $Serial shell ps -A | findstr storageredirect
   ```

### 服务用例无响应或超时

1. 先停止测试 APP，清理结果目录后重跑：

   ```powershell
   adb -s $Serial shell am force-stop me.fakerqu.test.storageredirect
   adb -s $Serial shell "su -c 'rm -rf /sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result /data/data/me.fakerqu.test.storageredirect/files/test_case_result /data/media/0/Android/data/me.fakerqu.test.storageredirect/sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result'"
   ```

2. 确认前台服务启动日志：

   ```powershell
   adb -s $Serial logcat -d -s StorageRedirectTest ActivityManager
   ```

3. 如果卡在 MediaStore 用例，抓 MediaProvider 栈并查看 FUSE 线程是否卡在 native `read`。

4. 全量场景**每个**用例都 `result_timeout`、但手动 `am start-foreground-service` 立刻能写出结果时，先怀疑设备上装的是旧测试 APP：结果校验要求文件里带 `__SRT_RESULT_TOKEN__` / `__SRT_RESULT_END__` 行（token 协议加入后才是这个格式），旧 APK 只写 `PASS`/`FAIL` 行，脚本会判成超时。核对办法：

   ```powershell
   adb -s $Serial shell "su -c 'cat /sdcard/Android/data/me.fakerqu.test.storageredirect/files/test_case_result/result_current.txt'"
   adb -s $Serial shell dumpsys package me.fakerqu.test.storageredirect | Select-String lastUpdateTime
   ```

   结果文件没有 token 行就重装：`.\gradlew.bat :storageRedirectTestApp:assembleDebug` → `adb install -r -g tests/storage-redirect-test/app/build/outputs/apk/debug/storageRedirectTestApp-debug.apk`（签名变更被拒时先 `adb uninstall`）。

### 模块目录出现重复

**现象**：`ls /data/adb/modules/` 显示两个 `storage.redirect.x` 目录，其中一个实际名称带 `\r`。

**原因**：Windows 下错误打包 zip 时 `module.prop` 使用 CRLF，`ksud` 把 `\r` 读进了 module id。

**修复**：

```powershell
adb -s $Serial shell "su -c 'find /data/adb/modules -maxdepth 1 -name \"*redirect*\" -exec stat -c \"%i %n\" {} \;'"
adb -s $Serial shell "su -c 'find /data/adb/modules -maxdepth 1 -inum <inode> -exec rm -rf {} \;'"
```

之后用 `scripts/build-local-module.ps1` 或 CI 同款脚本重新打完整 zip。

### `ksud module install` 报目录或缺少 arm64-v8a.so

不要用目录安装模块，也不要用 PowerShell `Compress-Archive` 直接打包。应使用 `scripts/build-local-module.ps1` 生成 store/no compression zip，再安装，避免设备侧安装器在部分环境中把脚本条目解成 0 字节：

```powershell
adb -s $Serial push build\test-flow\assets\storage.redirect.x-v<version>-arm64-v8a.zip /data/local/tmp/storage.redirect.x-local.zip
adb -s $Serial shell "su -c 'rm -rf /data/adb/modules_update/storage.redirect.x'"
adb -s $Serial shell "su -c '/data/adb/ksu/bin/ksud module install /data/local/tmp/storage.redirect.x-local.zip'"
```

如果安装器输出 `Module installed successfully!` 和 `reboot required`，说明 zip 已被接受；之后即使宿主机 ADB server 短暂断开，也应先恢复 ADB 并继续重启验证。

### 安装成功后 ADB server 断开

这通常是宿主机 ADB server 临时断开，不代表模块安装失败：

```powershell
adb devices
adb reboot
adb wait-for-device
adb shell 'while [ x$(getprop sys.boot_completed) != x1 ]; do sleep 1; done; echo booted'
adb shell "su -c 'cat /data/adb/modules/storage.redirect.x/module.prop'"
```

如 `adb devices` 无法恢复：

```powershell
adb kill-server
adb start-server
adb devices
```

### 图库类 APP 仍能看到相册

`StorageRedirectTest` 主要验证模块回归路径。排查第三方图库类 APP 时，仍需区分文件挂载隔离和 MediaStore 查询链路：

```powershell
adb -s $Serial shell "su -c 'cat /data/adb/modules/storage.redirect.x/config/apps/<package>.json'"
adb -s $Serial shell "su -c 'cmd package list packages -U | grep <package>'"
adb -s $Serial shell "su -c 'logcat -c'"
adb -s $Serial shell am force-stop <package>
# 手动打开目标 APP 并进入相册页后：
adb -s $Serial logcat -d -s SRX StorageRedirect | findstr /i "<package> MediaProvider java hook java query java cursor java open DCIM Camera"
```

如果目标配置里存在 `allowed_real_paths`，例如 `DCIM`、`Pictures`、`Android`，看到或写入这些路径是符合配置的，不应误判为 MediaProvider hook 失败。

### KernelSU 设备上 `su <uid>` 探针被拒：先查补充组，不是 SELinux

**现象**：KernelSU 真机上执行 `su 10371 sh -c 'ls /storage/emulated/0'`（10371 为测试 APP 的 uid）报 `Permission denied`，容易误判为「ksu 域不能切到应用域」的 SELinux 拦截，进而想去 patch sepolicy。

**实测归因**（2026-11-03，Android 16 KernelSU 真机，测试 APP uid=10371）：

- `su 10371 id` 本身成功，uid/gid 正确，上下文保持 `u:r:ksu:s0`，不做域切换；`dmesg` 中没有任何 ksu 相关 AVC。
- `/data/data/me.fakerqu.test.storageredirect` 可以正常读写（ksu 域放行 + DAC uid 匹配）。
- 真正的拒绝点在 DAC：`/storage/emulated/0` 是 MediaProvider FUSE，属组 `everybody(9997)`、模式 `drwxrws---`；真实应用进程的补充组包含 `9997`（见 `/proc/<pid>/status` 的 `Groups` 行），而 `su <uid>` 默认丢弃全部补充组，只保留主组，于是被拒。

**解法**：不需要改任何 sepolicy，用 ksud su 的 `-g`/`-G` 把应用进程的组补回来即可：

```powershell
# 一次性质询组列表（以设备上实际值为准，随应用权限变化）
adb -s $Serial shell "su 0 sh -c 'grep Groups /proc/$(pidof me.fakerqu.test.storageredirect)/status'"

# 带 -Z 时连 SELinux 上下文（含 MLS 类别）都对齐真实应用进程；上下文取自 /proc/<pid>/attr/current
adb -s $Serial shell "su 10371 -Z 'u:r:untrusted_app_32:s0:c115,c257,c512,c768' -g 10371 -G 9997 -G 3003 -G 20371 -G 50371 -G 99909997 sh -c 'id; ls /storage/emulated/0'"
```

注意 `-Z` 不带 MLS 类别时（如 `u:r:untrusted_app_32:s0`），访问 `/data/data/<pkg>` 会被 mlsconstrain 拦；要么带完整类别，要么干脆留在 ksu 域。

**明确的能力边界**：探针进程运行在 adb shell 的挂载命名空间里，看不到模块注入应用进程的 per-app 挂载/FUSE 会话，因此**不能用它验证重定向落点或只读拦截**——这些仍以场景脚本的 root 视角、测试 APP 结果文件和 `/proc/<pid>/mountinfo` 为准（见 `run-storage-redirect-scenarios.sh` 顶部关于 `run-as` 探针的注释，结论同样适用于本节）。它只适合验证「默认视图下 uid/组/SELinux 层面的访问控制」，例如归因某个 EACCES 是否与模块无关。
