<!-- quality-allow(chinese-language): 头部为居中排版 HTML 块，结构性标签与徽章为机器元素。 -->
<div align="center">
  <img src="assets/logo.png?v=2" width="128" alt="Storage Redirect X 标志"/>
  <!-- quality-allow(chinese-language): Storage Redirect X 为产品名，标题保留原名。 -->
  <h1>Storage Redirect X</h1>
  <p><b>一套面向 Android 的存储重定向方案 —— 让应用的存储访问回到它该在的地方。</b></p>
  <p>
    <a href="https://github.com/z1298808165/Storage-redirection-X-Public/releases/latest"><img src="https://img.shields.io/badge/dynamic/json?url=https%3A%2F%2Fraw.githubusercontent.com%2Fz1298808165%2FStorage-redirection-X-Public%2FSRX-R%2Fupdate.json&query=%24.stable.title&style=flat-square&label=%E6%AD%A3%E5%BC%8F%E7%89%88" alt="正式版"/></a>
    <a href="https://z1298808165.github.io/Storage-redirection-X-Public/ci-latest.html"><img src="https://img.shields.io/badge/dynamic/json?url=https%3A%2F%2Fraw.githubusercontent.com%2Fz1298808165%2FStorage-redirection-X-Public%2FSRX-R%2Fupdate.json&query=%24.beta.title&style=flat-square&label=CI%20%E6%9E%84%E5%BB%BA" alt="CI 构建"/></a>
    <!-- quality-allow(chinese-language): 平台徽章为 shields 机器标签，保留英文。 -->
    <a href="https://github.com/z1298808165/Storage-redirection-X-Public/releases"><img src="https://img.shields.io/badge/Android-13%20--%2017-blue?style=flat-square" alt="Android 13-17"/></a>
    <a href="#下载与安装"><img src="https://img.shields.io/badge/Root-Magisk%20%7C%20KernelSU-red?style=flat-square" alt="Root"/></a>
    <a href="#下载与安装"><img src="https://img.shields.io/badge/Zygisk-%E7%8E%AF%E5%A2%83%E5%BF%85%E9%9C%80-orange?style=flat-square" alt="Zygisk"/></a>
    <!-- quality-allow(chinese-language): 协议徽章为 shields 机器标签，保留英文。 -->
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--or--later-green?style=flat-square" alt="License"/></a>
    <!-- quality-allow(chinese-language): 贡献者徽章为 shields 机器标签，保留英文。 -->
    <a href="https://github.com/z1298808165/Storage-redirection-X-Public/graphs/contributors"><img src="https://img.shields.io/github/contributors/z1298808165/Storage-redirection-X-Public?style=flat-square&label=%E8%B4%A1%E7%8C%AE%E8%80%85" alt="Contributors"/></a>
  </p>
</div>



---

Storage Redirect X 是一个 Zygisk 模块，负责文件系统重定向、MediaProvider query hook、系统媒体服务代写路径处理和路径过滤。通过共享宿主 FUSE 与 mount namespace 双后端，把应用在公共存储的读写改写到应用私有目录，同时保留配置模板、备份还原、文件监视与管理界面等完整配套。

> **本仓库是深度定制版。** 基于原作者在正式开源前提供的早期源码，并在此基础上进行了大量功能性修改。改动范围远超常规 PR 所能覆盖，与原作者后续开源的 [正式版本](https://github.com/Kindness-Kismet/Storage-redirection-X-Public) 存在较大差异，因此作为个人深度定制分支独立维护，不适合直接向原仓库发起 Pull Request。

## ✨ 功能特性

- **🗂 完整隔离重定向** —— 应用在公共存储的写入默认进入应用私有沙盒，公共目录不再被乱写。
- **🎯 精准路径映射** —— 公共路径与应用私有目录（含 `/data/data`、`/data/user` namespace 路径）之间按需互相映射，支持嵌套映射链与 `*`、`?` 通配。
- **🔓 真实路径放行** —— `allowed_real_paths` 按需恢复真实目录，支持 `!` 排除规则。
- **🧭 视图口径与系统一致** —— 模块接管后根目录的条目集合与系统 MediaProvider 视图逐项一致：不暴露 `.transforms`、`.picker_transcoded` 等内部目录，也不返回 `.`/`..`。
- **🔒 只读保护** —— 指定目录保持可读、禁止写入，映射入口同样继承只读语义。
- **⚙️ 双存储后端** —— FUSE 优先：能力可用时整棵存储视图根由共享宿主 FUSE 接管，映射、通配、沙盒与只读全部在策略层逐请求判定；能力不可用或该应用接入失败时回落 mount namespace。
- **📝 文件监视** —— 记录应用与系统代写链路的文件操作、发起应用与最终落点，支持按应用与操作过滤。
- **🧩 配置模板** —— 保存、复用、批量应用一整份应用配置，配置修改热重载。
- **💾 备份还原** —— 在管理 App 中导出或还原 `.srxbak.zip` 单文件备份。
- **🆕 新装应用自动重定向** —— 安装新应用后按模板自动完成配置。
- **🖥 原生管理 App** —— 界面风格可在 **Miuix / COUI** 之间切换：Miuix 支持强调色与动态取色，COUI 使用原生 ColorOS 色板；底栏提供经典贴边、悬浮胶囊（Miuix 下为 HyperOS 4 玻璃，COUI 下为 COUI 悬浮胶囊）和 iOS 液态玻璃三档，图标与闪屏配色跟随主题。

## 🧭 两种工作模式

| | **完整隔离模式** | **仅映射模式** |
| --- | --- | --- |
| 适用场景 | 减少应用在公共目录乱写 | 只改写指定目录，其余保持原样 |
| 未命中规则的行为 | 进入应用沙盒 | 保持真实路径 |
| 放行规则 `allowed_real_paths` | 有效，支持 `!` 排除 | 无需配置（本来就放行） |
| 局部沙盒 `sandboxed_paths` | 不适用 | 可选，命中后仍进沙盒 |
| 路径映射 `path_mappings` | 有效 | 有效，优先级最高 |

## 📥 下载与安装

**支持的版本：Android 13 ~ 17**。

**环境要求：已解锁 Bootloader 并获取 Root，且具备可用的 Zygisk 环境。** 本模块不支持无 Root 环境。

| 管理器 | Zygisk 环境 |
| --- | --- |
| Magisk | 在 Magisk 设置中开启内置「Zygisk」，或刷入 Zygisk Next 替代 |
| KernelSU | 刷入 [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext)（推荐） |

| 文件 | 说明 |
| --- | --- |
| `storage.redirect.x-v<版本>.zip` | 模块刷入包，在管理器中刷入 |
| `storage-redirect-x-manager-v<版本>.apk` | 管理 App，刷入模块后按需安装 |

**正式版**

1. 前往 [Releases](https://github.com/z1298808165/Storage-redirection-X-Public/releases) 下载模块 ZIP 和管理 APK。
2. 确认 Zygisk 环境就绪后，在 Magisk / KernelSU 管理器中刷入模块，重启设备。
3. 安装并打开管理 App，为需要的应用配置重定向。

**CI 测试版**

1. 前往 [Releases](https://github.com/z1298808165/Storage-redirection-X-Public/releases) 中以 `ci-build-*` 为标签的 Pre-release（例如「CI Build 1.2.60-ci.50」），下载模块 zip 与管理 APK。
2. 刷入与升级方式同上；更新日志见 Release 说明。

**检查更新**：在管理 App「关于」页点击检查更新，或直接关注本仓库 Releases。

## 🚀 快速上手

为应用创建 `/data/adb/modules/storage.redirect.x/config/apps/<包名>.json`：

```json
{
  "users": {
    "0": {
      // quality-allow(chinese-language): enabled 为配置字段名，最小示例保留原文。
      "enabled": true
    }
  }
}
```

这份最小配置会让应用进入完整隔离模式：除明确放行或映射的路径外，其余 `/storage/emulated/<用户>/` 下的访问都会进入应用沙盒。也可以在管理 App 中直接勾选启用，无需手写配置。

修改配置后推荐在模块操作里执行「重载重定向」，或通过管理应用保存配置触发热重载。

## 📖 详细文档

> **使用前建议阅读**：[运行时配置说明](docs/runtime-configuration.md) · [排障说明](docs/troubleshooting.md)

| 文档 | 内容 |
| --- | --- |
| [运行时配置说明](docs/runtime-configuration.md) | 全部配置字段与语义 |
| [设备侧测试说明](docs/device-testing.md) | 测试流场景与本地验证 |
| [构建流程](docs/build-process.md) | 版本号规则与构建链路 |
| [构建环境](docs/build-environment.md) | 本地开发环境搭建 |
| [管理 App 应用清单](docs/app-inventory.md) | RootService 查询、用户身份校验与首屏快照 |
| [模块打包](docs/module-packaging.md) | 刷入包内容与结构 |
| [存储后端架构](docs/storage-backend.md) | FUSE 优先后端选择、共享宿主维护边界与失效判别 |
| [文件监视记录字段](docs/monitor-record-fields.md) | `file_monitor.log` 字段表、`action` 取值与意图归类 |
| [eBPF 文件访问采集](docs/ebpf-file-monitor.md) | 文件监视的 syscall 级后端：作用、相对 inotify 的优势与已知限制 |
| [共享宿主 FUSE 架构设计](docs/shared-fuse-daemon-architecture.md) | 共享 FUSE 会话的设计、失效窗口分析与落地边界 |
| [上游 Hook 依赖说明](docs/upstream-hook-dependencies.md) | native hook 能力的上游依赖 |

以下章节保留完整配置细节，点击展开：

<details>
<summary><b>🗺 映射是如何工作的</b></summary>

假设应用包名是 `com.example`，用户是 `0`。开启重定向后，默认重定向根目录是：

```text
/storage/emulated/0/Android/data/com.example/sdcard
```

默认情况下，应用访问：

```text
/storage/emulated/0/DCIM/MyApp/a.jpg
```

会落到：

```text
/storage/emulated/0/Android/data/com.example/sdcard/DCIM/MyApp/a.jpg
```

在默认重定向基础上，模块按以下优先级处理例外规则：

| 优先级 | 规则 | 行为 |
| --- | --- | --- |
| 1 | `read_only_paths` 写入保护 | 命中未被排除规则覆盖的只读目录时，写入返回只读文件系统错误；读取继续按后续规则处理。 |
| 2 | `path_mappings` | 按最长前缀匹配，把虚拟路径改写到指定真实路径。 |
| 3 | `mapping_mode_only` + `sandboxed_paths` | 仅映射模式下，命中 `sandboxed_paths` 的路径仍进入应用沙盒。 |
| 4 | `mapping_mode_only` 未命中 | 仅映射模式下，未命中映射和局部沙盒规则的路径保持原样。 |
| 5 | `allowed_real_paths` 中的 `!` 排除规则 | 完整隔离模式下，命中排除规则的路径重新进入应用沙盒。 |
| 6 | `allowed_real_paths` | 完整隔离模式下，命中后恢复同路径真实目录，不走默认重定向目录。 |
| 7 | 默认重定向 | 完整隔离模式下，其余存储路径进入默认重定向根目录。 |

用户输入的相对路径会先拼接到当前用户目录：

- 当前用户是 `0` 时，`DCIM/MyApp` 会解析为 `/storage/emulated/0/DCIM/MyApp`。
- 当前用户是 `10` 时，同样配置会解析为 `/storage/emulated/10/DCIM/MyApp`。

`path_mappings` 示例：

```text
映射规则：DCIM/MyApp -> Pictures/MyApp
输入路径：/storage/emulated/0/DCIM/MyApp/a.jpg
输出路径：/storage/emulated/0/Pictures/MyApp/a.jpg
```

若未命中任何规则且处于完整隔离模式：

```text
输入路径：/storage/emulated/0/Download/a.txt
输出路径：/storage/emulated/0/Android/data/com.example/sdcard/Download/a.txt
```

若命中 `allowed_real_paths`：

```text
允许路径：Download/Public
输入路径：/storage/emulated/0/Download/Public/a.txt
输出路径：保持不变
```

`allowed_real_paths` 和 `path_mappings` 可以同时存在。路径映射优先级更高，所以允许 `DCIM` 同时映射 `DCIM/MyApp -> Pictures/MyApp` 时，`DCIM` 下其他内容走真实路径，`DCIM/MyApp` 走映射目标；同一路径既允许又映射时，最终走映射目标。

启用重定向时，当前应用自己的 `Android/data/<包名>`、`Android/media/<包名>` 和 `Android/obb/<包名>` 子树默认保持真实路径。这是应用私有目录的系统语义，不等同于把整个 `Android` 目录加入 `allowed_real_paths`；其它应用包名的私有目录仍按正常规则处理。其中 `Android/media/<包名>` 子树在 MediaProvider 侧保留系统原生的共享语义：同用户的其它应用访问该子树不会被按属主拒绝（插件、管理器等跨应用读取媒体与配置的场景依赖这一点）；`Android/data/<包名>` 与 `Android/obb/<包名>` 仍按属主私有语义校验。系统代写属主修复只调整 owner 并保留原生 gid；升级后的存量迁移只恢复 Android/data 下受限私有目录的 `ext_data_rw`（1078）组，不会把文件或共享媒体子目录统一改成 `media_rw`（1023）。

#### 任意路径映射

`path_mappings` 的请求路径和目标路径分别独立解析，既可以填写相对共享存储路径，也可以填写受支持的绝对路径。因此可以把公共存储、`Android/data|media|obb/<包名>` 下的应用私有目录，以及 `/data/user/<用户>/<包名>/...`、`/data/data/<包名>/...` 等应用私有 namespace 路径按需互相映射。这里的"任意"是指在路径校验和当前应用 mount namespace 可见范围内任意组合，并不表示可以越过 namespace 或访问任意系统路径。

应用私有根目录本身不作为映射入口，但其子路径仍支持通配映射，例如 `Android/data/com.example.app/file/* -> Download/AAA`；已有私有子目录在元数据准备阶段保留属主和权限；包名根仍有初始化处理，不表示所有历史权限均已自动恢复。

例如，以下规则覆盖公共路径到应用私有目录、应用私有目录到公共路径，以及 `/data/data` 历史别名：

```json
{
  "path_mappings": {
    "Download/导入": "/data/user/0/<包名>/files/导入",
    "/data/user/0/<包名>/files/导出": "Download/导出",
    "/data/data/<包名>/code_cache": "Android/media/<包名>/cache"
  }
}
```

相对请求路径按当前用户的共享存储根解析；绝对路径按应用自身的 mount namespace 解析。映射仍受路径安全校验、循环检测和最大映射链深度限制。

</details>

<details>
<summary><b>🛠 手动配置</b></summary>

设备上的配置目录：

```text
/data/adb/modules/storage.redirect.x/config/
├─ global.json
├─ templates.json
└─ apps/
   └─ <包名>.json
```

配置支持多用户，每个用户对应 `users.<userId>`。常见用户 id 是主用户 `0`，工作资料或多开用户可能是 `10`、`11` 等。应用列表页的用户切换器会按所选用户重新读取该用户安装的应用，并按该用户视角区分用户应用与系统应用；切换用户会清空上一轮的批量选择并回到列表顶部。

#### 全局配置 `global.json`

```json
{
  "file_monitor_enabled": true,
  "fuse_fix_enabled": true,
  "storage_backend_mode": "auto",
  "verbose_logging_enabled": false,
  "auto_enable_redirect_for_new_apps": false,
  "auto_enable_new_apps_template_id": "",
  "app_config_auto_save": false
}
```

- `file_monitor_enabled`：启用文件创建监控；普通应用由 `srx_daemon` 在进程外监控隔离目录、放行真实路径和路径映射目标，`read_only_paths` 也会被纳入 daemon 监控。普通应用不安装进程内 PLT hook，因为不同应用的 native/图形/加固运行时兼容性不可控，安装后可能导致应用无法打开或闪退；真实 MediaProvider/FUSE 服务端仍使用 hook 保留调用方识别。DownloadProvider、ExternalStorageProvider、MTP、DocumentsUI、PhotoPicker 和厂商文件管理 UI 不再安装进程内 PLT hook，避免安装应用、设置、文件管理器和导出日志等系统存储链路被卡住。缺失、格式错误或不可读时，默认值为 `false`。
- `fuse_fix_enabled`：启用 SRX 内置 FuseFixer-compatible 保护，用于处理 MediaProvider/FUSE 路径检查中的默认可忽略 Unicode 码点。命中后先清理路径，再按清理结果执行系统原生属主判定；普通应用清理后命中裸 `Android/data`、`Android/obb` 时直接拒绝，该零宽形态不安装 BPF backing。系统 UID 与 FuseDaemon 自身 UID 保持 AOSP 原判定。MediaProvider 加载 `libfuse_jni` 且 Hook 安装成功时，该保护统一作用于所有调用方，不依赖目标应用是否开启重定向；只映射 `libappfuse` 且未加载 `libfuse_jni` 的平台不生效。缺失、格式错误或不可读时，默认值为 `true`。
- `storage_backend_mode`：保留为配置格式字段，运行时固定为 `auto`。native 根据设备能力、失败预算与共享宿主会话健康状态选择共享宿主 FUSE 或 mount namespace（per-app scoped FUSE 已退役）；旧版 `fuse_daemon_redirect_enabled` 不再读取，管理端和测试流也始终写入 `auto`。实际选择会记录为 `backend_effective` 并随诊断日志导出。
- `verbose_logging_enabled`：启用详细日志；打开后立即输出普通 Rust/Java 日志并启动 `running.log`、`media_provider_state.log`、`app_status.log` 等诊断采集，关闭后立即停止这些记录。文件监视记录和概览页的轻量运行时生效计数不受该开关影响。缺失、格式错误或不可读时，默认值为 `false`。
- `auto_enable_redirect_for_new_apps`：通过 Zygisk 在 `system_server` 注册系统包事件接收器；收到新的第三方用户应用安装事件并完成 PackageManager 校验后，自动为该应用生成仅开启重定向的默认配置。卸载应用时其配置会被置回 disabled 并保留文件（不丢用户自定义规则），同时留伴生标记；重装触发的安装事件会先据此把配置恢复为 enabled 再走自动开启，因此卸载重装的应用能自动恢复开启，用户手工关闭的配置不受影响。模块会维护 `/data/adb/modules/storage.redirect.x/config/auto_new_apps_baseline` 作为基线，避免升级、重启或重复事件把旧应用误判为新应用。缺失、格式错误或不可读时，默认值为 `false`。
- `auto_enable_new_apps_template_id`：新应用自动重定向启用时使用的配置模板 ID。为空时使用仅开启重定向的默认配置。
- `app_config_auto_save`：控制管理 App 的应用配置页是否在每次配置操作结束后自动保存。缺失、格式错误或不可读时，默认值为 `false`，即仍需点击保存按钮。

#### 应用配置 `apps/<包名>.json`

完整配置示例：

```json
{
  "users": {
    "0": {
      "enabled": true,
      "mapping_mode_only": false,
      "allowed_real_paths": [
        "Download/Public",
        "!Download/Public/tmp"
      ],
      "sandboxed_paths": [
        ".xlDownload"
      ],
      "read_only_paths": [
        "Documents/MyApp"
      ],
      "path_mappings": {
        "DCIM/MyApp": "Pictures/MyApp",
        "Download/Cache": "Android/media/com.example/cache"
      }
    }
  }
}
```

字段说明：

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `enabled` | bool | `true` | 是否启用当前用户的重定向配置。配置文件中存在该用户但未写此字段时会按启用处理。 |
| `mapping_mode_only` | bool | `false` | 仅映射模式。启用后不再执行完整沙盒 fallback，只应用 `path_mappings` 和 `sandboxed_paths`。 |
| `allowed_real_paths` | string array | `[]` | 完整隔离模式下的真实路径放行列表，命中后保持原路径。支持 `!` 排除规则，普通放行和排除规则都可使用 `*`、`?` 通配符；自动模式按设备能力选择精确 FUSE 或 namespace 回退。 |
| `excluded_real_paths` | string array | `[]` | 旧版兼容字段。读取时会并入 `allowed_real_paths` 的 `!` 排除规则；新配置建议直接写 `allowed_real_paths`。 |
| `sandboxed_paths` | string 或 string array | `[]` | 仅映射模式下的局部沙盒路径，命中后仍进入应用沙盒。 |
| `read_only_paths` | string 或 string array | `[]` | 只读模式目录。支持具体相对目录、`!` 排除前缀以及 `*`、`?` 通配符；运行时读取会按真实路径放行并禁止写入。 |
| `path_mappings` | object 或 array | `{}` | 路径映射规则，把请求路径改写到目标路径；源和目标都支持相对共享存储路径或受支持的绝对 namespace 路径。 |

`path_mappings` 推荐写成对象：

```json
{
  "path_mappings": {
    "DCIM/MyApp": "Pictures/MyApp"
  }
}
```

也兼容数组形式：

```json
{
  "path_mappings": [
    {
      "request_path": "DCIM/MyApp",
      "final_path": "Pictures/MyApp"
    }
  ]
}
```

#### 最小可用样板

```json
{
  "users": {
    "0": {
      "enabled": true
    }
  }
}
```

这个配置会让应用进入完整隔离模式：除明确放行或映射的路径外，其余 `/storage/emulated/<user>/` 下的访问都会进入应用沙盒。

#### 多用户样板

```json
{
  "users": {
    "0": {
      "enabled": true,
      "allowed_real_paths": ["Download/OwnerOnly"]
    },
    "10": {
      "enabled": true,
      "mapping_mode_only": true,
      "sandboxed_paths": [".xlDownload"],
      "path_mappings": {
        "Movies/Input": "Movies/WorkMapped"
      }
    }
  }
}
```

#### 手动改配置后如何生效

- 推荐：在模块操作里执行 `重载重定向`，或通过管理应用保存配置。
- 备选：手动停止目标应用、重启相关媒体服务进程，或直接重启设备。
- 只修改 `/data/adb/modules/storage.redirect.x/config/apps/*.json` 通常不需要刷入模块；管理 App 保存配置或批量应用模板后会触发配置热重载，但已运行进程可能仍需要重启后才完全使用新配置。

</details>

<details>
<summary><b>📌 功能使用说明</b></summary>

#### 完整隔离模式

默认模式是完整隔离模式，即 `mapping_mode_only=false`。适合希望减少应用在公共目录乱写的场景。

```json
{
  "users": {
    "0": {
      "enabled": true,
      "allowed_real_paths": ["Download/Public"],
      "path_mappings": {
        "DCIM/MyApp": "Pictures/MyApp"
      }
    }
  }
}
```

行为总结：

- 命中 `path_mappings`：改写到映射目标。
- 命中 `allowed_real_paths`：保持真实路径。
- 命中 `allowed_real_paths` 中的 `!` 排除规则：进入应用沙盒。
- 当前应用自己的 `Android/data|media|obb/<包名>` 子树：保持真实路径。
- 其他路径：进入 `/storage/emulated/<user>/Android/data/<package>/sdcard/...`。

#### 仅映射模式 `mapping_mode_only`

仅映射模式适合"只想改写几个目录，不想把整包存储访问隔离"的场景。

```json
{
  "users": {
    "0": {
      "enabled": true,
      "mapping_mode_only": true,
      "path_mappings": {
        "DCIM/Camera": "Pictures/CameraBackup"
      }
    }
  }
}
```

行为总结：

- 命中 `path_mappings`：改写到映射目标。
- 未命中映射：保持原路径，不进入默认应用沙盒。
- `allowed_real_paths` 在这个模式下不再承担放行意义，因为未命中映射本来就会放行。

#### 局部沙盒路径 `sandboxed_paths`

`mapping_mode_only=true` 时，如果某些应用仍会在存储根目录创建杂乱目录，可以用 `sandboxed_paths` 指定这些路径继续进入应用沙盒。

```json
{
  "users": {
    "0": {
      "enabled": true,
      "mapping_mode_only": true,
      "sandboxed_paths": [".xlDownload"],
      "path_mappings": {
        "Download/DLManager": "Download/第三方下载/DLManager"
      }
    }
  }
}
```

`sandboxed_paths` 支持字符串或字符串数组：

```json
{
  "sandboxed_paths": ".xlDownload"
}
```

```json
{
  "sandboxed_paths": [".xlDownload", "Tencent/MicroMsg"]
}
```

映射优先级高于 `sandboxed_paths`。如果同一路径既命中 `path_mappings` 又命中 `sandboxed_paths`，最终走映射目标。

#### 只读模式 `read_only_paths`

`read_only_paths` 用来把某些真实目录保持可读但禁止写入。管理 App 会把它做成独立的"只读模式"开关和路径区域；打开后只读路径写入 `read_only_paths`，不会混入"允许路径"列表展示。

```json
{
  "users": {
    "0": {
      "enabled": true,
      "read_only_paths": ["Documents/MyApp"]
    }
  }
}
```

- 普通应用不因为只读配置安装 PLT hook；这是稳定性约束，避免普通应用因 native/图形/加固运行时兼容问题出现无法打开或闪退。运行时通过应用 mount namespace 对目标目录做只读 bind mount。
- 真实 MediaProvider/FUSE 服务端仍在现有系统 writer hook 链路里判断调用方配置；DownloadProvider、ExternalStorageProvider、MTP、DocumentsUI、PhotoPicker 和厂商文件管理 UI 不进入进程内 PLT hook 链路；写入只读目录会返回 `EROFS`。
- `Android/data/<包名>`、`Android/media/<包名>`、`Android/obb/<包名>` 属于应用私有外部存储。挂载恢复使用系统 FUSE 锚点，并保留已有子目录元数据；包名根仍有初始化处理。其中 `Android/media/<包名>` 即使整个存储根已被共享宿主 FUSE 接管也会重新绑定回系统 MediaProvider FUSE 视图：未接管的跨进程消费方（MediaProvider 自身、管理器类应用、Shizuku/shell）与重定向应用因此共享同一份内核缓存，SQLite 的 WAL 依赖跨进程共享的 `-shm` 映射与页内锁，两层视图会让数据库回滚到上一次检查点并表现为掉登录或数据丢失（恢复只绑定 `/storage` 可见别名，不覆盖 `/data/media` 与 `/mnt` 技术别名，避免 MediaProvider 的下层 I/O 通道被 FUSE 层递归覆盖）。`Android/data/<包名>` 承载重定向沙箱本身、`Android/obb/<包名>` 无跨进程数据库共享需求，两者继续直连真实后端。无需额外允许路径是修复目标，当前版本完整真机回归尚未完成。
- 共享宿主 FUSE 接管存储视图后，应用的写入仍按原生 MediaProvider 语义判定：只有自有私有目录（`Android/{data,media,obb}/<包名>`，sharedUserId 组内兄弟包名视同自有）、`Android/media` 共享子树（原生即跨应用共享读写）、配置规则（映射、放行、沙盒）与公共媒体集合（Download、DCIM、Pictures 等）可以直写真实存储；对存储根下其它自定义目录（如 `alipay/`、`tencent/`）的创建与写入会被拒绝，与不使用模块时的系统行为一致，避免应用借宿主视图获得原生没有的根目录写能力。
- 只读正向规则会提供真实读取通道；即使没有配置 `allowed_real_paths`，应用也能读取该目录但不能写入。`!` 只读排除规则优先覆盖同组正向只读规则，命中后继续按沙盒、映射或显式允许规则处理。
- 路径映射的入口或最终目标命中只读路径时，映射入口也会继承只读，不能通过映射绕过写入限制。
- 只读路径接受相对目录、`!` 排除前缀以及 `*` / `?` 通配符；与允许路径排除规则直接冲突的正向只读路径会被忽略，只读排除规则优先于正向只读规则。
- 自动模式下，设备存在可用 `/dev/fuse` 时整棵存储视图根由共享宿主 FUSE 接管：能力可用即 FUSE 优先，规则是否需要用户态转发不再是选路条件；能力探测不可用或该应用自己的失败预算耗尽时返回空根，由挂载层回落 mount namespace。最终后端和 FUSE 会话信息会写入运行日志。
- 只读 mount 会在允许路径、排除路径和显式映射之后应用，确保只读层尽量成为最终生效层。

#### FuseFixer 兼容保护

SRX 内置 FUSE 兼容保护由 `global.json` 中的 `fuse_fix_enabled` 控制。它用于 MediaProvider/FUSE 路径检查中的默认可忽略 Unicode 码点：命中后先清理路径，再按清理结果执行系统原生属主判定。普通应用清理后命中裸 `Android/data`、`Android/obb` 时直接拒绝，该零宽形态不安装 BPF backing；系统 UID 与 FuseDaemon 自身 UID 保持 AOSP 原判定。仅在 MediaProvider 加载 `libfuse_jni` 且 Hook 安装成功时，该保护作用于 MediaProvider 收到的所有调用方，不要求目标应用开启重定向；只映射 `libappfuse` 且未加载 `libfuse_jni` 的平台不生效。

```json
{
  "fuse_fix_enabled": true
}
```

使用建议：

- 默认保持开启。
- 该能力由 SRX 内置实现，和 MediaProvider/FUSE 调用方识别 hook 并行工作。

#### 文件监控 `file_monitor_enabled`

`file_monitor_enabled=true` 会启用文件创建监控，便于观察已启用应用和系统代写链路的文件操作、发起应用与最终落地路径。普通应用自身写入由 `srx_daemon` 在进程外采集：内核支持时由 eBPF 采集（没有目录表，还能看到监视树外的路径与 rename/delete），不支持时自动退回 inotify 目录树，两者产出的记录格式一致（`identify_method=ebpf_uid` / `source=ebpf` 可区分来源，详见 [eBPF 文件访问采集](docs/ebpf-file-monitor.md)），不给普通应用安装 monitor/PLT hook；这是为了避免普通应用因 native/图形/加固运行时兼容问题出现无法打开或闪退。系统代写链路只在真实 MediaProvider/FUSE 服务端保留进程内 hook，以便识别 MediaProvider/FUSE 的真实调用方；ExternalStorageProvider、MTP 等桥接进程交由 daemon 和 MediaProvider 侧记录兜底。下载提供器是例外：它自身要做 `mkdirs` 与 `getCanonicalPath` 这类客户端判定（代写链路的父目录判定发生在它自己的进程里），因此与 MediaProvider 一样纳入系统写入进程，按调用方做进程内路径映射，不再走 companion mount。

```json
{
  "file_monitor_enabled": true
}
```

默认普通调试日志较少；需要更详细日志和采集脚本时，在设置页"模块设置"中打开"详细日志"，定位结束后关闭即可。

#### 配置模板

配置模板用于复用一整份应用配置，内容等同于 `apps/<包名>.json` 的 `users` 配置集合。模板保存在：

```text
/data/adb/modules/storage.redirect.x/config/templates.json
```

使用入口：

- 应用配置页：点击右上角"配置模板"按钮，可以把当前应用配置保存为一个命名模板，也可以选择已有模板覆盖当前应用配置。
- 应用列表页：长按应用进入多选模式；管理 App 会用底部批量操作栏临时替代底部导航。选择多个应用后点击"应用模板"，选择已有模板并确认后会批量覆盖这些应用的配置。
- 设置页：在"配置模板"区域可以查看已添加的模板、直接添加空模板、重命名模板或删除模板。
- 应用列表页标题栏右上角的刷新按钮：点击后重新读取安装列表与应用配置，并把列表滚回顶部；长列表中不必再回拉到顶部下拉刷新。刷新进行中按钮置灰，避免连点重复发起查询。

批量应用模板会先写入临时暂存目录，再一次性提交到对应的 `apps/<包名>.json` 并触发一次配置热重载，避免大量应用逐个写入时重复触发热重载。执行期间管理 App 会显示等待动画并阻止其它操作。模板覆盖的是应用配置本身，不会合并到旧配置；覆盖后如目标应用已经在运行，仍建议重启目标应用或相关媒体进程，确保进程完全使用新配置。

#### 管理 App 备份还原

设置页的"备份还原"区域可以导出一个 `.srxbak.zip` 单文件备份。备份包是通用 ZIP 格式，内部固定包含 `backup.json`，内容覆盖 `global.json`、`templates.json`、文件监控过滤配置和所有 `apps/*.json` 应用配置，并包含预测性返回手势这类本地 UI 偏好。备份文件带有模块标识、格式版本和完整性校验，还原时会先校验文件格式、模块 id、配置字段和校验值，避免把其它模块或损坏文件误写入配置目录。旧版 `.srxbak.json` 备份仍可导入。

使用建议：

- 迁移设备或升级前，先点"备份"导出备份文件。
- 还原时点"还原"，通过管理器或系统文件选择器选择 `.srxbak.zip`；旧 `.srxbak.json` 也可以选择还原。
- 还原会覆盖当前全局设置、配置模板和全部应用配置；管理 App 还原时也会恢复备份中的预测性返回手势偏好。还原后建议重启已配置应用、相关媒体进程或设备，让已运行进程完全使用新配置。
- 备份只包含 SRX 配置和少量管理界面偏好，不包含应用私有文件、日志、模块二进制或临时运行状态。
- 需要分享排障材料时使用设置页右上角的文件图标导出"日志包"，不要用备份文件代替日志包。日志包会导出模块日志、轮转历史、运行状态和最近 logcat。

</details>

<details>
<summary><b>📐 路径规则</b></summary>

所有配置路径都遵循以下规则：

- `allowed_real_paths`、`sandboxed_paths`、`read_only_paths` 只能使用相对共享存储路径，例如 `Download/MyApp`；`path_mappings` 的源路径和目标路径还支持受支持的绝对 namespace 路径。
- 相对路径不能以 `/` 开头，所有路径都不能包含 `.`、`..` 路径段。
- 不能包含控制字符，单条路径长度不能超过 512 字符。
- 非映射规则不能直接写 `sdcard`、`storage/emulated`、`storage/self/primary`、`data/media` 等存储根或根别名；映射的绝对路径也必须通过 namespace 安全校验。
- 空路径会被忽略。
- `path_mappings` 的源路径和目标路径不能相同，相同会被忽略。
- `path_mappings` 不能形成循环映射，映射链深度超过 10 层的源规则会被忽略。
- `path_mappings` 支持有限深度的嵌套链：父路径映射后的目标路径可继续命中更具体的子路径规则，并按最长前缀继续处理。
- `allowed_real_paths` 支持 `!` 前缀表示排除规则。
- `excluded_real_paths` 是旧版兼容字段，新配置请优先在 `allowed_real_paths` 中使用 `!` 前缀。
- `path_mappings` 和 `sandboxed_paths` 不支持 `!` 排除前缀。
- `read_only_paths` 支持 `!` 前缀表示只读排除，也支持 `*`、`?` 通配符。

`allowed_real_paths` 排除规则示例：

```json
{
  "allowed_real_paths": [
    "Pictures",
    "!Pictures/Private",
    "Download",
    "!Download/*.tmp",
    "!Download/*.part"
  ]
}
```

同一应用下，排除规则优先于普通放行规则。也就是说，先允许 `Pictures`，再排除 `Pictures/Private`，最终 `Pictures/Private` 仍会进入应用沙盒。

自动模式下 FUSE 优先：能力可用时通配规则与映射由共享宿主 FUSE 在策略层逐请求判定；设备缺少能力或该应用接入失败时回退到 mount namespace，并记录 `backend_effective`。

通配符说明：

| 规则 | 说明 |
| --- | --- |
| `!` 前缀 | 在 `allowed_real_paths` 规则前加 `!` 表示排除，例如 `!Pictures/Private`。 |
| `*` | 匹配任意字符，例如 `!Download/*.tmp`。 |
| `?` | 匹配单个字符，例如 `!DCIM/Camera/IMG_????.jpg`。 |

</details>

## 🆘 紧急恢复

如果模块导致设备 bootloop，可创建 `disable` 文件禁用模块：

```bash
# 通过 adb（如果可用）
adb shell "su -c 'touch /data/adb/modules/storage.redirect.x/disable'"
adb reboot

# 通过 Termux（设备上）
su -c 'touch /data/adb/modules/storage.redirect.x/disable && reboot'
```

更多日志和崩溃排查见 [排障说明](docs/troubleshooting.md)。

公开仓库的问题反馈请使用 [问题反馈模板](https://github.com/z1298808165/Storage-redirection-X-Public/issues/new/choose)。提交前请先在管理应用中开启详细日志，完整复现问题，再导出日志包；不要用 `.srxbak.zip` 备份文件替代日志包。

## 🧪 测试流

设备侧回归测试 APP 位于 `tests/storage-redirect-test/`，场景脚本位于 `.github/tests/`。CI/Release 在 Android 15/16/17 模拟器上运行完整测试流，通过后才发布资产。测试矩阵、缓存规则、场景判据和本地运行方式见[设备侧测试说明](docs/device-testing.md)。

## 👥 贡献者

<!-- quality-allow(chinese-language): 贡献者头像卡片整行为 HTML 结构标签，无自然语言内容。新增贡献者时在 tr 内复制一个 td 块并替换链接、头像与用户名即可；头像尺寸同时改 `?size=` 与 `width`，两者必须一致否则会被拉伸。 -->
<table><tr><td align="center"><a href="https://github.com/PuerNya"><img src="https://github.com/PuerNya.png?size=64" width="64px;" alt="PuerNya"/><br /><sub><b>PuerNya</b></sub></a></td></tr></table>

## 🙏 致谢

- [Storage-redirection-X-Public](https://github.com/Kindness-Kismet/Storage-redirection-X-Public)：本项目的上游来源
- [srx_hook](https://github.com/Kindness-Kismet/srx_hook) 与 [srx_inline_hook](https://github.com/Kindness-Kismet/srx_inline_hook)：PLT hook 与 inline hook 引擎
- [Magisk](https://github.com/topjohnwu/Magisk) / [KernelSU](https://github.com/tiann/KernelSU)：Root 与模块加载环境
- [Zygisk](https://github.com/topjohnwu/Magisk) 与 [Zygisk Next](https://github.com/Dr-TSNG/ZygiskNext)：Zygisk 注入环境
- [LSPlant](https://github.com/LSPosed/LSPlant)：Java 层 hook 框架
- [Miuix](https://github.com/compose-miuix-ui/miuix)：管理 App 使用的 MIUIX 风格 Compose 组件库
- [COUI-Kit](https://github.com/ItosEO/COUI-Kit)：管理 App 的 COUI 风格 Compose 组件库（MPL-2.0，主题风格可选 Miuix / COUI）
- [libfuse](https://github.com/libfuse/libfuse)：共享宿主 FUSE 会话实现的基础
- [Fuse-Proxy](https://github.com/huniangitb/Fuse-Proxy)：共享宿主 FUSE 会话设计的参考实现

## 📄 开源协议

本仓库是基于 [Storage-redirection-X-Public](https://github.com/Kindness-Kismet/Storage-redirection-X-Public) 的修改版本。除单独标注的第三方组件或文件外，SRX Core 源码按 `GPL-3.0-or-later` 发布，详见 [LICENSE](LICENSE) 和 GPL 正文 [COPYING](COPYING)。

分发修改版或二进制构建时，必须按 `GPL-3.0-or-later` 提供对应源码并保留同等协议义务。模块刷入包会包含 `LICENSE` 和 `COPYING`，管理 App 的"关于与开源协议"页面也会列出上游来源和协议。
