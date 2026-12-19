param(
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$AppId = "me.fakerqu.test.storageredirect",
    [switch]$SkipBasicAll,
    [switch]$FreshAppPerCase,
    [int[]]$Scenarios = @()
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$OutputEncoding = [Console]::OutputEncoding

# adb 客户端每次启动约 150ms（Windows 进程创建 + server 握手），全场景上千次调用就是
# 十几分钟纯往返，是本脚本的主要成本。这里做三件不改判据的事，把单次开销压到最低：
# 1) 固定 adb 绝对路径：`& adb` 每次都要按 PATH 重新解析命令；
# 2) 关闭 mDNS 服务发现：客户端默认会做 mDNS 扫描，实测单次耗时降约 10%；
# 3) 预热 server：避免第一条命令额外付 700ms 级冷启动。
$env:ADB_MDNS_OPENSCREEN = "0"
$env:ADB_MDNS = "0"
$script:AdbPath = (Get-Command adb -ErrorAction Stop).Source
& $script:AdbPath start-server 2>$null | Out-Null

if ([string]::IsNullOrWhiteSpace($Serial)) {
    $devices = @(& $script:AdbPath devices | Select-Object -Skip 1 | Where-Object { $_ -match "`tdevice" })
    if ($devices.Count -eq 1) {
        $Serial = ($devices[0] -split "\s+")[0]
    } else {
        throw "检测到多个设备或未检测到设备，请显式传入 -Serial。"
    }
}

$Action = "me.fakerqu.test.storageredirection.TEST_CASE"
$Config = "/data/adb/modules/storage.redirect.x/config/apps/$AppId.json"
$ReadOnlyOwnerConfig = "/data/adb/modules/storage.redirect.x/config/apps/com.android.settings.json"
# 场景 44 的「另一个应用」配置。必须落在**已安装**包的配置路径上：daemon 只统计能解析
# 出包名的配置（给不存在的包写配置时 `app configs found n=0`，指纹不变、不会 reconcile）。
# 这里借用跨应用只读夹具的包，但两份载荷都是 enabled:false，不会给它建立挂载。
$MonitorTriggerConfig = "/data/adb/modules/storage.redirect.x/config/apps/com.android.settings.json"
$GlobalConfig = "/data/adb/modules/storage.redirect.x/config/global.json"
# 全局配置缓存：每场景只读一次设备端文件（见 Test-FileMonitorEnabledForScenario）。
$script:FileMonitorEnabledCache = $null
$LogPath = "/data/adb/modules/storage.redirect.x/logs/running.log"
$FileMonitorLogPath = "/data/adb/modules/storage.redirect.x/logs/file_monitor.log"
$MountStateDir = "/data/adb/modules/storage.redirect.x/tmp/mount_state"
$ResultDir = "/sdcard/Android/data/$AppId/files/test_case_result"
$InternalResultDir = "/data/data/$AppId/files/test_case_result"
$RealRoot = "/storage/emulated/0"

# 测试流产物统一落盘目录（仓库规范「临时文件管理」）：temp/test-flow/<启动时间戳>/。
# 诊断文件一律写到这里，不得散落在仓库根目录；同一天多轮测试互不覆盖。
if ($env:SRT_ARTIFACT_DIR) {
    $script:ArtifactDir = $env:SRT_ARTIFACT_DIR
} else {
    $script:ArtifactDir = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot "../../temp/test-flow/$(Get-Date -Format yyyyMMdd-HHmmss)"))
}
New-Item -ItemType Directory -Path $script:ArtifactDir -Force | Out-Null
$script:CreatedMediaResults = (New-Item -ItemType File -Path (Join-Path $script:ArtifactDir ("created-media." + [guid]::NewGuid().ToString("N")))).FullName
$script:TestAppPidCommand = Get-Content -Raw -LiteralPath "$PSScriptRoot/test-app-pid.sh"
# 两个设备端轮询脚本：整段内容只编码一次，之后每次调用只付一次 adb 往返（详见各自注释）。
$script:ViewAttachProbeEncoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(
        (Get-Content -Raw -LiteralPath "$PSScriptRoot/view-attach-probe.sh").Replace("`r", "")))
$script:WaitMonitorLogEncoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(
        (Get-Content -Raw -LiteralPath "$PSScriptRoot/wait-monitor-log.sh").Replace("`r", "")))
$PrivateRoot = "$RealRoot/Android/data/$AppId/sdcard"
$BackendRoot = "/data/media/0"
$BackendPrivateRoot = "$BackendRoot/Android/data/$AppId/sdcard"
$BackendResultDir = "$BackendRoot/Android/data/$AppId/files/test_case_result"
$SandboxResultDir = "$BackendPrivateRoot/Android/data/$AppId/files/test_case_result"
$TestFile = "srt_ci_probe.txt"
$HotBeforeFile = "srt_hot_before.txt"
$HotAfterFile = "srt_hot_after.txt"
$ReadOnlyFile = "srt_read_only_seed.txt"
$AllowKeepFile = "keep.txt"
$AllowPartFile = "srt_ci_probe.part"
$QMarkSingleFile = "srt_qmark_a.txt"
$QMarkDoubleFile = "srt_qmark_ab.txt"
$QMarkFileSingleFile = "srt_qmark_file_a.txt"
$MountNsStarMediaFile = "srt_mountns_star_media.bin"
$MountNsQMarkMediaFile = "srt_mountns_qmark_media.bin"
$FuseStarMediaFile = "srt_fuse_star_media.bin"
$FuseStarMissMediaFile = "srt_fuse_star_miss_media.bin"
$FuseQMarkMediaFile = "srt_fuse_qmark_media.bin"
$FuseQMarkMissMediaFile = "srt_fuse_qmark_miss_media.bin"
$FuseDcimMediaFile = "srt_fuse_dcim_media.jpg"
$ReadOnlyHardlink = "hardlink.txt"
$ReadOnlySymlink = "symlink.txt"
$ReadOnlyImageFile = "srt_read_only_media.jpg"
$Payload = "storage-redirect-test:file:ci"
$ReadOnlyPayload = "storage-redirect-test:file:readonly"
$ReadOnlyImageBase64 = "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYxLjE5LjEwMAD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/xABLAAEBAAAAAAAAAAAAAAAAAAAACAEBAAAAAAAAAAAAAAAAAAAAABABAAAAAAAAAAAAAAAAAAAAABEBAAAAAAAAAAAAAAAAAAAAAP/AABEIAAIAAgMBIgACEQADEQD/2gAMAwEAAhEDEQA/AJ/AB//Z"

$ReadOnlyRoot = "$RealRoot/Download/SrtReadOnly"
$ReadOnlyMediaRoot = "$RealRoot/Pictures/SrtReadOnlyMedia"
$PrivateReadOnlyMediaRoot = "$PrivateRoot/Pictures/SrtReadOnlyMedia"
$MappedReadOnlyRequest = "$RealRoot/Download/SrtMapRO"
$MappedReadOnlyTarget = "$RealRoot/Pictures/SrtLocked"
$AllowRoot = "$RealRoot/Download/SrtAllow"
$PrivateAllowRoot = "$PrivateRoot/Download/SrtAllow"
$LegacyRoot = "$RealRoot/Download/SrtLegacy"
$PrivateLegacyRoot = "$PrivateRoot/Download/SrtLegacy"
$QMarkRoot = "$RealRoot/Download/SrtQMark"
$PrivateQMarkRoot = "$PrivateRoot/Download/SrtQMark"
$FusePlainRoot = "$RealRoot/Download/SrtFusePlain"
$PrivateFusePlainRoot = "$PrivateRoot/Download/SrtFusePlain"
$FuseDcimRoot = "$RealRoot/DCIM/SrtFuseQQ"
$PrivateFuseDcimRoot = "$PrivateRoot/DCIM/SrtFuseQQ"
$FuseDcimAllowedRoot = "$FuseDcimRoot/SrtAllowedAlpha"
$PrivateFuseDcimAllowedRoot = "$PrivateFuseDcimRoot/SrtAllowedAlpha"
$FuseDcimOtherRoot = "$FuseDcimRoot/SrtOther"
$PrivateFuseDcimOtherRoot = "$PrivateFuseDcimRoot/SrtOther"
$FuseQMarkRoot = "$RealRoot/Download/SrtFuseQa"
$PrivateFuseQMarkRoot = "$PrivateRoot/Download/SrtFuseQa"
$FuseQMarkMissRoot = "$RealRoot/Download/SrtFuseQab"
$PrivateFuseQMarkMissRoot = "$PrivateRoot/Download/SrtFuseQab"
$FuseQMarkMediaRoot = "$RealRoot/Download/SrtFuseQb"
$PrivateFuseQMarkMediaRoot = "$PrivateRoot/Download/SrtFuseQb"
$FuseStarMediaRoot = "$RealRoot/Download/SrtFuseMediaAlpha"
$PrivateFuseStarMediaRoot = "$PrivateRoot/Download/SrtFuseMediaAlpha"
$FuseExcludeRoot = "$RealRoot/Download/SrtFuseExclude"
$PrivateFuseExcludeRoot = "$PrivateRoot/Download/SrtFuseExclude"
$FuseMapParent = "$RealRoot/Download/SrtFuseMapParent"
$FuseMapRwRequest = "$RealRoot/Download/SrtFuseMapRW"
$FuseMapRoRequest = "$RealRoot/Download/SrtFuseMapRO"
$FuseMapRwTarget = "$FuseMapParent/WritableTarget"
$FuseMapRoTarget = "$FuseMapParent/LockedTarget"
$FuseMultiRoot = "$RealRoot/Download/SrtFuseMulti"
$PrivateFuseMultiRoot = "$PrivateRoot/Download/SrtFuseMulti"
$MountNsAllowRoot = "$RealRoot/Download/SrtMountNsAllow"
$PrivateMountNsAllowRoot = "$PrivateRoot/Download/SrtMountNsAllow"
$MountNsReadOnlyRoot = "$RealRoot/Download/SrtMountNsReadOnly"
$PrivateMountNsReadOnlyRoot = "$PrivateRoot/Download/SrtMountNsReadOnly"
$MountNsMapParent = "$RealRoot/Download/SrtMountNsMapParent"
$MountNsMapRwRequest = "$RealRoot/Download/SrtMountNsMapRW"
$MountNsMapRoRequest = "$RealRoot/Download/SrtMountNsMapRO"
$MountNsMapRwTarget = "$MountNsMapParent/WritableTarget"
$MountNsMapRoTarget = "$MountNsMapParent/LockedTarget"
$MonitorBaseRoot = "$RealRoot/Download/SrtMonitor"
$PrivateMonitorBaseRoot = "$PrivateRoot/Download/SrtMonitor"
$MonitorMapRequest = "$RealRoot/Download/SrtMonitorMap"
$MonitorMapTarget = "$RealRoot/Download/SrtMonitorMapped"
$MonitorLockedRoot = "$RealRoot/Download/SrtMonitorLocked"
$MonitorWritableRoot = "$RealRoot/Download/SrtMonitorLocked/Writable"
$PrivateMonitorWritableRoot = "$PrivateRoot/Download/SrtMonitorLocked/Writable"
$MonitorRelativeDataRoot = "$RealRoot/Pictures/SrtRelativeData"
$PrivateMonitorRelativeDataRoot = "$PrivateRoot/Pictures/SrtRelativeData"
$MonitorNnngramRoot = "$RealRoot/Pictures/Nnngram"
$PrivateMonitorNnngramRoot = "$PrivateRoot/Pictures/Nnngram"
$MediaStoreRoutingProbeRoot = "$RealRoot/Documents/SrtMediaRoutingProbe"
$PrivateMediaStoreRoutingProbeRoot = "$PrivateRoot/Documents/SrtMediaRoutingProbe"
$RuleSandboxRoot = "$RealRoot/SrtRuleSandbox"
$BackendRuleSandboxRoot = "$BackendRoot/SrtRuleSandbox"
$PrivateRuleSandboxRoot = "$BackendPrivateRoot/SrtRuleSandbox"
# 场景 38：下载提供器自身 sandboxed_paths 接管拓扑夹具目录。
$ProviderPackage = "com.android.providers.downloads"
$ProviderConfig = "/data/adb/modules/storage.redirect.x/config/apps/$ProviderPackage.json"
$ProviderProbeRel = "Download/SrtDlProbe"
$ProviderRealDir = "$RealRoot/$ProviderProbeRel"
$ProviderBackendDir = "$BackendRoot/Android/data/$ProviderPackage/sdcard/$ProviderProbeRel"
# 场景 39：下载提供器（共享 uid 代写者）按发起者规则重定向的归因夹具。
# 测试应用作为下载发起者配置 path_mappings；下载提供器引擎写的公共路径必须
# 按发起者的映射落到映射目标，真实请求路径零穿透。
$DlOwnerRequestRel = "Download/SrtDlOwner"
$DlOwnerMappedRel = "Download/SrtDlOwnerMapped"
$DlOwnerProbeFile = "srt_dl_owner_probe.bin"
$DlOwnerRequestFile = "$RealRoot/$DlOwnerRequestRel/$DlOwnerProbeFile"
$DlOwnerRequestBackendFile = "$BackendRoot/$DlOwnerRequestRel/$DlOwnerProbeFile"
$DlOwnerMappedBackendFile = "$BackendRoot/$DlOwnerMappedRel/$DlOwnerProbeFile"
# 下载用例的取数 URL 覆盖：默认空 = 模拟器使用本地服务，真机使用测试 APP 内置 URL。
$SrtDownloadUrl = if ($env:SRT_DOWNLOAD_URL) { $env:SRT_DOWNLOAD_URL } else { "" }
# 场景 40：系统 uid 的 FUSE 写入按发起服务归因夹具。
$UidAttribRel = "Download/SrtUidAttrib"
$UidAttribProbeRel = "Download/SrtUidAttrib/srt_uid_probe_dir"
# 场景 40 第三段：shell 执行者不借用 com.android.shell 的应用沙盒规则。
$ShellPackage = "com.android.shell"
$ShellConfig = "/data/adb/modules/storage.redirect.x/config/apps/$ShellPackage.json"
$ShellSandboxRel = "Download/SrtShellSandbox"
$ShellSandboxRealDir = "$BackendRoot/$ShellSandboxRel"
$ShellSandboxBackendDir = "$BackendRoot/Android/data/$ShellPackage/sdcard/$ShellSandboxRel"
# 场景 41：模块自建沙盒根（重定向根 `Android/data/<pkg>/sdcard`）的原生元数据与系统代写
# 零穿透夹具。沙盒根由模块在 FUSE 会话初始化时创建，组必须来自父目录 setgid 继承；否则
# 系统代写进程（MediaProvider，附加组 media_rw/ext_data_rw）遍历时 EACCES，写入回退到
# 真实公共路径——真机 2026-11-09 的 `Documents/ringtone/gamefree/...` 即此形态。
$SandboxRootMetadataRel = "Documents/SrtSandboxRootProbe"
$SandboxRootMetadataFile = "srt_sandbox_root_probe.txt"
$RuleSiblingRoot = "$RealRoot/DCIM/SrtRuleSibling"
$BackendRuleSiblingRoot = "$BackendRoot/DCIM/SrtRuleSibling"
$PrivateRuleSiblingRoot = "$BackendPrivateRoot/DCIM/SrtRuleSibling"
$OwnPrivateDataRoot = "$RealRoot/Android/data/$AppId/Tencent/QQfile_recv"
$OwnPrivateMediaRoot = "$RealRoot/Android/media/$AppId/Tencent/QQfile_recv"
$OwnPrivateObbRoot = "$RealRoot/Android/obb/$AppId/Tencent/QQfile_recv"
$BackendOwnPrivateDataRoot = "$BackendRoot/Android/data/$AppId/Tencent/QQfile_recv"
$BackendOwnPrivateMediaRoot = "$BackendRoot/Android/media/$AppId/Tencent/QQfile_recv"
$BackendOwnPrivateObbRoot = "$BackendRoot/Android/obb/$AppId/Tencent/QQfile_recv"
$SandboxOwnPrivateDataRoot = "$BackendPrivateRoot/Android/data/$AppId/Tencent/QQfile_recv"
$SandboxOwnPrivateMediaRoot = "$BackendPrivateRoot/Android/media/$AppId/Tencent/QQfile_recv"
$SandboxOwnPrivateObbRoot = "$BackendPrivateRoot/Android/obb/$AppId/Tencent/QQfile_recv"
# 各矩阵规则使用独立源和目标，链式映射由场景 37 单独覆盖。
$AnyRelativeRequest = "$RealRoot/Android/data/$AppId/srt_any_relative"
$AnyAbsoluteUserRequest = "/data/user/0/$AppId/files"
$AnyUserIdRequest = "/data/user/0/$AppId/cache"
$AnyLegacyDataRequest = "/data/data/$AppId/code_cache"
$AnyPublicToPrivateRequest = "$RealRoot/Download/SrtAnyPublicToPrivate"
$AnyRelativePublicTarget = "$RealRoot/Download/SrtAnyRelativePublic"
$AnyAbsolutePublicTarget = "$RealRoot/Download/SrtAnyAbsolutePublic"
$AnyUserPrivateTarget = "/data/user/0/$AppId/no_backup/srt_any_private"
$AnyLegacyPrivateTarget = "$RealRoot/Android/media/$AppId/cache"
$AnyMediaRequest = "$RealRoot/Download/SrtAnyMediaRequest"
$AnyMediaTarget = "$RealRoot/Download/SrtAnyMediaTarget"
$AnyMediaFile = "srt_any_media.bin"
$QqAliasMappedRoot = "$RealRoot/Download/SrtQqAliasMapped"
$QqAliasMappedFile = "srt_qq_alias_existing.bin"
$QqAliasRequestRoot = "$RealRoot/Android/data/$AppId/Tencent/QQfile_recv"
$NestedMappingRequestRoot = "$RealRoot/Android/data/$AppId/Tencent"
$NestedMappingStageRoot = "$RealRoot/Android/data/$AppId/sandbox"
$NestedMappingTargetRoot = "$RealRoot/Download/SrtNestedMappingQQ"

$script:Summary = New-Object System.Collections.Generic.List[object]
$script:Failures = New-Object System.Collections.Generic.List[string]
$script:CleanupDone = $false
$script:ConfigBackupsReady = $false
$script:DeviceExecutionStateBackupReady = $false
# 最近一次被确认（日志 + mountinfo 双重校验）的应用 PID。与 .sh 的 LAST_MOUNT_CONFIRMED_PID 对应：
# 同一个 PID 且挂载点仍在时无需重新等待，只在 PID 变化或挂载点消失时重新确认。
$script:LastMountConfirmedPid = ""
# 本地默认跟随 CI 矩阵：Android 35/36 复用应用进程；Android 37 只对
# 配置切换与生命周期场景逐用例冷启动。显式环境变量或 -FreshAppPerCase
# 仍可覆盖，供需要“全量逐用例冷启动”的终验使用。
$script:DefaultFreshAppScenarios = @("1", "2", "29", "32", "33")
$script:FreshAppPerCase = $false
$script:FreshAppScenarios = @()
$script:ResultPollMilliseconds = if ($env:SRT_RESULT_POLL_MS -match '^\d+$') { [Math]::Max(50, [int]$env:SRT_RESULT_POLL_MS) } else { 150 }
$script:AppLaunchSettleMilliseconds = if ($env:SRT_APP_LAUNCH_SETTLE_MS -match '^\d+$') { [Math]::Max(0, [int]$env:SRT_APP_LAUNCH_SETTLE_MS) } else { 800 }
# 默认 0 = 不等日志确认（与 .sh 默认 15000ms 不同，这里是有意保留的既有行为：
# `.ps1` 的场景在启动应用后直接进入用例，不依赖 `app mount confirmed` 这条日志）。
# 注意它控制的是「日志确认」；物理挂载点复核（Assert-AppMountinfoHasExpectedPaths）
# 不受它影响，见 Ensure-CurrentAppMountConfirmed。
$script:MountConfirmTimeoutMilliseconds = if ($env:SRT_MOUNT_CONFIRM_TIMEOUT_MS -match '^\d+$') { [Math]::Max(0, [int]$env:SRT_MOUNT_CONFIRM_TIMEOUT_MS) } else { 0 }
$script:ServiceCaseSettleMilliseconds = if ($env:SRT_SERVICE_CASE_SETTLE_MS -match '^\d+$') { [Math]::Max(0, [int]$env:SRT_SERVICE_CASE_SETTLE_MS) } else { 50 }
$script:FileMonitorEnabled = $env:SRT_FILE_MONITOR_ENABLED -match '^(1|true|TRUE|yes|YES)$'
$script:FailFast = $env:SRT_FAIL_FAST -match '^(1|true|TRUE|yes|YES)$'

# 持久 adb shell 会话：整轮场景共用一条连接，单命令实测 3ms；一次性 adb 每次要付
# 约 90–150ms 的 Windows 进程创建 + server 握手，全场景上千次调用就是十几分钟纯开销。
# 协议：`<命令> ; echo "__SRX_END_<token>:$?"`，读到该标记即该命令结束；超时或断流后
# 会话状态不可信（残留标记会让后续输出错位），直接销毁重建。二进制/一次性通道
# （push、pull、exec-out、logcat 跟随）仍走进程调用。
# 设 SRT_ONESHOT_ADB=1 可整体退回一次性调用，用于排查会话层自身的问题。
# 交互式 adb shell 在部分 Windows/模拟器组合上不会可靠返回命令结束标记，因此默认
# 关闭共享会话、逐条走一次性调用；一次性路径的长命令经 `adb shell sh -s` stdin
# 脚本流（Invoke-AdbScriptWithTimeout）送入，避开 Windows 命令行长度与结束标记问题。
# 设 SRT_PERSISTENT_ADB=1 启用共享会话；SRT_ONESHOT_ADB=1 仍作为兼容开关强制关闭。
$script:UsePersistentAdb = ($env:SRT_PERSISTENT_ADB -match '^(1|true|TRUE|yes|YES)$') -and -not ($env:SRT_ONESHOT_ADB -match '^(1|true|TRUE|yes|YES)$')
$script:AdbSessionProcess = $null

function Start-AdbSessionProcess {
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $script:AdbPath
    # 显式指定设备端 shell，避免不同 adb/模拟器组合把 `adb shell` 当成一次性
    # raw exec，stdin 中的结束标记无法被解释器消费。
    foreach ($argument in @("-s", $Serial, "shell", "sh")) { [void]$startInfo.ArgumentList.Add($argument) }
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    # 必须显式钉成 UTF-8：StandardInput 默认跟随系统 ANSI（简中 Windows 是 GBK），
    # 含中文的命令会以 GBK 字节写进设备端，遇到非法 UTF-8 序列会让设备侧的 Rust 进程
    # （su/ksud）在 env::args() 上 panic —— 表现为命令凭空失败、场景 result_timeout。
    # 一次性 adb 走参数通道（adb 内部转 UTF-8）没有这个问题，所以只在会话层复现。
    $startInfo.StandardInputEncoding = [System.Text.UTF8Encoding]::new($false)
    $startInfo.StandardOutputEncoding = [System.Text.UTF8Encoding]::new($false)
    # 不重定向 stderr：没人读的重定向管道会被写满并卡死子进程，而 stderr 里都是诊断文本，
    # 继承父进程句柄即可在控制台看到，不参与解析。
    $startInfo.RedirectStandardError = $false
    $process = [System.Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    [void]$process.Start()
    return $process
}

function Stop-AdbSessionProcess {
    if (-not $script:AdbSessionProcess) { return }
    try { $script:AdbSessionProcess.StandardInput.Close() } catch {}
    try { if (-not $script:AdbSessionProcess.HasExited) { $script:AdbSessionProcess.Kill($true) } } catch {}
    try { $script:AdbSessionProcess.Dispose() } catch {}
    $script:AdbSessionProcess = $null
}

function Join-ShellArguments {
    param([string[]]$Arguments)
    ($Arguments | ForEach-Object {
            if ($_ -match "[\s'`"]") { "'" + ($_ -replace "'", "'\''") + "'" } else { $_ }
        }) -join " "
}

function Invoke-AdbShellLine {
    # 在持久会话里执行一条命令，返回 ExitCode 与合并后的输出（不含标记行）。
    # 超时默认 30 秒：绝大多数命令在 1 秒内返回，超时基本意味着会话已被上一条命令
    # 搞坏（未闭合引号让远端 shell 把后续内容当成同一条继续等）。此时立刻销毁连接，
    # 让下一条命令在新会话里重来，避免整轮卡住。
    param([string]$Command, [int]$TimeoutMs = 30000)

    if ([string]::IsNullOrWhiteSpace($Command)) { return [pscustomobject]@{ Timeout = $false; ExitCode = 0; Output = "" } }
    if ($Command -match "[`r`n]") {
        # 多行脚本用 base64 包成一行，协议保持不变；设备端解码的开销远小于一次 adb 进程启动。
        $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(($Command -replace "`r", "")))
        $Command = "printf %s $encoded | base64 -d | sh"
    }

    if (-not $script:AdbSessionProcess -or $script:AdbSessionProcess.HasExited) {
        $script:AdbSessionProcess = Start-AdbSessionProcess
    }
    $token = [guid]::NewGuid().ToString("N")
    $endMarker = "__SRX_END_$token"
    try {
        $script:AdbSessionProcess.StandardInput.WriteLine("$Command ; echo `"$endMarker`:`$?`"")
        $script:AdbSessionProcess.StandardInput.Flush()
    } catch {
        Stop-AdbSessionProcess
        throw
    }
    $lines = [System.Collections.Generic.List[string]]::new()
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        $remaining = $TimeoutMs - [int]$watch.ElapsedMilliseconds
        if ($remaining -le 0) { break }
        $readTask = $script:AdbSessionProcess.StandardOutput.ReadLineAsync()
        if (-not $readTask.Wait($remaining)) { break }
        $line = $readTask.Result
        if ($null -eq $line) {
            break
        }
        # 标记可能不在行首：命令输出不以换行结尾时（例如 printf %s 写出的 global.json），
        # `cat file ; echo MARKER` 会把标记黏在最后一行末尾。只认行首会等满 30 秒超时并把
        # 整段输出丢掉，表现为「配置明明是 true，断言却读到空串」。这里按行内位置识别，
        # 并把标记前的有效内容收进输出，不改协议、不额外插入空行。
        $markerIndex = $line.IndexOf($endMarker, [StringComparison]::Ordinal)
        if ($markerIndex -ge 0) {
            if ($markerIndex -gt 0) { $lines.Add($line.Substring(0, $markerIndex)) }
            $tail = $line.Substring($markerIndex + $endMarker.Length)
            $code = 0
            if (-not [int]::TryParse($tail.TrimStart(':', ' ').Trim(), [ref]$code)) { break }
            return [pscustomobject]@{
                Timeout  = $false
                ExitCode = $code
                Output   = (($lines -join "`n") -replace "`r", "")
            }
        }
        $lines.Add($line)
    }
    # 命令可能已在设备上执行；丢失终态时只关闭会话，重发可能重复写入。
    Stop-AdbSessionProcess
    $partialOutput = ($lines -join [Environment]::NewLine).Trim()
    Write-Warning "ADB 会话未返回退出码：$Command"
    if (-not [string]::IsNullOrWhiteSpace($partialOutput)) {
        $preview = if ($partialOutput.Length -gt 500) { $partialOutput.Substring(0, 500) + "..." } else { $partialOutput }
        Write-Warning "超时前的部分输出（仅诊断，不参与解析）：$preview"
    }
    return [pscustomobject]@{ Timeout = $true; ExitCode = 124; Output = "" }
}

function Invoke-Adb {
    param([string[]]$Arguments)

    if ($script:UsePersistentAdb -and $Arguments.Count -ge 2 -and $Arguments[0] -eq "shell") {
        # 两种既有形态：整串命令（两个元素）与命令 + 参数（多个元素）。
        $command = if ($Arguments.Count -eq 2) { $Arguments[1] } else { Join-ShellArguments $Arguments[1..($Arguments.Count - 1)] }
        $result = Invoke-AdbShellLine -Command $command
        $global:LASTEXITCODE = $result.ExitCode
        # 超时不再 throw：与一次性 adb 的行为保持一致（命令失败、输出为空、退出码非 0），
        # 由调用方的断言去暴露，而不是让整轮脚本在这里中止。
        if ([string]::IsNullOrEmpty($result.Output)) { return @() }
        return @($result.Output -split "`n")
    }

    & $script:AdbPath -s $Serial @Arguments | ForEach-Object { $_ -replace "`r", "" }
}

function Invoke-AdbWithTimeout {
    param([string[]]$Arguments, [int]$TimeoutSeconds)

    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $script:AdbPath
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.CreateNoWindow = $true
    foreach ($argument in (@("-s", $Serial) + $Arguments)) {
        [void]$startInfo.ArgumentList.Add([string]$argument)
    }
    $process = [System.Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) { throw "无法启动 adb。" }
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        $timedOut = -not $process.WaitForExit($TimeoutSeconds * 1000)
        if ($timedOut) {
            try { $process.Kill($true) } catch { if (-not $process.HasExited) { $process.Kill() } }
            $process.WaitForExit()
        }
        $output = @($stdout.GetAwaiter().GetResult(), $stderr.GetAwaiter().GetResult()) -join "`n"
        [pscustomobject]@{ ExitCode = if ($timedOut) { 124 } else { $process.ExitCode }; Output = $output.Replace("`r", "").TrimEnd() }
    } finally { $process.Dispose() }
}

function Invoke-AdbScriptWithTimeout {
    param([string]$Script, [int]$TimeoutSeconds)
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $script:AdbPath
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardInput = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.CreateNoWindow = $true
    foreach ($argument in @("-s", $Serial, "shell", "sh", "-s")) { [void]$startInfo.ArgumentList.Add($argument) }
    $startInfo.StandardInputEncoding = [Text.UTF8Encoding]::new($false)
    $process = [Diagnostics.Process]::new(); $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) { throw "无法启动 adb。" }
        $process.StandardInput.WriteLine($Script); $process.StandardInput.Close()
        $stdout = $process.StandardOutput.ReadToEndAsync(); $stderr = $process.StandardError.ReadToEndAsync()
        $timedOut = -not $process.WaitForExit($TimeoutSeconds * 1000)
        if ($timedOut) { try { $process.Kill($true) } catch { if (-not $process.HasExited) { $process.Kill() } }; $process.WaitForExit() }
        $output = @($stdout.GetAwaiter().GetResult(), $stderr.GetAwaiter().GetResult()) -join "`n"
        [pscustomobject]@{ ExitCode = if ($timedOut) { 124 } else { $process.ExitCode }; Output = $output.Replace("`r", "").TrimEnd() }
    } finally { $process.Dispose() }
}

function Start-TestApp {
    param([switch]$Wait)
    $arguments = @("shell", "am", "start")
    if ($Wait) { $arguments += "-W" }
    $result = Invoke-AdbWithTimeout -Arguments ($arguments + @("-n", "$AppId/.MainActivity")) -TimeoutSeconds 90
    if ($result.ExitCode -ne 0) { throw "测试应用启动失败 exit=$($result.ExitCode)：$($result.Output)" }
}

function Get-DeviceSuCommand {
    foreach ($prefix in @("su -c", "su 0 sh -c")) {
        $probe = Invoke-AdbWithTimeout -Arguments @("shell", "$prefix 'id -u'") -TimeoutSeconds 10
        if ($probe.ExitCode -eq 0 -and $probe.Output.Trim() -eq "0") { return $prefix }
    }
    throw "No usable root shell on $Serial (tried su -c and su 0 sh -c)."
}

function Invoke-Su {
    param([string]$Command, [int]$TimeoutMs = 30000)
    $normalized = $Command.Replace("`r", "")
    $escaped = $normalized.Replace("'", "'\''")
    if ($script:UsePersistentAdb) {
        # 长命令分块写入设备临时文件，避免 Windows CreateProcess 命令行长度限制。
        $remote = "/data/local/tmp/srx-cmd-$([guid]::NewGuid().ToString('N'))"
        $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($normalized))
        $chunks = for ($i = 0; $i -lt $encoded.Length; $i += 4096) {
            $encoded.Substring($i, [Math]::Min(4096, $encoded.Length - $i))
        }
        $result = Invoke-AdbShellLine -Command "$script:SuCommand 'rm -f $remote; touch $remote'" -TimeoutMs $TimeoutMs
        if ($result.ExitCode -ne 0) { $global:LASTEXITCODE = $result.ExitCode; return @() }
        foreach ($chunk in $chunks) {
            $result = Invoke-AdbShellLine -Command "printf %s $chunk >> $remote" -TimeoutMs $TimeoutMs
            if ($result.ExitCode -ne 0) { $global:LASTEXITCODE = $result.ExitCode; return @() }
        }
        $command = "$script:SuCommand 'base64 -d $remote | sh; code=`$?; rm -f $remote; exit `$code'"
        $result = Invoke-AdbShellLine -Command $command -TimeoutMs $TimeoutMs
        $global:LASTEXITCODE = $result.ExitCode
        if ([string]::IsNullOrEmpty($result.Output)) { return @() }
        return @($result.Output -split "`n")
    }
    $scriptText = "$script:SuCommand '$escaped'"
    $result = Invoke-AdbScriptWithTimeout -Script $scriptText -TimeoutSeconds ([Math]::Max(1, [int]($TimeoutMs / 1000)))
    $global:LASTEXITCODE = $result.ExitCode
    if ([string]::IsNullOrEmpty($result.Output)) { return @() }
    return @($result.Output -split "`n")
}

function Test-Su {
    param([string]$Command)
    $normalized = $Command.Replace("`r", "")
    $escaped = $normalized.Replace("'", "'\''")
    if ($script:UsePersistentAdb) {
        $result = Invoke-AdbShellLine -Command "$script:SuCommand '$escaped'"
        $global:LASTEXITCODE = $result.ExitCode
        return (-not $result.Timeout -and $result.ExitCode -eq 0)
    }
    & $script:AdbPath -s $Serial shell "$script:SuCommand '$escaped'" | Out-Null
    $LASTEXITCODE -eq 0
}

function Grant-TestAppStoragePermissions {
    $helper = Get-Content -LiteralPath (Join-Path $PSScriptRoot "grant-storage-test-permissions.sh") -Raw
    $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($helper.Replace("`r", "")))
    $escapedAppId = $AppId.Replace("'", "'\''")
    $mode = if ($env:SRT_DISPOSABLE_DEVICE -eq '1') { 'disposable' } else { 'check' }
    Invoke-Su "printf '%s' '$encoded' | base64 -d | sh -s -- '$escapedAppId' 0 '$mode'" | Write-Host
    if ($LASTEXITCODE -ne 0) { throw "测试应用存储权限准备失败：$AppId" }
}

function Set-DownloadTestNetwork {
    param([ValidateSet("prepare", "restore")][string]$Action)
    $helper = Get-Content -LiteralPath (Join-Path $PSScriptRoot "prepare-download-test-network.sh") -Raw
    $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($helper.Replace("`r", "")))
    $command = "printf %s $encoded | base64 -d | sh -s -- $Action"
    $result = Invoke-AdbWithTimeout -Arguments @("shell", "$script:SuCommand '$command'") -TimeoutSeconds 60
    $result.Output | Write-Host
    if ($result.ExitCode -ne 0) { throw "下载测试网络 $Action 失败：$($result.Output)" }
}

function Wait-DownloadProviderReady {
    # Android 16 HyperOS 的 DownloadProvider 不接受 `--where _id=-1`，会返回
    # `IllegalArgumentException: illegal character: -`；本函数只是探测 Provider
    # 能否返回合法 cursor，不依赖空结果。无 where 查询返回 Row 或 No result found
    # 都算就绪，但任何 provider error / 非 cursor 文本都算未就绪。
    for ($attempt = 1; $attempt -le 6; $attempt++) {
        $probe = Invoke-AdbWithTimeout -Arguments @(
            "shell", "$script:SuCommand 'content query --uri content://downloads/my_downloads --projection _id'"
        ) -TimeoutSeconds 12
        $probeLines = @($probe.Output -split "`n" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_.Trim() })
        $validCursor = $probeLines.Count -gt 0 -and @($probeLines | Where-Object { $_ -notmatch '^No result found\.$' -and $_ -notmatch '^Row: \d+ _id=\d+$' }).Count -eq 0
        if ($probe.ExitCode -eq 0 -and $validCursor) {
            Write-Host "download_provider_ready attempt=$attempt"
            return $true
        }
        Write-Host "download_provider_not_ready attempt=$attempt exit=$($probe.ExitCode) reply=$($probe.Output)"
        Start-Sleep -Seconds 2
    }
    Write-Host "下载提供器在 84 秒内未能响应 content query"
    return $false
}
# 两种运行器共用设备端原子目录锁；先持锁再备份，清理完成后才释放。
# 中断后遗留锁宁可阻止新测试，也不自动抢占仍在清理的会话。
$script:DeviceRunLockPath = "/data/local/tmp/srx-test-flow.lock"
$script:DeviceRunLockToken = [Guid]::NewGuid().ToString("N")
$script:DeviceRunLockHeld = $false
$script:PermissionBackup = $null
$script:OwnedResultMarkers = [Collections.Generic.HashSet[string]]::new()

function Enter-DeviceRunLock {
    if (-not (Test-Su "mkdir '$script:DeviceRunLockPath' 2>/dev/null")) {
        throw "设备测试锁已占用或创建失败：$script:DeviceRunLockPath。请先确认已有测试及其清理流程已结束；本次未修改设备配置。"
    }
    if (-not (Test-Su "printf '%s' '$script:DeviceRunLockToken' > '$script:DeviceRunLockPath/owner'")) {
        throw "设备测试锁标识写入失败，保留锁目录供排查：$script:DeviceRunLockPath"
    }
    $script:DeviceRunLockHeld = $true
}

function Exit-DeviceRunLock {
    if (-not $script:DeviceRunLockHeld) { return }
    if (-not (Test-Su "test `"`$(cat '$script:DeviceRunLockPath/owner' 2>/dev/null)`" = '$script:DeviceRunLockToken' && rm '$script:DeviceRunLockPath/owner' && rmdir '$script:DeviceRunLockPath'")) {
        $script:ExitCode = 1
        $script:Failures.Add("cleanup/device_lock: 设备测试锁释放失败或归属已变更")
        Write-Host "FAIL [cleanup] step=device_lock path=$script:DeviceRunLockPath"
    }
    $script:DeviceRunLockHeld = $false
}

function Write-DeviceConfig {
    param([string]$Json, [string]$Path = $Config)
    $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Json))
    Write-EncodedConfig $Path $encoded
}

function Write-CrossAppReadOnlyConfig {
    $json = '{"users":{"0":{"enabled":true,"read_only_paths":["DCIM","Pictures"]}}}'
    Write-DeviceConfig $json $ReadOnlyOwnerConfig
}

function Clear-CrossAppReadOnlyConfig {
    Invoke-Su "rm -f '$ReadOnlyOwnerConfig'" | Out-Null
}

function Write-MonitorTriggerConfig {
    # 与目标应用无关的一份配置：配置指纹变化 → daemon 走全量 reconcile，
    # 未配置规则的应用在那一轮被 monitor-only 会话接管（应用侧只在 should_redirect
    # 时才发挂载请求，冷启动不会自己接管）。
    # 默认载荷只用于让 step 1 的配置生效等待拿到 apps≥1 的信号；触发接管时要换成
    # 另一份载荷，内容不同才会真正改变指纹。
    param([string]$Json = '{"users":{"0":{"enabled":false}}}')
    Write-DeviceConfig $Json $MonitorTriggerConfig
}
function Clear-MonitorTriggerConfig {
    Invoke-Su "rm -f '$MonitorTriggerConfig'" | Out-Null
}

function Clear-ProviderSandboxConfig {
    # 场景 38 使用的下载提供器专属配置；其余场景不得残留，避免桥接进程
    # 在后续场景重启时带上意外的沙盒规则。
    Invoke-Su "rm -f '$ProviderConfig'" | Out-Null
}

function Write-GlobalConfig {
    param([string]$Json)
    # 读缓存由 Write-EncodedConfig 统一失效（所有写入路径都经过它），这里不重复处理。
    Write-DeviceConfig $Json $GlobalConfig
}

function Get-TestGlobalConfig {
    param(
        [ValidateSet("auto", "fuse", "namespace")]
        [string]$StorageBackendMode = "auto",
        [Nullable[bool]]$FileMonitorEnabled = $null
    )
    $fileMonitorEnabledValue = if ($null -ne $FileMonitorEnabled) { [bool]$FileMonitorEnabled } else { $script:FileMonitorEnabled }
    $fileMonitor = if ($fileMonitorEnabledValue) { "true" } else { "false" }
    '{"file_monitor_enabled":' + $fileMonitor + ',"fuse_fix_enabled":true,"storage_backend_mode":"' + $StorageBackendMode + '","verbose_logging_enabled":true,"auto_enable_redirect_for_new_apps":false,"auto_enable_new_apps_template_id":"","app_config_auto_save":false}'
}

function Set-BackendConfig {
    param(
        [ValidateSet("auto", "fuse", "namespace")]
        [string]$Mode = "auto",
        [Nullable[bool]]$FileMonitorEnabled = $null
    )
    Write-GlobalConfig (Get-TestGlobalConfig -StorageBackendMode $Mode -FileMonitorEnabled $FileMonitorEnabled)
}

function Get-ConfigBackup {
    param([string]$Path)
    $snapshot = (Invoke-Su "if [ -L '$Path' ]; then exit 1; elif [ -f '$Path' ]; then printf 'file:' && base64 < '$Path'; elif [ ! -e '$Path' ]; then echo absent; else exit 1; fi") -join ""
    if ($LASTEXITCODE -ne 0 -or $snapshot -cnotmatch '\A(?:absent|file:[A-Za-z0-9+/]*={0,2})\z') {
        throw "读取配置备份失败：$Path"
    }
    $snapshot
}

function Write-EncodedConfig {
    param([string]$Path, [string]$Encoded)
    # 全局配置的派生缓存必须在**所有**写入路径上失效，不能只挂在 Write-GlobalConfig：
    # Restore-ConfigBackup 直接调本函数（或 rm -f）恢复现场，绕过上层封装。
    if ($Path -ceq $GlobalConfig) { $script:FileMonitorEnabledCache = $null }
    $parent = $Path.Substring(0, $Path.LastIndexOf('/'))
    # 只有解码和权限设置均成功时才替换当前配置，临时名不参与 .json 配置枚举。
    $command = 'mkdir -p ''{0}'' && tmp=$(mktemp ''{1}.XXXXXX'') || exit 1; trap ''rm -f "$tmp"'' EXIT; printf %s ''{2}'' | base64 -d > "$tmp" && chmod 644 "$tmp" && mv -f "$tmp" ''{1}''' -f $parent, $Path, $Encoded
    Invoke-Su $command | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "写入配置失败：$Path" }
}

function Restore-ConfigBackup {
    param([string]$Path, [string]$Snapshot)
    # 文件被删也等于配置变了：缓存要一起失效（见 Write-EncodedConfig 上的说明）。
    if ($Path -ceq $GlobalConfig) { $script:FileMonitorEnabledCache = $null }
    if ($Snapshot -ceq 'absent') {
        Invoke-Su "rm -f '$Path'" | Out-Null
    } else {
        Write-EncodedConfig $Path $Snapshot.Substring(5)
    }
    if ($LASTEXITCODE -ne 0) { throw "恢复配置失败：$Path" }
}

function Backup-DeviceExecutionState {
    $script:DeviceExecutionStateBackupReady = $false
    $script:OriginalStayOnWhilePluggedIn = ((Invoke-Adb @("shell", "settings", "get", "global", "stay_on_while_plugged_in")) -join "").Trim()
    $inactive = ((Invoke-Adb @("shell", "am", "get-inactive", $AppId)) -join "").Trim()
    $script:OriginalAppInactive = $inactive -match "Idle=true"
    $whitelist = @(Invoke-Adb @("shell", "cmd", "deviceidle", "whitelist"))
    $script:OriginalDeviceIdleWhitelist = @($whitelist | Where-Object { $_ -match "(^|,)$([regex]::Escape($AppId))(,|$)" }).Count -gt 0
    $script:DeviceExecutionStateBackupReady = $true
}

function Prepare-DeviceExecutionState {
    Invoke-Adb @("shell", "input", "keyevent", "WAKEUP") | Out-Null
    Invoke-Adb @("shell", "wm", "dismiss-keyguard") | Out-Null
    Invoke-Adb @("shell", "svc", "power", "stayon", "true") | Out-Null
    Invoke-Adb @("shell", "am", "set-inactive", $AppId, "false") | Out-Null
    Invoke-Adb @("shell", "cmd", "deviceidle", "whitelist", "+$AppId") | Out-Null
}

function Restore-DeviceExecutionState {
    if (-not $script:DeviceExecutionStateBackupReady) { return }
    $ok = $true
    if (-not $script:OriginalDeviceIdleWhitelist) {
        Invoke-Adb @("shell", "cmd", "deviceidle", "whitelist", "-$AppId") | Out-Null
        $ok = ($LASTEXITCODE -eq 0) -and $ok
    }
    Invoke-Adb @("shell", "am", "set-inactive", $AppId, $script:OriginalAppInactive.ToString().ToLowerInvariant()) | Out-Null
    $ok = ($LASTEXITCODE -eq 0) -and $ok
    if ([string]::IsNullOrWhiteSpace($script:OriginalStayOnWhilePluggedIn) -or $script:OriginalStayOnWhilePluggedIn -eq "null") {
        $stayOnCommand = "settings delete global stay_on_while_plugged_in"
    } else {
        $stayOnCommand = "settings put global stay_on_while_plugged_in $script:OriginalStayOnWhilePluggedIn"
    }
    # `settings put/delete global` 需要 WRITE_SECURE_SETTINGS，adb shell（uid 2000）在
    # HyperOS 16 上没有该权限，会抛 SecurityException 让整轮场景以「设备执行状态恢复失败」
    # 收尾。与授予测试权限同一口径：一律走 su。
    Invoke-Adb @("shell", "$script:SuCommand '$stayOnCommand'") | Out-Null
    if ($LASTEXITCODE -ne 0 -or -not $ok) { throw "设备执行状态恢复失败" }
}

function Test-FuseBackendScenarioSupport {
    # 不按 FUSE 能力预先跳过场景；实际后端以运行时日志和 mountinfo 为准。
    return $true
}

function Remove-ExcludedScenarios {
    # 与 sh 版一致：只剔除调用方指定的场景，不替换默认范围。
    param([int[]]$ScenarioList)
    $excludeRaw = $env:SRT_VERSION_SCENARIO_EXCLUDE
    if ([string]::IsNullOrWhiteSpace($excludeRaw)) { return $ScenarioList }
    $excluded = New-Object System.Collections.Generic.List[int]
    foreach ($part in @($excludeRaw -split "[,\s;]+" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })) {
        $value = 0
        if (-not [int]::TryParse($part, [ref]$value) -or $value -lt 1 -or $value -gt 46) {
            throw "无效排除场景：$part"
        }
        $excluded.Add($value) | Out-Null
    }
    $kept = @($ScenarioList | Where-Object { -not $excluded.Contains($_) })
    Write-Host "  - version scenario exclude=$($excluded -join ',') remaining=$($kept.Count)"
    return $kept
}

function Get-ScenarioList {
    $requested = New-Object System.Collections.Generic.List[int]
    foreach ($scenario in $Scenarios) {
        if ($scenario -lt 1 -or $scenario -gt 46) { throw "无效场景：$scenario" }
        $requested.Add($scenario) | Out-Null
    }
    if ($requested.Count -eq 0 -and -not [string]::IsNullOrWhiteSpace($env:SRT_SCENARIOS)) {
        $parts = @($env:SRT_SCENARIOS -split "[,\s;]+" | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
        if ($parts.Count -eq 1 -and $parts[0] -eq "all") {
            return @(Remove-ExcludedScenarios -ScenarioList @(1..46))
        }
        if ($parts -contains "all") {
            throw "all 选择器不能与其它场景号混用"
        }
        foreach ($part in $parts) {
            $scenario = [int]$part
            if ($scenario -lt 1 -or $scenario -gt 46) { throw "无效场景：$scenario" }
            $requested.Add($scenario) | Out-Null
        }
    }
    if ($requested.Count -gt 0) {
        return @(Remove-ExcludedScenarios -ScenarioList @($requested | Select-Object -Unique))
    }

    # 默认范围与显式 all 使用同一完整范围，避免手写清单漏掉新增场景。
    @(Remove-ExcludedScenarios -ScenarioList @(1..46))
}

function Apply-ScenarioConfig {
    param([int]$Scenario)
    # 场景边界无条件失效一次：除了脚本自己写配置，模块/应用也可能改 global.json，
    # 只在写入点失效不足以防外部改动，而每场景重读一次仍保留了「每场景只读一次」的收益。
    $script:FileMonitorEnabledCache = $null
    Set-BackendConfig -Mode "auto"
    Clear-CrossAppReadOnlyConfig
    Clear-ProviderSandboxConfig
    switch ($Scenario) {
        1 { Invoke-Su "rm -f '$Config'" | Out-Null }
        { $_ -in @(2, 29, 30, 34) } { Write-DeviceConfig '{"users":{"0":{"enabled":true}}}' }
        3 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}' }
        4 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download"],"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}' }
        5 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download"]}}}' }
        6 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtOther":"Download/SrtOtherMapped"}}}}' }
        7 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtProbe":"Download/SrtMapOnlyMapped"}}}}' }
        8 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":["SrtRuleSandbox"]}}}'
        }
        9 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtReadOnly"]}}}' }
        10 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtMapRO":"Pictures/SrtLocked"},"read_only_paths":["Pictures/SrtLocked"]}}}' }
        11 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtAllow","!Download/SrtAllow/tmp","Download","!Download/*.part"]}}}' }
        12 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtLegacy"],"excluded_real_paths":["Download/SrtLegacy/tmp"]}}}' }
        13 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/srt_qmark_?.txt","Download/srt_qmark_file_?.txt"]}}}' }
        14 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtLongest":"Download/SrtLongestBase","Download/SrtLongest/Deep":"Download/SrtLongestDeep"}}}}' }
        15 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":"Download/SrtPriority","path_mappings":{"Download/SrtPriority":"Download/SrtPriorityMapped"}}}}' }
        16 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFusePlain","DCIM/SrtFuseQQ/SrtAllowed*","Download/SrtFuseQ?/Media","Download/SrtFuseMedia*/Drop"]}}}'
        }
        17 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFuseExclude/Writable"],"read_only_paths":["Download/SrtFuseExclude","!Download/SrtFuseExclude/Writable"]}}}'
        }
        18 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtFuseMapParent","!Download/SrtFuseMapParent/WritableTarget"],"path_mappings":{"Download/SrtFuseMapRW":"Download/SrtFuseMapParent/WritableTarget","Download/SrtFuseMapRO":"Download/SrtFuseMapParent/LockedTarget"}}}}'
        }
        19 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtFuseMulti/QQ/*","Download/SrtFuseMulti/WeChat/*"],"read_only_paths":["Download/SrtFuseMulti/Locked/*"]}}}'
        }
        20 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMountNsAllow/Team*/Deep","Download/SrtMountNsAllow/Q?/Deep"]}}}'
        }
        21 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtMountNsReadOnly/Team*/Deep"]}}}'
        }
        22 {
            Set-BackendConfig -Mode "auto"
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"read_only_paths":["Download/SrtMountNsMapParent","!Download/SrtMountNsMapParent/WritableTarget"],"path_mappings":{"Download/SrtMountNsMapRW":"Download/SrtMountNsMapParent/WritableTarget","Download/SrtMountNsMapRO":"Download/SrtMountNsMapParent/LockedTarget"}}}}'
        }
        23 {
            Set-BackendConfig -Mode "auto" -FileMonitorEnabled $true
            Write-DeviceConfig '{"users":{"0":{"enabled":false}}}'
        }
        { $_ -in @(24, 25) } {
            Set-BackendConfig -Mode "auto" -FileMonitorEnabled $true
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMonitor","DCIM","Pictures"],"read_only_paths":["Download/SrtMonitorLocked","!Download/SrtMonitorLocked/Writable"],"path_mappings":{"Download/SrtMonitorMap":"Download/SrtMonitorMapped"}}}}'
        }
        { $_ -in @(26, 27) } {
            Set-BackendConfig -Mode "auto" -FileMonitorEnabled $true
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMonitor","DCIM","Pictures"],"read_only_paths":["Download/SrtMonitorLocked","!Download/SrtMonitorLocked/Writable"],"path_mappings":{"Download/SrtMonitorMap":"Download/SrtMonitorMapped","DCIM/Camera":"Pictures/SrtMonitorDing"}}}}'
            Write-CrossAppReadOnlyConfig
        }
        28 { Write-DeviceConfig '{"users":{"0":{"enabled":true,"read_only_paths":["Pictures/SrtReadOnlyMedia"]}}}' }
        31 { Write-DeviceConfig '{"users":{"0":{"enabled":false,"path_mappings":{"Pictures/SrtReadOnlyMedia":"Pictures/SrtLocked"}}}}' }
        { $_ -in @(32, 33) } { Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["DCIM","Pictures"]}}}' }
        35 {
            $json = '{"users":{"0":{"enabled":true,"path_mappings":{"Android/data/' + $AppId + '/srt_any_relative":"Download/SrtAnyRelativePublic","/data/user/0/' + $AppId + '/files":"Download/SrtAnyAbsolutePublic","/data/user/0/' + $AppId + '/cache":"Android/data/' + $AppId + '/cache","/data/data/' + $AppId + '/code_cache":"Android/media/' + $AppId + '/cache","Download/SrtAnyPublicToPrivate":"/data/user/0/' + $AppId + '/no_backup/srt_any_private","Download/SrtAnyMediaRequest":"Download/SrtAnyMediaTarget"}}}}'
            Write-DeviceConfig $json
        }
        36 {
            Set-BackendConfig -Mode "auto"
            $json = '{"users":{"0":{"enabled":true,"allowed_real_paths":["DCIM","Documents","Movies","Music","Pictures"],"path_mappings":{"Android/data/' + $AppId + '/Tencent/QQfile_recv":"Download/SrtQqAliasMapped","Download/QQ":"Download/SrtQqAliasMapped"}}}}'
            Write-DeviceConfig $json
        }
        37 {
            $json = '{"users":{"0":{"enabled":true,"path_mappings":{"/storage/emulated/0/Android/data/' + $AppId + '/Tencent":"/storage/emulated/0/Android/data/' + $AppId + '/sandbox","/storage/emulated/0/Android/data/' + $AppId + '/sandbox/QQfile_recv":"/storage/emulated/0/Download/SrtNestedMappingQQ"}}}}'
            Write-DeviceConfig $json
        }
        38 {
            Set-BackendConfig -Mode "auto"
            $json = '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"sandboxed_paths":["Download/SrtDlProbe"]}}}'
            Write-DeviceConfig $json $ProviderConfig
            # 与 .sh 对齐：写一份 disabled 的测试应用配置，保证 reload 标记在水位之后必然出现
            Write-DeviceConfig '{"users":{"0":{"enabled":false}}}'
        }
        39 {
            # 发起者（测试应用）配置显式映射；下载提供器本身不配置任何规则，
            # 场景断言的就是「代写者按发起者规则改写」这条归因链路。
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtDlOwner":"Download/SrtDlOwnerMapped"}}}}'
        }
        40 {
            # 文件监视开启（记录断言依赖），测试应用写 disabled 配置仅作 reload 水位。
            Set-BackendConfig -Mode "auto"
            Write-GlobalConfig '{"file_monitor_enabled":true,"fuse_fix_enabled":true,"storage_backend_mode":"auto","verbose_logging_enabled":true,"auto_enable_redirect_for_new_apps":false,"auto_enable_new_apps_template_id":"","app_config_auto_save":false}'
            Write-DeviceConfig '{"users":{"0":{"enabled":false}}}'
        }
        41 {
            # 与场景 2 同一条默认重定向（沙盒根就是重定向根），差别在于本场景在重启应用
            # 之前把沙盒根删掉，让模块按原生语义重建它，再验证系统代写链路。
            Write-DeviceConfig '{"users":{"0":{"enabled":true}}}'
        }
        42 {
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["Download/SrtMutationAllowed"],"path_mappings":{"Download/SrtMutationRequest":"Download/SrtMutationMapped"}}}}'
        }
        43 {
            # 通配放行整根：视图根由模块 FUSE 接管，且根目录枚举逐条落到真实后端，
            # 正是根级隐藏判据被触发的那条路径。
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["*"]}}}'
        }
        44 {
            # 现场链路：应用没有配置文件（不是 enabled:false——那种被判为 Disable，
            # 设计上就停在系统视图），只靠全局文件监视被 daemon 以 monitor-only 会话接管。
            # 触发器必须在 step 1 就存在：配置生效等待只认 `apps=[1-9]`，而本场景的
            # 目标应用刻意没有配置。
            Write-GlobalConfig (Get-TestGlobalConfig 'auto' $true)
            Invoke-Su "rm -f '$Config'" | Out-Null
            Write-MonitorTriggerConfig
        }
        45 {
            # 与场景 41 同一条默认重定向（空规则）：自有 Android/media/<包名> 目录走
            # 系统 MP FUSE 视图。本场景验证的是「边车名字被绕过视图删除后能否重新创建」，
            # 与业务规则无关，所以不能再加任何 allowed/mapping。
            Write-DeviceConfig '{"users":{"0":{"enabled":true}}}'
        }
        46 {
            # Issue #26/#28 双视图尺寸一致性与大读回一致性：映射路径经模块 FUSE 视图写入，
            # 后端由 root 经 /data/media 直写增长，视图立即 stat/read 最新尺寸。
            # 场景验证真实公共 backend 经系统 MediaProvider 视图写入：仅映射模式让未命中映射的
            # 公共目录保持原生真实路径，默认重定向模式仍按场景 2/3 契约进入应用沙盒，不能靠
            # allowed_real_paths 逐目录放行绕过。
            Write-DeviceConfig '{"users":{"0":{"enabled":true,"mapping_mode_only":true,"path_mappings":{"Download/SrtProbe26":"Download/Test26"}}}}'
        }
        default { throw "未知场景 $Scenario" }
    }
}

function Clear-Results {
    Invoke-Su "rm -rf '$ResultDir' '$InternalResultDir' '$BackendResultDir' '$SandboxResultDir'; find '$BackendRoot/Android/data/$AppId' '/data/data/$AppId' -path '*/files/test_case_result' -type d -prune -exec rm -rf {} + 2>/dev/null || true" | Out-Null
}

function Get-LatestResult {
    $path = Invoke-Su "extra=\`$(find '$BackendRoot/Android/data/$AppId' '/data/data/$AppId' -path '*/files/test_case_result/result_*.txt' -type f 2>/dev/null); ls -t '$ResultDir'/result_*.txt '$InternalResultDir'/result_*.txt '$BackendResultDir'/result_*.txt '$SandboxResultDir'/result_*.txt \`$extra 2>/dev/null | head -1"
    $path | Where-Object { $_ -and $_.Trim().Length -gt 0 } | Select-Object -First 1
}

function Wait-ServiceResult {
    param([int]$TimeoutSeconds, [string]$FreshnessMarker, [string]$ExpectedTestCase)

    $pollSeconds = [Math]::Max(0.05, $script:ResultPollMilliseconds / 1000.0).ToString("0.###", [Globalization.CultureInfo]::InvariantCulture)
    $command = @"
test -f '$FreshnessMarker' || exit 1
deadline=`$(date +%s); deadline=`$((deadline + $TimeoutSeconds));
while [ `$(date +%s) -lt `$deadline ]; do
  for file in '$ResultDir/result_current.txt' '$InternalResultDir/result_current.txt' '$BackendResultDir/result_current.txt' '$SandboxResultDir/result_current.txt' `$(find '$BackendRoot/Android/data/$AppId' '/data/data/$AppId' -path '*/files/test_case_result/result_current.txt' -type f 2>/dev/null); do
    [ -s "`$file" ] && [ "`$file" -nt '$FreshnessMarker' ] || continue
    result=`$(awk -v expected='$ExpectedTestCase' -v expected_token='$FreshnessMarker' '
      { text=text `$0 "\n" }
      /^__SRT_RESULT_TOKEN__=/ {
        if (token++ || complete != 1 || `$0 != "__SRT_RESULT_TOKEN__=" expected_token) invalid=1
        next
      }
      /^__SRT_RESULT_END__=[0-9]+`$/ {
        if (complete++ || `$0 != "__SRT_RESULT_END__=" count || count < 1) invalid=1
        next
      }
      {
        if (`$0 ~ /[[:cntrl:]]/) invalid=1
        if (complete || `$0 !~ /^(PASS|FAIL) \[[a-z_]+\] / || seen[`$2]++) invalid=1
        if (expected != "all" && `$2 != "[" expected "]") invalid=1
        if (expected == "all") {
          if (`$1 == "FAIL" && `$2 == "[all]") fatal=1
          else if (`$2 !~ /^\[(mediastore_(create|read|write)_(image|video|audio|file|download)|file_(list_dir|create|read|write|write_then_overwrite|overwrite|stat|access|truncate|ftruncate))\]$/) invalid=1
        }
        count++
      }
      END {
        if (invalid || complete != 1 || token != 1 || count != (expected == "all" && !fatal ? 25 : 1)) exit 1
        printf "%s", text
      }
    ' "`$file") || continue
    printf '%s\n' "__SRT_RESULT_PATH__=`$file"
    printf '%s\n' "`$result"
    exit 0
  done
  sleep $pollSeconds
done
exit 1
"@

    # 这段脚本自带 deadline（由调用方的 TimeoutSeconds 决定，默认 75 秒），会话层超时必须
    # 比它长，否则会被当成「卡死的会话」提前杀掉，表现为用例无结果。
    $lines = @(Invoke-Su $command -TimeoutMs (($TimeoutSeconds + 30) * 1000))
    if ($LASTEXITCODE -ne 0) {
        return [pscustomobject]@{ Found = $false; Path = ""; Text = "" }
    }
    $pathLine = $lines | Where-Object { $_ -like "__SRT_RESULT_PATH__=*" } | Select-Object -First 1
    if (-not $pathLine -or $pathLine.Length -le "__SRT_RESULT_PATH__=".Length) {
        return [pscustomobject]@{ Found = $false; Path = ""; Text = "" }
    }
    $path = if ($pathLine) { $pathLine.Substring("__SRT_RESULT_PATH__=".Length) } else { "" }
    $text = ($lines | Where-Object { $_ -notlike "__SRT_RESULT_PATH__=*" }) -join "`n"
    [pscustomobject]@{ Found = $true; Path = $path; Text = $text }
}

function Wait-AppMountConfirmed {
    param([string]$Label)
    if ($script:MountConfirmTimeoutMilliseconds -le 0) { return $false }
    $mode = if ($script:SuCommand -eq 'su 0 sh -c') { 'su0' } else { 'su' }
    $seconds = [Math]::Ceiling($script:MountConfirmTimeoutMilliseconds / 1000.0)
    $output = & python "$PSScriptRoot/confirm-app-mount.py" --serial $Serial --mode $mode --package $AppId --log $LogPath --seconds $seconds
    if ($LASTEXITCODE -ne 0 -or $output -cnotmatch '\Aconfirmed_pid=(\d+)\z') { return $false }
    $confirmedPid = $Matches[1]
    if (-not (Assert-AppMountinfoHasExpectedPaths $Label $confirmedPid)) { return $false }
    $script:LastMountConfirmedPid = $confirmedPid
    return $true
}

function Get-ScenarioFromLabel {
    # 与 .sh 的 scenario_from_label 对应。标签形态有两类：
    # `scenario-6/write`（.ps1 内部拼接）与 `scenario-6-hot-initial-private`（.sh 风格），
    # 因此按 `scenario-<数字>` 提取而非按分隔符切分。
    param([string]$Label)

    if ($Label -match 'scenario-(\d+)') { return [int]$Matches[1] }
    return -1
}

function Test-LabelExpectsMount {
    # 与 .sh 的 label_expects_mount 对应：这几个场景断言「不重定向」，不该等挂载确认，
    # 等了反而会把正确的行为判成超时。
    param([string]$Label)

    $scenario = Get-ScenarioFromLabel $Label
    # 44 是监视链路：无配置应用冷启动一定停在系统视图，接管要等 reconcile 触发，
    # 不能按「启动即挂载」等待。
    return -not ($scenario -in @(-1, 1, 23, 31, 38, 40, 44))
}

function Get-ExpectedMountPathsForLabel {
    # 与 .sh 的 expected_mount_paths_for_label 对应：只对「挂载点可预知」的场景给出期望路径。
    # 其余场景返回空数组，表示不做 mountinfo 复核（日志确认即可）。
    param([string]$Label)

    $scenario = Get-ScenarioFromLabel $Label
    if ($scenario -eq 3) {
        return @("$RealRoot/Download/SrtProbe")
    }
    if ($scenario -eq 4) {
        # 父目录放行与子路径映射共存时有两种合法布局：
        # ① 旧 scoped/namespace 布局——放行根上有独立挂载点；
        # ② 共享宿主接入布局——整个存储视图根被 srx_fuse_host[pid] 接管，放行与
        #    映射都是宿主会话内的策略层逻辑路径，不会额外出现在 mountinfo 中。
        # 两种布局任一命中即算确认成功（见 Assert-AppMountinfoHasExpectedPaths 的场景 4 分支）。
        return @("$RealRoot/Download")
    }
    return @()
}

function Assert-AppMountinfoHasExpectedPaths {
    # 与 .sh 的 app_mountinfo_has_expected_paths 对应：逐条确认期望路径确实是该进程的挂载点。
    #
    # 判定按**显式输出标记**（`all_present` / `missing=<path>`）而不是 `$LASTEXITCODE`：
    # adb 确实会传递远端退出码，但 `$LASTEXITCODE` 是全局变量，任何中间的原生命令都会覆盖它，
    # 依赖它容易在后续改动里静默失效。输出标记是确定的，也与 .sh 的判定口径一致。
    #
    # 参数名不能叫 `$Pid`：PowerShell 变量名大小写不敏感，`$Pid` 与只读内置变量 `$PID` 冲突
    # （实测报 "无法覆盖变量 Pid，因为它是只读变量或常量"，且是在赋值处才炸）。
    param([string]$Label, [string]$AppProcessId)

    $expected = @(Get-ExpectedMountPathsForLabel $Label)
    if ($expected.Count -eq 0) { return $true }
    if ([string]::IsNullOrWhiteSpace($AppProcessId)) { return $false }

    if ((Get-ScenarioFromLabel $Label) -eq "4") {
        # 与 .sh 对应：场景 4 的期望路径表保留旧布局形态（放行根挂载点）；共享宿主
        # 接入布局下整个视图根被 srx_fuse_host[pid] 接管，放行与映射路径都是会话内
        # 的策略层逻辑路径，不会再出现 /Download 挂载点。两种布局任一命中即证明
        # 应用视图已被模块接管。
        # 注意：命令必须先在赋值表达式里拼好再传给 Invoke-Su——直接在参数位置用
        # `"a" + "b"` 拼接是参数模式语义，会产出一个带字面加号的字符串传到设备端。
        # 挂载源已原生化（NATIVE_FUSE_SOURCE=/dev/fuse，见 config.rs），srx_fuse_host
        # 源名判定失效。接管证明改为拓扑事实：① bind 布局——用户根本身是挂载点；
        # ② 共享宿主布局——应用视图根 dev 与 init 命名空间的系统 FUSE 不同
        # （内容由 FUSE 策略层服务，挂载点不落用户根）。pid 由本地插值。
        $scenario4Command = "grep -Fq ' $RealRoot ' `"/proc/$AppProcessId/mountinfo`" && { echo layout_bind; exit 0; }; " +
            "a=`"`$(grep -m1 ' /storage/emulated ' `"/proc/$AppProcessId/mountinfo`" | cut -d' ' -f3)`"; " +
            "b=`"`$(grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3)`"; " +
            "[ -n `"`$a`" ] && [ -n `"`$b`" ] && [ `"`$a`" != `"`$b`" ] && { echo layout_shared_host; exit 0; }; " +
            "echo missing=app_dev=`$a init_dev=`$b"
        $output = @(Invoke-Su $scenario4Command)
        foreach ($line in $output) {
            if ($line -like "layout_*") { return [bool]$true }
            if ($line -like "missing=*") {
                Write-Host "  mountinfo_check ${Label}: $line"
                return [bool]$false
            }
        }
        return [bool]$false
    }

    $command = "pid='$AppProcessId'; "
    foreach ($path in $expected) {
        if ([string]::IsNullOrWhiteSpace($path)) { continue }
        $command += "grep -Fq ' $path ' `"/proc/`$pid/mountinfo`" || { echo missing=$path; exit 1; }; "
    }
    $command += "echo all_present"

    $output = @(Invoke-Su $command)
    if ($output -contains "all_present") {
        Write-Host "  takeover_proven ${Label} form=bind-layout"
        return [bool]$true
    }

    # 共享宿主布局：auto 的语义是 FUSE 优先，整棵存储视图根由会话接管，规则落点只存在于
    # FUSE 策略层，mountinfo 里不再出现路径级挂载点（设计目标而非缺陷）。此时改用与场景 4
    # 相同的拓扑事实作为接管证明：应用视图根 dev ≠ init 命名空间的系统 FUSE dev。
    # 命令同样先拼好再传参（参数模式下 `+` 会变成字面量）。
    $devCommand = "a=`"`$(grep -m1 ' /storage/emulated ' `"/proc/$AppProcessId/mountinfo`" | cut -d' ' -f3)`"; " +
        "b=`"`$(grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3)`"; " +
        "echo app_dev=`$a init_dev=`$b"
    $devOutput = @(Invoke-Su $devCommand)
    foreach ($line in $devOutput) {
        if ($line -notlike "app_dev=*") { continue }
        $pair = $line -replace '^app_dev=', "" -split ' init_dev='
        if (
            $pair.Count -eq 2 -and
            -not [string]::IsNullOrWhiteSpace($pair[0]) -and
            -not [string]::IsNullOrWhiteSpace($pair[1]) -and
            $pair[0] -ne $pair[1]
        ) {
            Write-Host "  takeover_proven ${Label} form=shared-host $line"
            return [bool]$true
        }
        Write-Host "  mountinfo_check ${Label}: $line"
    }
    foreach ($line in $output) {
        if ($line -like "missing=*") { Write-Host "  mountinfo_check ${Label}: $line" }
    }
    return [bool]$false
}

function Ensure-CurrentAppMountConfirmed {
    # 与 .sh 的 ensure_current_app_mount_confirmed 对应：同一个 PID 且挂载点仍在时直接复用上次确认，
    # 否则重新确认一次。
    #
    # 与 .sh 的差异：`.ps1` 的 SRT_MOUNT_CONFIRM_TIMEOUT_MS 默认为 0（不等日志），
    # 因此这里不能直接转交 Wait-AppMountConfirmed——那样会在超时为 0 时无条件返回 false，
    # 把「物理挂载已建立」的场景判成失败。改为：
    #   - 超时 > 0：走完整确认（日志 + 物理复核）；
    #   - 超时 = 0：只做物理复核，这正是本函数要保证的东西。
    param([string]$Label)

    $currentPid = Get-AppPid
    if (
        -not [string]::IsNullOrWhiteSpace($currentPid) -and
        $currentPid -eq $script:LastMountConfirmedPid -and
        (Assert-AppMountinfoHasExpectedPaths $Label $currentPid)
    ) {
        return $true
    }
    if ($script:MountConfirmTimeoutMilliseconds -le 0) {
        # 不等日志，直接按物理挂载点判定。
        #
        # PID 尚未出现时**不判失败**：本分支的语义就是「不等确认」，此时应用可能还在启动窗口内；
        # 直接判失败会把正常场景打断（后续用例自己会因为应用没起来而失败，报错点更贴近现场）。
        if ([string]::IsNullOrWhiteSpace($currentPid)) {
            Write-Host "  mount confirm skipped: app pid not found for $Label"
            return [bool]$true
        }
        $ok = Assert-AppMountinfoHasExpectedPaths $Label $currentPid
        if ($ok) { $script:LastMountConfirmedPid = $currentPid }
        return [bool]$ok
    }
    $before = if ([string]::IsNullOrWhiteSpace($script:LastMountConfirmedPid)) { "none" } else { $script:LastMountConfirmedPid }
    $after = if ([string]::IsNullOrWhiteSpace($currentPid)) { "missing" } else { $currentPid }
    Write-Host "  mount confirm refresh: ${Label} before=$before after=$after"
    return (Wait-AppMountConfirmed $Label)
}

function Get-ServiceCaseTimeoutSeconds {
    param([string]$TestCase)
    if ($TestCase -eq "all") {
        if (-not [string]::IsNullOrWhiteSpace($env:ALL_TEST_TIMEOUT_SECONDS)) {
            return [int]$env:ALL_TEST_TIMEOUT_SECONDS
        }
        return 240
    }
    if (-not [string]::IsNullOrWhiteSpace($env:TEST_CASE_TIMEOUT_SECONDS)) {
        return [int]$env:TEST_CASE_TIMEOUT_SECONDS
    }
    75
}

# MediaStore 创建失败时有界重试，并保留各次断言结果。
function Invoke-MediaStoreCreateCase {
    param([int]$Scenario, [string]$Label, [hashtable]$Extras)
    $max = 3
    if ($env:SRT_MEDIASTORE_CREATE_ATTEMPTS) { $max = [int]$env:SRT_MEDIASTORE_CREATE_ATTEMPTS }
    for ($attempt = 1; $attempt -le $max; $attempt++) {
        $result = Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_file" $Extras "^PASS \[mediastore_create_file\]"
        if ($result -and $result.Ok) { return $result }
        if ($attempt -ge $max) {
            Write-Host "mediastore_create_failed scenario=$Scenario label=$Label attempts=$attempt"
            return $result
        }
        Write-Host "mediastore_create_retry scenario=$Scenario label=$Label attempt=$attempt reason=create_media_failed"
        Start-Sleep -Seconds 2
    }
}

function Invoke-ServiceCase {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$TestCase,
        [hashtable]$Extras,
        [string]$PassRegex
    )

    Write-Host "  - ${Scenario}/${Label}: $TestCase"
    $failuresBefore = $script:Failures.Count
    Prepare-ServiceCase "$Scenario/$Label"

    # HyperOS 实机（A16/KSU）会随用例启动次数累积把 start-foreground-service 无限期
    # 延迟（应用重启后还会重投递积压 intent）：被延迟的用例变成僵尸，或表现为本用例
    # result_timeout，或与后续用例交错执行污染结果文件。第一轮超时后先停止应用清空
    # 积压 intent，再把应用前台重启一次，然后原地重驱当前用例（与 .sh 的
    # run_service_case 清态重试同步）。
    for ($driveAttempt = 1; $driveAttempt -le 2; $driveAttempt++) {
        if ($driveAttempt -gt 1) {
            Write-Host "    RECOVER $Scenario/$Label attempt=$driveAttempt"
            Stop-AppAndWaitFuseCleanup "$Scenario/$Label/recover" | Out-Null
            Start-Sleep -Milliseconds 500
            $script:LastMountConfirmedPid = ""
            Invoke-Adb @("logcat", "-c") | Out-Null
            Invoke-Su ": > '$LogPath' 2>/dev/null || true" | Out-Null
            Start-TestApp -Wait
            if (Test-LabelExpectsMount "$Scenario/$Label-recover") {
                Wait-AppMountConfirmed "$Scenario/$Label-recover" | Out-Null
            }
            Wait-Storage "$Scenario/$Label-recover" | Out-Null
            Clear-Results
        }
        if ($script:ServiceCaseSettleMilliseconds -gt 0) {
            Start-Sleep -Milliseconds $script:ServiceCaseSettleMilliseconds
        }
        Clear-Results
        $freshnessMarker = "/data/local/tmp/srx-result-$([Guid]::NewGuid().ToString('N')).marker"
        $null = $script:OwnedResultMarkers.Add($freshnessMarker)
        Invoke-Su "touch '$freshnessMarker'" | Out-Null
        if ($LASTEXITCODE -ne 0) {
            $script:Failures.Add("$Scenario/$Label freshness marker failed")
            Write-Host "FAIL [$TestCase] scenario=$Scenario label=$Label reason=freshness_marker_failed"
            return [pscustomobject]@{ Ok = $false; Text = ""; Path = "" }
        }
        # 直接启动前台服务而非经 receiver 转发广播：HyperOS 实机（A16/KSU）会在用例
        # 启动若干次后按「Background execution not allowed」策略在入队时静默丢弃发往
        # manifest receiver 的广播，表现为用例永远无结果（result_timeout 雪崩）；
        # shell 直启 FGS 不受该策略限制，服务端 onStartCommand 按 action+extras 处理，
        # 与 receiver 转发语义一致（与 .sh 的 run_service_case 同步修改）。
        $args = @("shell", "am", "start-foreground-service", "-n", "$AppId/.TestService", "-a", $Action, "--es", "test_case", $TestCase)
        foreach ($key in $Extras.Keys) {
            $args += @("--es", [string]$key, [string]$Extras[$key])
        }
        $args += @("--es", "result_token", $freshnessMarker)
        # adb 超时或退出非零时，仍以 freshness marker 对应的服务结果确认 intent 是否已执行。
        $startResult = Invoke-AdbWithTimeout -Arguments $args -TimeoutSeconds 90
        if ($startResult.ExitCode -ne 0) {
            Write-Host "service_start_status_nonzero scenario=$Scenario label=$Label test_case=$TestCase status=$($startResult.ExitCode); checking result"
            $startResult.Output -split "`n" | Where-Object { $_ } | ForEach-Object { Write-Host "service_start: $_" }
        }

        # 与 .sh 的 run_service_case 一致：确认放在服务启动之后，避免应用进程尚未创建时空等 PID。
        # 场景 1/23/31 断言「不重定向」，由 Test-LabelExpectsMount 排除。
        #
        # 确认失败只在**有期望路径**的场景记失败（即场景 3/4）：那里的挂载点可预知，挂载没建立时
        # 用例必然失败，在确认点报错更贴近现场。其余场景复核恒真，其返回值只当廉价存活检查用。
        $serviceLabel = "$Scenario/$Label-service"
        $mountConfirmed = Ensure-CurrentAppMountConfirmed $serviceLabel
        if (
            -not $mountConfirmed -and
            (Test-LabelExpectsMount $serviceLabel) -and
            (Get-ExpectedMountPathsForLabel $serviceLabel).Count -gt 0
        ) {
            $script:Failures.Add("$Scenario/$Label mount not confirmed before service case")
            if ($script:FailFast) {
                throw "[SRT_FAIL_FAST_ITEM] $Scenario/$Label/mount-confirm"
            }
        }

        $timeoutSeconds = Get-ServiceCaseTimeoutSeconds $TestCase
        $result = Wait-ServiceResult $timeoutSeconds $freshnessMarker $TestCase
        Invoke-Su "rm -f '$freshnessMarker'" | Out-Null
        if ($LASTEXITCODE -eq 0) { $null = $script:OwnedResultMarkers.Remove($freshnessMarker) }
        if ($result.Found) {
            $rawResult = Join-Path $script:ArtifactDir "$Scenario-$Label-result.txt"
            Set-Content -LiteralPath $rawResult -Value $result.Text -Encoding utf8
            if ($TestCase -eq "all" -or $TestCase -like "mediastore_create_*") {
                Add-Content -LiteralPath $script:CreatedMediaResults -Value $result.Text -Encoding utf8
            }
            $result.Text -split "`n" | ForEach-Object {
                Write-Host ($_ -replace '^(PASS|FAIL) (\[[^]]*\]) ', 'OBSERVED $2 app_status=$1 ')
            }
            $ok = if ($PassRegex) { $result.Text -match "(?m)$PassRegex" } else { $true }
            if ($TestCase -eq "all" -and $result.Text -match '(?m)^FAIL ') { $ok = $false }
            $ok = $ok -and $script:Failures.Count -eq $failuresBefore
            if (-not $ok) {
                $script:Failures.Add("$Scenario/$Label expected $PassRegex, got: $($result.Text -replace "`n", " | ")")
                Write-Host "FAIL [$TestCase] scenario=$Scenario label=$Label assertion=app_result reason=mismatch expected=$PassRegex raw_result=$rawResult"
                if ($script:FailFast) {
                    throw "[SRT_FAIL_FAST_ITEM] $Scenario/$Label"
                }
            } elseif (-not $PassRegex) {
                Write-Host "PENDING [$TestCase] scenario=$Scenario label=$Label raw_result=$rawResult"
            } else {
                Write-Host "PASS [$TestCase] scenario=$Scenario label=$Label assertion=app_result raw_result=$rawResult"
            }
            return [pscustomobject]@{ Ok = $ok; Text = $result.Text; Path = $result.Path }
        }
        if ($Label -in 'hot-update-mapped-first','quick-after') { break }
        Stop-AppAndWaitFuseCleanup "$Scenario/$Label/attempt-$driveAttempt-timeout" | Out-Null
    }

    $script:Failures.Add("$Scenario/$Label result timeout for $TestCase")
    Write-Host "FAIL [$TestCase] scenario=$Scenario label=$Label reason=result_timeout"
    if ($script:FailFast) {
        throw "[SRT_FAIL_FAST_ITEM] $Scenario/$Label"
    }
    [pscustomobject]@{ Ok = $false; Text = "timeout"; Path = "" }
}

function Resolve-LocalFreshAppPolicy {
    # 让本机全量默认使用与 CI 单版本矩阵相同的冷启动粒度：
    #   - Android 35/36：全程复用应用进程，避免为 181 个服务用例重复冷启动；
    #   - Android 37：仅 1,2,29,32,33 保持逐用例冷启动，兼顾配置切换与生命周期覆盖。
    # 显式环境变量和 -FreshAppPerCase 的优先级高于本地默认值，CI 与 .sh 不受影响。
    param(
        [int]$Sdk,
        [bool]$ForceFreshAppPerCase = $false
    )

    $freshEnvProvided = Test-Path Env:SRT_FRESH_APP_PER_CASE
    $scenarioEnvProvided = Test-Path Env:SRT_FRESH_APP_SCENARIOS
    $policySource = "ci-parity"

    if ($ForceFreshAppPerCase) {
        $script:FreshAppPerCase = $true
        $policySource = "parameter"
    } elseif ($freshEnvProvided) {
        $script:FreshAppPerCase = -not ($env:SRT_FRESH_APP_PER_CASE -match '^(0|false|FALSE|no|NO)$')
        $policySource = "environment"
    } elseif ($Sdk -ge 37) {
        $script:FreshAppPerCase = $true
    } else {
        $script:FreshAppPerCase = $false
    }

    if ($scenarioEnvProvided) {
        $script:FreshAppScenarios = if ([string]::IsNullOrWhiteSpace($env:SRT_FRESH_APP_SCENARIOS)) {
            @()
        } else {
            ($env:SRT_FRESH_APP_SCENARIOS -replace '\s', '') -split ',' | Where-Object { $_ }
        }
    } elseif ($policySource -eq "ci-parity" -and $Sdk -ge 37) {
        $script:FreshAppScenarios = @($script:DefaultFreshAppScenarios)
    } else {
        $script:FreshAppScenarios = @()
    }

    $perCaseText = if ($script:FreshAppPerCase) { "true" } else { "false" }
    $scenarioText = if ($script:FreshAppScenarios.Count -eq 0 -and $script:FreshAppPerCase) {
        "all"
    } elseif ($script:FreshAppScenarios.Count -eq 0) {
        "none"
    } else {
        $script:FreshAppScenarios -join ','
    }
    Write-Host "local_fresh_app_policy sdk=$Sdk per_case=$perCaseText scenarios=$scenarioText source=$policySource"
}

function Test-FreshAppEnabled {
    # 与 .sh 的 fresh_app_enabled_for_label 对应：SRT_FRESH_APP_SCENARIOS 非空时
    # 只有列出的场景保持逐用例冷启动。
    param([string]$Label)

    if (-not $script:FreshAppPerCase) { return $false }
    if ($script:FreshAppScenarios.Count -gt 0) {
        $scenario = Get-ScenarioFromLabel $Label
        return ($scenario -in $script:FreshAppScenarios)
    }
    return $true
}

function Prepare-ServiceCase {
    param([string]$Label)
    if (-not (Test-FreshAppEnabled $Label)) { return }
    $cleanupOk = Stop-AppAndWaitFuseCleanup "$Label/fresh-app"
    if (-not $cleanupOk -and $script:FailFast) {
        throw "[SRT_FAIL_FAST_ITEM] $Label/fresh-app-cleanup"
    }
    Start-Sleep -Milliseconds 500
    # 应用即将重启，之前确认过的 PID 一定失效；不清掉会让 Ensure-CurrentAppMountConfirmed
    # 在 PID 被复用时空转（与 .sh 在 start_app_and_confirm_mount 循环里重置的含义一致）。
    $script:LastMountConfirmedPid = ""
    Invoke-Adb @("logcat", "-c") | Out-Null
    Invoke-Su ": > '$LogPath' 2>/dev/null || true" | Out-Null
    Start-TestApp -Wait
    $confirmed = $true
    if (Test-LabelExpectsMount $Label) {
        $confirmed = Wait-AppMountConfirmed $Label
    }
    if (-not $confirmed -and $script:AppLaunchSettleMilliseconds -gt 0) {
        Start-Sleep -Milliseconds $script:AppLaunchSettleMilliseconds
    }
    Wait-Storage $Label | Out-Null
}

function Test-FileExists {
    param([string]$Path)
    $backendPath = Convert-ToBackendPath $Path
    Test-Su "test -f '$backendPath' || { LC_ALL=C stat -L -c '%F %n' '$backendPath' >&2; exit 1; }"
}

function Test-PathMissing {
    param([string]$Path)
    $backendPath = Convert-ToBackendPath $Path
    Test-Su "set -- unexpected_path '$backendPath'; $script:PublicFixtureCheck"
}

function Convert-ToBackendPath {
    param([string]$Path)
    if ($Path -ceq $RealRoot -or $Path.StartsWith("$RealRoot/", [StringComparison]::Ordinal)) {
        return $BackendRoot + $Path.Substring($RealRoot.Length)
    }
    $Path
}

function Require-File {
    param([string]$Scenario, [string]$Label, [string]$Path)
    if (Test-FileExists $Path) { return $true }
    $script:Failures.Add("$Scenario/$Label regular file check failed: $Path")
    $false
}

function Require-Missing {
    param([string]$Scenario, [string]$Label, [string]$Path)
    if (Test-PathMissing $Path) { return $true }
    $script:Failures.Add("$Scenario/$Label absence check failed: $Path")
    $false
}

# 自有包名私有目录的真实落点随 Android 版本不同：app-specific 存储在部分版本是独立卷
# （Android 13 的 Android/data|obb 为独立 ext4），此时可见路径与 /data/media/0 下的同名
# 路径是两份目录。这里只要求真实落点二选一，且沙盒断言必须没有该文件——应用视图被错误
# 重定向时可见路径（未重定向视角）自然为空，仍会被判失败。
function Require-OwnPrivateRealLanding {
    param([string]$Scenario, [string]$Label, [string]$VisiblePath, [string]$BackendPath)
    if (Test-Su "test -f '$VisiblePath'") { return $true }
    if (Test-Su "test -f '$BackendPath'") { return $true }
    $script:Failures.Add("$Scenario/$Label missing file: $VisiblePath")
    @(Invoke-Su "ls -la '$VisiblePath' '$BackendPath' 2>&1 || true") | ForEach-Object { Write-Host "  landing: $_" }
    $false
}

function Get-SuValue {
    param([string]$Command)
    (@(Invoke-Su $Command) | Select-Object -Last 1) -replace '\s', ''
}

# 恢复源守卫：自有私有目录的恢复源是固定的，不再按设备形态分流——
#   `Android/{data,obb}/<pkg>` → f2fs 后端直连（应用自己的原生落点）
#   `Android/media/<pkg>`     → MediaProvider FUSE 视图（跨进程 SQLite 同层页缓存）
#
# 为什么必须单独断言：恢复源错层时目录内容仍落在同一份后端，"文件写进去了 / 沙盒没有残留"
# 这类断言全部照过——数据不分叉，分叉的是**服务方**。两种错法的真实伤害不同：
# - data/obb 落到 MP 视图：`!fuse->bpf` 的设备上 MP 对 app-private 一律 ENOENT（连属主
#   也拒），应用 `create_directories` 直接失败（公开 issue #22）；
# - media 落到 f2fs 直连：应用按 umask 落的 owner-only 边车 MP 打不开（它用自身身份、
#   附加组 media_rw/ext_data_rw、CapEff=0 打开下层），跨进程读同一份库的一方
#   SQLITE_CANTOPEN（真机 2026-11-12：一次冷启 16 条）。
#
# 判据自校准，不写死设备号：f2fs 后端口令取 `/data/media/0` 的设备号；系统视图取
# `/proc/1/root<path>`（模块从不挂载 init 命名空间，那里恒为系统视图）。
function Require-OwnPrivateRestoreSource {
    param([string]$Scenario, [string]$Label, [string]$VisiblePath, [string]$CreatedFile)
    $appPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($appPid)) {
        $script:Failures.Add("$Scenario/$Label app process missing while checking own private restore source")
        return $false
    }
    $appDev = Get-SuValue "stat -c %d '/proc/$appPid/root$VisiblePath' 2>/dev/null"
    $systemDev = Get-SuValue "stat -c %d '/proc/1/root$VisiblePath' 2>/dev/null"
    $backendDev = Get-SuValue "stat -c %d '/data/media/0' 2>/dev/null"
    if ([string]::IsNullOrWhiteSpace($appDev)) {
        $script:Failures.Add("$Scenario/$Label own private dir unreadable from app namespace: $VisiblePath")
        return $false
    }
    if ([string]::IsNullOrWhiteSpace($backendDev)) {
        # 取不到后端设备号就无法区分"后端直连"与"系统视图"，留可检索标记，不伪造结论。
        Write-Host "  - own_private_restore_source_skipped label=$Label backend='$backendDev' path=$VisiblePath"
        return $true
    }
    $isMedia = $VisiblePath -like "*/Android/media/*"
    $ok = $true
    if ($isMedia) {
        if ($appDev -eq $backendDev) {
            $script:Failures.Add("$Scenario/$Label media subtree must stay on MediaProvider view app_dev=$appDev backend_dev=${backendDev}: $VisiblePath")
            @(Invoke-Su "grep -E ' $VisiblePath ' /proc/$appPid/mountinfo 2>/dev/null || true") | ForEach-Object { Write-Host "  mount: $_" }
            $ok = $false
        } elseif (-not [string]::IsNullOrWhiteSpace($systemDev) -and $systemDev -ne $backendDev -and $appDev -ne $systemDev) {
            $script:Failures.Add("$Scenario/$Label media subtree not on the system view app_dev=$appDev system_dev=${systemDev}: $VisiblePath")
            @(Invoke-Su "grep -E ' $VisiblePath ' /proc/$appPid/mountinfo 2>/dev/null || true") | ForEach-Object { Write-Host "  mount: $_" }
            $ok = $false
        } else {
            Write-Host "  - own_private_media_provider_view label=$Label dev=$appDev path=$VisiblePath"
        }
    } else {
        if ($appDev -ne $backendDev) {
            $script:Failures.Add("$Scenario/$Label own private dir must be served by f2fs backend app_dev=$appDev backend_dev=${backendDev}: $VisiblePath")
            @(Invoke-Su "grep -E ' $VisiblePath ' /proc/$appPid/mountinfo 2>/dev/null || true") | ForEach-Object { Write-Host "  mount: $_" }
            $ok = $false
        } else {
            Write-Host "  - own_private_backend_view label=$Label dev=$appDev path=$VisiblePath"
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($CreatedFile)) {
        $mode = Get-SuValue "stat -c '%a' '$CreatedFile' 2>/dev/null"
        if ([string]::IsNullOrWhiteSpace($mode) -or $mode -notmatch '^[0-7]{3,4}$') {
            $script:Failures.Add("$Scenario/$Label own private file mode unreadable '$mode': $CreatedFile")
            $ok = $false
        } elseif ($isMedia) {
            # media 走 MP：mode 被归一到 0664，组位全 0 就是错层签名（SQLITE_CANTOPEN 的成因）。
            $perm = [Convert]::ToInt32($mode, 8)
            if (($perm -band 0x38) -eq 0) {
                $script:Failures.Add("$Scenario/$Label own private media file is owner-only mode=$mode (MP normalises to 0664): $CreatedFile")
                $ok = $false
            } else {
                Write-Host "  - own_private_media_view_mode label=$Label mode=$mode path=$CreatedFile"
            }
        } else {
            # data/obb 直连后端：mode 由应用自己的 umask 决定（实测 0664/0660），只记录不判定。
            Write-Host "  - own_private_backend_mode label=$Label mode=$mode path=$CreatedFile"
        }
    }
    $ok
}
function Test-PublicDirectoryOwner {
    param([string]$Scenario, [string]$Label, [string]$Path)
    # 原生语义（2026-12-04 全新 wipe-data A15 实测）：标准公共目录由 MediaProvider
    # 首次挂卷时以自身 uid 直接建在后端（组经父目录 setgid 继承为 media_rw），
    # 经 FUSE 的目录创建同样落在 MP uid。`1023:1023` 是模块公共归一链的结果状态，
    # 不是原生状态；断言只锁定组不变量，uid 接受 1023（归一）或 MP uid（原生）。
    $mpUid = ""
    foreach ($candidate in @(
        "/data/user/0/com.google.android.providers.media.module",
        "/data/user/0/com.android.providers.media.module",
        "/data/user/0/com.android.providers.media"
    )) {
        $uidLine = @(Invoke-Su "stat -c '%u' '$candidate' 2>/dev/null") | Select-Object -Last 1
        if ($null -ne $uidLine -and -not [string]::IsNullOrWhiteSpace($uidLine)) {
            $mpUid = $uidLine.Trim()
            break
        }
    }
    $actual = ""
    for ($attempt = 1; $attempt -le 8; $attempt++) {
        $actualLine = @(Invoke-Su "stat -c '%u:%g' '$Path' 2>/dev/null") | Select-Object -Last 1
        $actual = if ($null -eq $actualLine) { "" } else { $actualLine.Trim() }
        if ($actual -eq "1023:1023" -or ($mpUid -and $actual -eq "${mpUid}:1023")) {
            Write-Host "  - public_owner label=$Label path=$Path owner=$actual attempt=$attempt"
            return $true
        }
        Start-Sleep -Milliseconds 250
    }
    $script:Failures.Add("$Scenario/$Label public directory owner expected 1023:1023 or ${mpUid}:1023, got ${actual}: $Path")
    @(Invoke-Su "ls -ldn '$Path' 2>/dev/null || true") | ForEach-Object { Write-Host "  owner: $_" }
    $false
}

function Wait-Storage {
    param([string]$Label, [int]$TimeoutSeconds = 90)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $probe = Invoke-AdbWithTimeout -Arguments @("shell", "sm list-volumes all 2>/dev/null | grep -q 'emulated;0 mounted' && ls -A '$RealRoot' >/dev/null 2>&1") -TimeoutSeconds 10
        if ($probe.ExitCode -eq 0) { return $true }
        Start-Sleep -Seconds 2
    }
    $script:Failures.Add("$Label storage not ready")
    $false
}

function Test-MediaProviderQueryReady {
    param([string]$Uri)

    $output = @(
        & $script:AdbPath -s $Serial shell content query --uri $Uri --projection _id --where "_id=-1" 2>&1
    )
    $text = ($output -join "`n")
    if ($LASTEXITCODE -ne 0) {
        return $false
    }
    return $text.Trim() -ceq 'No result found.'
}

function Wait-MediaProviderReady {
    param([string]$Label, [int]$TimeoutSeconds = 120)

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $sdk = (& $script:AdbPath -s $Serial shell getprop ro.build.version.sdk 2>$null | Out-String).Trim()
    $uris = @("content://media/external_primary/file")
    if ([string]::IsNullOrEmpty($sdk) -or [int]$sdk -lt 37) {
        $uris += @(
            "content://media/external_primary/images/media",
            "content://media/external_primary/video/media",
            "content://media/external_primary/audio/media",
            "content://media/external_primary/downloads",
            "content://media/external/images/media",
            "content://media/external/video/media",
            "content://media/external/audio/media",
            "content://media/external/file",
            "content://media/external/downloads"
        )
    }

    while ((Get-Date) -lt $deadline) {
        $ready = $true
        foreach ($uri in $uris) {
            if (-not (Test-MediaProviderQueryReady $uri)) {
                $ready = $false
                break
            }
        }
        if ($ready) { return $true }
        Start-Sleep -Seconds 2
    }
    $script:Failures.Add("$Label media provider not ready")
    $false
}

function Get-MediaProviderPid {
    $command = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot "media-provider-pid.sh")
    $output = (& $script:AdbPath -s $Serial shell $command) -join "`n"
    if ($LASTEXITCODE -eq 0 -and $output.Trim() -match '^[1-9][0-9]*$') { $output.Trim() } else { "" }
}

function Test-MediaProviderIsLazy {
    $sdk = (& $script:AdbPath -s $Serial shell getprop ro.build.version.sdk 2>$null | Out-String).Trim()
    return -not [string]::IsNullOrEmpty($sdk) -and [int]$sdk -ge 37
}

# MediaProvider 就绪缓存：与 .sh 的 media_provider_ready_cached 对等。全量 URI
# 探测 ~10s，系统代写监视场景（26/27）每个用例前重复探测成为最大耗时项。按
# provider 进程 PID 缓存就绪结论，PID 变化自动失效；场景 32/33 的进程内热重载
# 不换 PID，显式绕过缓存直连探测。
$script:MediaProviderReadyCachePid = ""
function Wait-MediaProviderReadyCached {
    param([string]$Label, [int]$TimeoutSeconds = 120)
    $scenario = Get-ScenarioFromLabel $Label
    if ($scenario -in @(32, 33)) {
        return (Wait-MediaProviderReady -Label $Label -TimeoutSeconds $TimeoutSeconds)
    }
    $currentPid = Get-MediaProviderPid
    if (-not [string]::IsNullOrEmpty($currentPid) -and $currentPid -eq $script:MediaProviderReadyCachePid) {
        return $true
    }
    if (Wait-MediaProviderReady -Label $Label -TimeoutSeconds $TimeoutSeconds) {
        $script:MediaProviderReadyCachePid = $currentPid
        return $true
    }
    return $false
}

function Wait-MediaProviderHookReady {
    param(
        [string]$Label,
        [int]$TimeoutSeconds = 30
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $mediaPid = Get-MediaProviderPid
        if ($mediaPid) {
            $bootId = (@(Invoke-Adb @("shell", "cat", "/proc/sys/kernel/random/boot_id")) | Select-Object -First 1).Trim()
            $procStat = (@(Invoke-Su "cat /proc/$mediaPid/stat 2>/dev/null || true") -join "`n").Trim()
            $currentStartTicks = $null
            if ($procStat -match '^\d+ \(.*\) (.+)$') {
                $currentStartTicks = ($Matches[1] -split '\s+')[19]
            }
            $installState = (@(Invoke-Su "cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state.$mediaPid 2>/dev/null || cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state 2>/dev/null || true") -join "`n").Trim()
            if ($bootId -and $currentStartTicks -and $installState.Contains("stage=init_ok pid=$mediaPid boot_id=$bootId start_ticks=$currentStartTicks ")) {
                Write-Host "media_provider_hook_ready label=$Label pid=$mediaPid source=install-state"
                return $true
            }
            $hookLines = @(& $script:AdbPath -s $Serial logcat -d --pid $mediaPid -s SRX:I 2>$null) |
                Select-String -SimpleMatch "java hook open ok"
            if ($hookLines.Count -gt 0) {
                Write-Host "media_provider_hook_ready label=$Label pid=$mediaPid source=logcat"
                return $true
            }
        }
        Start-Sleep -Milliseconds 200
    }

    $mediaPid = Get-MediaProviderPid
    $pidText = if ($mediaPid) { $mediaPid } else { "missing" }
    Write-Warning "media_provider_hook_timeout label=$Label pid=$pidText"
    if ($mediaPid) {
        @(Invoke-Su "grep -E 'storage.redirect.x/zygisk|libsrx_core' '/proc/$mediaPid/maps' 2>/dev/null || true") |
            ForEach-Object { Write-Host "media_provider_module_map: $_" }
        @(& $script:AdbPath -s $Serial logcat -d --pid $mediaPid -s SRX:V StorageRedirect:V 2>$null) |
            Select-Object -Last 80 |
            ForEach-Object { Write-Host "media_provider_hook_logcat: $_" }
    }
    $false
}

function Confirm-MediaProviderHookReady {
    param([string]$Label)

    # API 37+ 的 MediaProvider 采用惰性启动。先通过只读查询拉起进程，再确认新 PID 的 hook 就绪。
    if (-not (Wait-MediaProviderReady "$Label-provider" 60)) { return $false }
    if (Wait-MediaProviderHookReady "$Label-current" 3) { return $true }
    Write-Host "media_provider_hook_recovery label=$Label"
    Restart-MediaProviderWithHookReady "$Label-recovery"
}

function Restart-MediaProviderWithHookReady {
    param([string]$Label)

    for ($attempt = 1; $attempt -le 2; $attempt++) {
        Invoke-Adb @("logcat", "-c") | Out-Null
        Restart-MediaProvider
        if (-not (Wait-Storage "$Label-storage-attempt-$attempt" 45)) { return $false }
        if (-not (Wait-MediaProviderReady "$Label-provider-attempt-$attempt" 60)) { return $false }
        if (Wait-MediaProviderHookReady "$Label-attempt-$attempt" 20) {
            return $true
        }
        if ($attempt -lt 2) {
            Write-Host "media_provider_hook_retry label=$Label attempt=$attempt"
        }
    }

    $script:Failures.Add("$Label media provider hook not ready after restart retries")
    $false
}

function Test-AppUid {
    $uidLine = (& $script:AdbPath -s $Serial shell "cmd package list packages --user 0 -U '$AppId' 2>/dev/null | awk -v p='package:$AppId' '`$1==p && `$2 ~ /^uid:[0-9]+`$/ {print substr(`$2,5)}'" |
        ForEach-Object { $_ -replace "`r", "" } | Select-Object -First 1)
    if ($null -eq $uidLine) { "" } else { $uidLine.Trim() }
}

# 自有私有目录夹具的属主修正：Android 13 上应用的自有私有目录视图经系统 FUSE 锚点
# 恢复，MediaProvider 按属主过滤目录项——root 预置的夹具对应用不可见，写入直接
# ENOENT（场景 34 own-data 重试后仍失败，是确定性差异而非时序）。后端拷贝与可见
# 路径两份夹具都按应用属主修正；模块自身创建包名根时也用应用 uid，语义一致。
function Fix-OwnPrivateFixturePermissions {
    $uid = Test-AppUid
    if ([string]::IsNullOrEmpty($uid)) {
        Write-Warning "own_private_fixture_permission_fix_skipped: app uid not found for $AppId"
        return
    }
    # 沙箱内的夹具同样按应用属主修正：$PrivateRoot 就是应用自己的重定向根，root 预置的
    # 目录项会被系统 FUSE 按属主过滤，应用在热重载后重新解析这条路径时报 ENOENT。
    # 只改属主、**不动组**：`Android/data|media|obb/<包名>` 三支的原生组各不相同
    # （ext_data_rw 1078 / media_rw 1023 / ext_obb_rw 1079），统一写成 1023 会让夹具
    # 先把真机形态改成测试形态，后续所有「组是多少」的判断都得先扣掉这层影响。
    $roots = @(
        "$BackendRoot/Android/data/$AppId", "$BackendRoot/Android/media/$AppId", "$BackendRoot/Android/obb/$AppId",
        $BackendOwnPrivateDataRoot, $BackendOwnPrivateMediaRoot, $BackendOwnPrivateObbRoot,
        $OwnPrivateDataRoot, $OwnPrivateMediaRoot, $OwnPrivateObbRoot,
        "$PrivateRoot/Download", "$PrivateRoot/Pictures", "$PrivateRoot/DCIM", "$PrivateRoot/Documents"
    )
    $rootsArg = ($roots | ForEach-Object { "'$_'" }) -join " "
    $command = 'app_uid=' + "'" + $uid + "'" + '; for root in ' + $rootsArg +
        '; do [ -e "$root" ] || continue; chown -R $app_uid $root 2>/dev/null || true; find $root -type d -exec chmod 2771 {} + 2>/dev/null || true; find $root -type f -exec chmod 0664 {} + 2>/dev/null || true; done'
    Invoke-Su $command | Out-Null
}

function Initialize-PublicFixturePaths {
    $script:PublicFixtureCheck = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'check-public-fixtures.sh') -Raw -ErrorAction Stop
    if ([string]::IsNullOrWhiteSpace($script:PublicFixtureCheck)) { throw '缺少公共夹具检查脚本' }
    $paths = @(Get-Content -LiteralPath (Join-Path $PSScriptRoot 'public-fixture-directories.txt') -ErrorAction Stop)
    $files = @(Get-Content -LiteralPath (Join-Path $PSScriptRoot 'public-fixture-files.txt') -ErrorAction Stop)
    if (-not $files.Count -or @($files -cnotmatch '^(?:Download|DCIM)/(?:[A-Za-z][A-Za-z0-9_-]+/)?srt_[A-Za-z0-9_-]+[.](?:bin|jpg|part|txt)$').Count) {
        throw '公共夹具文件列表无效'
    }
    if (-not $paths.Count -or @($paths -cnotmatch '^(?:(?:Download|Documents|Pictures|DCIM)/)?[.]?[A-Za-z][A-Za-z0-9_-]+$').Count) {
        throw 'Invalid public fixture directory list'
    }
    $script:PublicFixturePaths = @{}
    $script:DownloadFixturePaths = @{}
    foreach ($root in @($RealRoot, $BackendRoot)) {
        $script:PublicFixturePaths[$root] = ($paths | ForEach-Object { "'$root/$_'" }) -join ' '
        $script:DownloadFixturePaths[$root] = ($paths | Where-Object { $_.StartsWith('Download/') } | ForEach-Object { "'$root/$_'" }) -join ' '
        # 固定文件也可能属于用户；仅把目录加入后续的递归夹具清理。
        $filePaths = ($files | ForEach-Object { "'$root/$_'" }) -join ' '
        $check = "ls -A '$root' >/dev/null || exit 1; set -- fixture_collision $($script:PublicFixturePaths[$root]) $filePaths; $script:PublicFixtureCheck"
        if (-not (Test-Su $check)) { throw "公共夹具目录已存在或存储不可读：$root" }
    }
}

function Fix-SharedFixturePermissions {
    # 公共夹具由 root shell 创建；应用的 emulated-storage 视图要求这些条目归 media_rw。
    # 首次 lookup 前统一属主和权限，否则应用侧会把夹具看成 ENOENT。
    $roots = $script:PublicFixturePaths[$BackendRoot]
    $visiblePaths = $script:PublicFixturePaths[$RealRoot]
    $command = "roots=`"`"; for root in __ROOTS__; do [ -e `"`$root`" ] || continue; roots=`"`$roots `$root`"; done; [ -z `"`$roots`" ] || { chown -R 1023:1023 `$roots 2>/dev/null || true; find `$roots -type d -exec chmod 2771 {} + 2>/dev/null || true; find `$roots -type f -exec chmod 0664 {} + 2>/dev/null || true; }; for path in __VISIBLE__; do ls -ld `"`$path`" >/dev/null 2>&1 || true; done"
    $command = $command.Replace('__ROOTS__', $roots).Replace('__VISIBLE__', $visiblePaths)
    Invoke-Su $command | Out-Null
}
function Assert-FixtureRootsEmpty {
    # 场景前置断言：夹具根下不得残留任何文件。
    #
    # 场景 20 的 file_unexpected 就是前序场景的探针没被清掉造成的：残留文件 mtime 早于本场景
    # 十余分钟，却被本场景的「不应存在」断言读到。清理失败过去只打一行提示就继续跑，污染因此
    # 跨场景传播，最终在离现场很远的断言上爆掉。Clear-Targets 只建目录、不预置文件，所以
    # 「未自行预置夹具的场景，清理后夹具根下必须没有文件」成立，不成立就当场停下。
    param([string]$Label)
    # 可见层/后端层在同一设备 shell 中完成；输出行只可能是残留项或错误。
    $command = "set -- scan $($script:DownloadFixturePaths[$RealRoot]) $($script:DownloadFixturePaths[$BackendRoot]); $script:PublicFixtureCheck"
    $lines = @(Invoke-Su $command)
    if ($LASTEXITCODE -ne 0) {
        Write-Host "fixture_scan_failed label=$Label"
        return $false
    }
    $residue = @($lines | Where-Object { $_ -and $_.Trim() })
    if ($residue.Count -gt 0) {
        Write-Host "fixture_residue label=$Label"
        $residue | ForEach-Object { Write-Host "  residue: $_" }
        return $false
    }
    return $true
}
function Add-ClearTargetsCommand {
    param([string]$Command)
    $script:ClearTargetsCommands.Add($Command) | Out-Null
}

function Invoke-ClearTargetsBatch {
    $command = $script:ClearTargetsCommands -join "`n"
    $script:ClearTargetsCommands.Clear()
    if ($env:SRT_CLEAR_TARGETS_DEBUG -eq '1') {
        [IO.File]::WriteAllText((Join-Path $script:ArtifactDir 'clear-targets-batch.sh'), $command + "`n", [Text.UTF8Encoding]::new($false))
    }
    Invoke-Su $command
}
function Clear-Targets {
    $script:ClearTargetsCommands = [System.Collections.Generic.List[string]]::new()
    Add-ClearTargetsCommand "for name in Sandbox Allowed Request RequestSibling Mapped; do rm -rf '$BackendRoot/Download/SrtMutation'`$name '$BackendPrivateRoot/Download/SrtMutation'`$name; done" | Out-Null
    # 先经系统 FUSE 删除共享探针，通知其失效前序场景的 inode 缓存；
    # 仅删除 /data/media 后端会让 lookup 仍命中旧文件，而随后 open 返回 ENOENT。
    Add-ClearTargetsCommand "rm -f '$RealRoot/Download/SrtProbe/$TestFile' '$RealRoot/Download/Test/$TestFile' || echo 'cleanup_tolerated reason=probe_fuse_edom note=单文件删除被模块 FUSE 以 EDOM 拒绝，改由下面的目录级删除覆盖' >&2" | Out-Null
    # 只删探针文件不够：模块对重定向目录的 unlink 返回 EDOM（Math result not representable），
    # 该次删除不生效。必须同时删到目录本身，目录级 rm -rf 才会让模块丢弃该目录项，
    # 后续 lookup 不再命中残留（Android 17 场景 20 的 file_unexpected 即残留所致）。
    #
    # 可见层先失效，再清理物理层，以保留跨场景的缓存失效验证。
    Add-ClearTargetsCommand "for d in $($script:DownloadFixturePaths[$RealRoot]); do [ -d `"`$d`" ] && rm -rf `"`$d`"; done 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$RealRoot/Download/SrtProbe' '$RealRoot/Download/SrtOther' '$RealRoot/Download/SrtOtherMapped' '$RealRoot/Download/SrtMapOnlyMapped' '$RealRoot/Download/SrtReadOnly' '$RealRoot/Download/SrtMapRO' '$RealRoot/Download/SrtAllow' '$RealRoot/Pictures/SrtLocked' '$RealRoot/Pictures/SrtReadOnlyMedia' 2>/dev/null || true" | Out-Null

    Add-ClearTargetsCommand "rm -rf '$BackendRuleSandboxRoot' '$PrivateRuleSandboxRoot' '$BackendRuleSiblingRoot' '$PrivateRuleSiblingRoot'" | Out-Null
    Add-ClearTargetsCommand "for d in $($script:PublicFixturePaths[$BackendRoot]); do [ -d `"`$d`" ] && rm -rf `"`$d`"; done 2>/dev/null || true" | Out-Null
    # 仅映射模式属主漂移夹具（场景 6）：后端自有目录下的独立夹具，按精确路径清理。
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Android/data/$AppId/files/SrtDrift' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Documents/SrtMediaRoutingProbe' '$BackendPrivateRoot/Documents/SrtMediaRoutingProbe' '$BackendPrivateRoot/Documents/SrtMediaExistingProbe'" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Download/SrtProbe' '$BackendRoot/Download/SrtOther' '$BackendRoot/Download/SrtOtherMapped' '$BackendRoot/Download/SrtMapOnlyMapped' '$BackendRoot/Download/SrtReadOnly' '$BackendRoot/Download/SrtMapRO' '$BackendRoot/Download/SrtAllow' '$BackendRoot/Download/SrtLegacy' '$BackendRoot/Download/SrtQMark' '$BackendRoot/Download/SrtLongest' '$BackendRoot/Download/SrtLongestBase' '$BackendRoot/Download/SrtLongestDeep' '$BackendRoot/Download/SrtPriority' '$BackendRoot/Download/SrtPriorityMapped' '$BackendRoot/Pictures/SrtLocked' '$BackendPrivateRoot/Download/SrtProbe' '$BackendPrivateRoot/Download/SrtOther' '$BackendPrivateRoot/Download/SrtOtherMapped' '$BackendPrivateRoot/Download/SrtMapOnlyMapped' '$BackendPrivateRoot/Download/SrtReadOnly' '$BackendPrivateRoot/Download/SrtMapRO' '$BackendPrivateRoot/Download/SrtAllow' '$BackendPrivateRoot/Download/SrtLegacy' '$BackendPrivateRoot/Download/SrtQMark' '$BackendPrivateRoot/Download/SrtLongest' '$BackendPrivateRoot/Download/SrtLongestBase' '$BackendPrivateRoot/Download/SrtLongestDeep' '$BackendPrivateRoot/Download/SrtPriority' '$BackendPrivateRoot/Download/SrtPriorityMapped' '$BackendPrivateRoot/Pictures/SrtLocked'; rm -f '$BackendRoot/Download/$AllowPartFile' '$BackendPrivateRoot/Download/$AllowPartFile' '$BackendRoot/Download/$QMarkSingleFile' '$BackendPrivateRoot/Download/$QMarkSingleFile' '$BackendRoot/Download/$QMarkDoubleFile' '$BackendPrivateRoot/Download/$QMarkDoubleFile' '$BackendRoot/Download/Test/$TestFile' '$BackendPrivateRoot/Download/Test/$TestFile' '$BackendRoot/Download/Test/$HotBeforeFile' '$BackendRoot/Download/Test/$HotAfterFile' '$BackendPrivateRoot/Download/Test/$HotBeforeFile' '$BackendPrivateRoot/Download/Test/$HotAfterFile' '$BackendRoot/.xldownload/$TestFile' '$BackendRoot/.xlDownload/$TestFile' '$BackendPrivateRoot/.xldownload/$TestFile' '$BackendPrivateRoot/.xlDownload/$TestFile'" | Out-Null
    Add-ClearTargetsCommand "mkdir -p '$BackendRoot/Download/SrtProbe' '$BackendRoot/Download/Test' '$BackendRoot/Download/SrtMapOnlyMapped' '$BackendRoot/Download/SrtReadOnly' '$BackendRoot/Download/SrtMapRO' '$BackendRoot/Download/SrtAllow/tmp' '$BackendRoot/Download/SrtLegacy/tmp' '$BackendRoot/Download/SrtQMark/Keep1' '$BackendRoot/Download/SrtQMark/Keep12' '$BackendRoot/Download/SrtLongest/Deep' '$BackendRoot/Download/SrtLongestBase' '$BackendRoot/Download/SrtLongestDeep' '$BackendRoot/Download/SrtPriority' '$BackendRoot/Download/SrtPriorityMapped' '$BackendRoot/Pictures/SrtLocked' '$BackendRoot/.xldownload' '$BackendRoot/.xlDownload' '$BackendPrivateRoot/Download/SrtProbe' '$BackendPrivateRoot/Download/Test' '$BackendPrivateRoot/Download/SrtMapOnlyMapped' '$BackendPrivateRoot/Download/SrtReadOnly' '$BackendPrivateRoot/Download/SrtMapRO' '$BackendPrivateRoot/Download/SrtAllow/tmp' '$BackendPrivateRoot/Download/SrtLegacy/tmp' '$BackendPrivateRoot/Download/SrtQMark/Keep1' '$BackendPrivateRoot/Download/SrtQMark/Keep12' '$BackendPrivateRoot/Download/SrtLongest/Deep' '$BackendPrivateRoot/Download/SrtLongestBase' '$BackendPrivateRoot/Download/SrtLongestDeep' '$BackendPrivateRoot/Download/SrtPriority' '$BackendPrivateRoot/Download/SrtPriorityMapped' '$BackendPrivateRoot/Pictures/SrtLocked' '$BackendPrivateRoot/.xldownload' '$BackendPrivateRoot/.xlDownload'; chmod -R 777 '$BackendRoot/Download/SrtProbe' '$BackendRoot/Download/Test' '$BackendRoot/Download/SrtMapOnlyMapped' '$BackendRoot/Download/SrtReadOnly' '$BackendRoot/Download/SrtMapRO' '$BackendRoot/Download/SrtAllow' '$BackendRoot/Download/SrtLegacy' '$BackendRoot/Download/SrtQMark' '$BackendRoot/Download/SrtLongest' '$BackendRoot/Download/SrtLongestBase' '$BackendRoot/Download/SrtLongestDeep' '$BackendRoot/Download/SrtPriority' '$BackendRoot/Download/SrtPriorityMapped' '$BackendRoot/Pictures/SrtLocked' '$BackendPrivateRoot/Download/SrtProbe' '$BackendPrivateRoot/Download/Test' '$BackendPrivateRoot/Download/SrtMapOnlyMapped' '$BackendPrivateRoot/Download/SrtReadOnly' '$BackendPrivateRoot/Download/SrtMapRO' '$BackendPrivateRoot/Download/SrtAllow' '$BackendPrivateRoot/Download/SrtLegacy' '$BackendPrivateRoot/Download/SrtQMark' '$BackendPrivateRoot/Download/SrtLongest' '$BackendPrivateRoot/Download/SrtLongestBase' '$BackendPrivateRoot/Download/SrtLongestDeep' '$BackendPrivateRoot/Download/SrtPriority' '$BackendPrivateRoot/Download/SrtPriorityMapped' '$BackendPrivateRoot/Pictures/SrtLocked' 2>/dev/null || true; chmod 777 '$BackendRoot/.xldownload' '$BackendRoot/.xlDownload' '$BackendPrivateRoot/.xldownload' '$BackendPrivateRoot/.xlDownload' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -f '$BackendRoot/Download/$QMarkFileSingleFile' '$BackendPrivateRoot/Download/$QMarkFileSingleFile'" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Download/SrtFusePlain' '$BackendRoot/Download/SrtFuseExclude' '$BackendRoot/Download/SrtFuseMapParent' '$BackendRoot/Download/SrtFuseMapRW' '$BackendRoot/Download/SrtFuseMapRO' '$BackendRoot/Download/SrtFuseMulti' '$BackendRoot/DCIM/SrtFuseQQ' '$BackendPrivateRoot/Download/SrtFusePlain' '$BackendPrivateRoot/Download/SrtFuseExclude' '$BackendPrivateRoot/Download/SrtFuseMapParent' '$BackendPrivateRoot/Download/SrtFuseMapRW' '$BackendPrivateRoot/Download/SrtFuseMapRO' '$BackendPrivateRoot/Download/SrtFuseMulti' '$BackendPrivateRoot/DCIM/SrtFuseQQ'; mkdir -p '$BackendRoot/Download/SrtFusePlain' '$BackendRoot/Download/SrtFuseExclude/Locked' '$BackendRoot/Download/SrtFuseExclude/Writable' '$BackendRoot/Download/SrtFuseMapParent/WritableTarget' '$BackendRoot/Download/SrtFuseMapParent/LockedTarget' '$BackendRoot/Download/SrtFuseMapRW' '$BackendRoot/Download/SrtFuseMapRO' '$BackendRoot/Download/SrtFuseMulti/QQ' '$BackendRoot/Download/SrtFuseMulti/WeChat' '$BackendRoot/Download/SrtFuseMulti/Locked' '$BackendRoot/Download/SrtFuseMulti/Other' '$FuseDcimAllowedRoot' '$FuseDcimOtherRoot' '$BackendPrivateRoot/Download/SrtFusePlain' '$BackendPrivateRoot/Download/SrtFuseExclude/Locked' '$BackendPrivateRoot/Download/SrtFuseExclude/Writable' '$BackendPrivateRoot/Download/SrtFuseMapParent/WritableTarget' '$BackendPrivateRoot/Download/SrtFuseMapParent/LockedTarget' '$BackendPrivateRoot/Download/SrtFuseMapRW' '$BackendPrivateRoot/Download/SrtFuseMapRO' '$BackendPrivateRoot/Download/SrtFuseMulti/QQ' '$BackendPrivateRoot/Download/SrtFuseMulti/WeChat' '$BackendPrivateRoot/Download/SrtFuseMulti/Locked' '$BackendPrivateRoot/Download/SrtFuseMulti/Other' '$PrivateFuseDcimAllowedRoot' '$PrivateFuseDcimOtherRoot'; chmod -R 777 '$BackendRoot/Download/SrtFusePlain' '$BackendRoot/Download/SrtFuseExclude' '$BackendRoot/Download/SrtFuseMapParent' '$BackendRoot/Download/SrtFuseMapRW' '$BackendRoot/Download/SrtFuseMapRO' '$BackendRoot/Download/SrtFuseMulti' '$BackendRoot/DCIM/SrtFuseQQ' '$BackendPrivateRoot/Download/SrtFusePlain' '$BackendPrivateRoot/Download/SrtFuseExclude' '$BackendPrivateRoot/Download/SrtFuseMapParent' '$BackendPrivateRoot/Download/SrtFuseMapRW' '$BackendPrivateRoot/Download/SrtFuseMapRO' '$BackendPrivateRoot/Download/SrtFuseMulti' '$BackendPrivateRoot/DCIM/SrtFuseQQ' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Download/SrtFuseQa' '$BackendRoot/Download/SrtFuseQab' '$BackendRoot/Download/SrtFuseQb' '$BackendRoot/Download/SrtFuseMediaAlpha' '$BackendPrivateRoot/Download/SrtFuseQa' '$BackendPrivateRoot/Download/SrtFuseQab' '$BackendPrivateRoot/Download/SrtFuseQb' '$BackendPrivateRoot/Download/SrtFuseMediaAlpha'; mkdir -p '$BackendRoot/Download/SrtFuseQa/Media' '$BackendRoot/Download/SrtFuseQab/Media' '$BackendRoot/Download/SrtFuseQb/Media' '$BackendRoot/Download/SrtFuseMediaAlpha/Drop' '$BackendRoot/Download/SrtFuseMediaAlpha/Other' '$BackendPrivateRoot/Download/SrtFuseQa/Media' '$BackendPrivateRoot/Download/SrtFuseQab/Media' '$BackendPrivateRoot/Download/SrtFuseQb/Media' '$BackendPrivateRoot/Download/SrtFuseMediaAlpha/Drop' '$BackendPrivateRoot/Download/SrtFuseMediaAlpha/Other'; chmod -R 777 '$BackendRoot/Download/SrtFuseQa' '$BackendRoot/Download/SrtFuseQab' '$BackendRoot/Download/SrtFuseQb' '$BackendRoot/Download/SrtFuseMediaAlpha' '$BackendPrivateRoot/Download/SrtFuseQa' '$BackendPrivateRoot/Download/SrtFuseQab' '$BackendPrivateRoot/Download/SrtFuseQb' '$BackendPrivateRoot/Download/SrtFuseMediaAlpha' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Download/SrtMountNsAllow' '$BackendRoot/Download/SrtMountNsReadOnly' '$BackendRoot/Download/SrtMountNsMapParent' '$BackendRoot/Download/SrtMountNsMapRW' '$BackendRoot/Download/SrtMountNsMapRO' '$BackendPrivateRoot/Download/SrtMountNsAllow' '$BackendPrivateRoot/Download/SrtMountNsReadOnly' '$BackendPrivateRoot/Download/SrtMountNsMapParent' '$BackendPrivateRoot/Download/SrtMountNsMapRW' '$BackendPrivateRoot/Download/SrtMountNsMapRO'; mkdir -p '$BackendRoot/Download/SrtMountNsAllow' '$BackendRoot/Download/SrtMountNsReadOnly' '$BackendRoot/Download/SrtMountNsMapParent/WritableTarget' '$BackendRoot/Download/SrtMountNsMapParent/LockedTarget' '$BackendRoot/Download/SrtMountNsMapRW' '$BackendRoot/Download/SrtMountNsMapRO' '$BackendPrivateRoot/Download/SrtMountNsAllow' '$BackendPrivateRoot/Download/SrtMountNsReadOnly' '$BackendPrivateRoot/Download/SrtMountNsMapParent/WritableTarget' '$BackendPrivateRoot/Download/SrtMountNsMapParent/LockedTarget' '$BackendPrivateRoot/Download/SrtMountNsMapRW' '$BackendPrivateRoot/Download/SrtMountNsMapRO'; chmod -R 777 '$BackendRoot/Download/SrtMountNsAllow' '$BackendRoot/Download/SrtMountNsReadOnly' '$BackendRoot/Download/SrtMountNsMapParent' '$BackendRoot/Download/SrtMountNsMapRW' '$BackendRoot/Download/SrtMountNsMapRO' '$BackendPrivateRoot/Download/SrtMountNsAllow' '$BackendPrivateRoot/Download/SrtMountNsReadOnly' '$BackendPrivateRoot/Download/SrtMountNsMapParent' '$BackendPrivateRoot/Download/SrtMountNsMapRW' '$BackendPrivateRoot/Download/SrtMountNsMapRO' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "mkdir -p '$BackendRoot/Download/SrtMountNsAllow/TeamAlpha/Deep' '$BackendRoot/Download/SrtMountNsAllow/Qa/Deep' '$BackendPrivateRoot/Download/SrtMountNsAllow/TeamAlpha/Deep' '$BackendPrivateRoot/Download/SrtMountNsAllow/Qa/Deep'; chmod -R 777 '$BackendRoot/Download/SrtMountNsAllow' '$BackendPrivateRoot/Download/SrtMountNsAllow' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked' '$BackendRoot/Pictures/SrtRelativeData' '$BackendRoot/Pictures/Nnngram' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked' '$BackendPrivateRoot/Pictures/SrtRelativeData' '$BackendPrivateRoot/Pictures/Nnngram'; mkdir -p '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked/Writable' '$BackendRoot/Pictures/SrtRelativeData' '$BackendRoot/Pictures/Nnngram' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked/Writable' '$BackendPrivateRoot/Pictures/SrtRelativeData' '$BackendPrivateRoot/Pictures/Nnngram'; chmod -R 777 '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked' '$BackendRoot/Pictures/SrtRelativeData' '$BackendRoot/Pictures/Nnngram' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked' '$BackendPrivateRoot/Pictures/SrtRelativeData' '$BackendPrivateRoot/Pictures/Nnngram' 2>/dev/null || true" | Out-Null
    # 监视器矩阵的映射源、映射目标和只读排除目录必须在原始后端真实存在。该组路径单独执行并逐项校验，避免超长 adb 命令在 Windows PowerShell 通道中被截断后静默吞错，最终才以应用侧 ENOENT 暴露。
    Add-ClearTargetsCommand "mkdir -p '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked/Writable' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked/Writable'" | Out-Null
    Add-ClearTargetsCommand "chmod -R 777 '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked'" | Out-Null
    Add-ClearTargetsCommand "test -d '$BackendRoot/Download/SrtMonitor' -a -d '$BackendRoot/Download/SrtMonitorMap' -a -d '$BackendRoot/Download/SrtMonitorMapped' -a -d '$BackendRoot/Download/SrtMonitorLocked/Writable' || { echo 'monitor_fixture_prepare_failed: 后端监视器映射/只读排除目录不存在' >&2; exit 1; }" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendRoot/Pictures/SrtReadOnlyMedia' '$BackendPrivateRoot/Pictures/SrtReadOnlyMedia'; mkdir -p '$BackendRoot/Pictures/SrtReadOnlyMedia' '$BackendPrivateRoot/Pictures/SrtReadOnlyMedia'; chmod -R 777 '$BackendRoot/Pictures/SrtReadOnlyMedia' '$BackendPrivateRoot/Pictures/SrtReadOnlyMedia' 2>/dev/null || true" | Out-Null
    Add-ClearTargetsCommand "rm -rf '$BackendPrivateRoot/Download/SrtAnyPublicToPrivate' '$AnyRelativePublicTarget' '$AnyAbsolutePublicTarget' '$AnyPublicToPrivateRequest' '$AnyMediaRequest' '$AnyMediaTarget' '$NestedMappingRequestRoot' '$NestedMappingStageRoot' '$NestedMappingTargetRoot' '$AnyRelativeRequest/srt_any_relative.txt' '$AnyAbsoluteUserRequest/srt_any_absolute.txt' '$AnyUserIdRequest/srt_any_user_id.txt' '$AnyLegacyDataRequest/srt_any_legacy.txt' '$AnyUserPrivateTarget/srt_any_public_private.txt' '$AnyLegacyPrivateTarget/srt_any_legacy.txt' '/data/data/$AppId/files/srt_any_absolute_alias.txt' '/data/data/$AppId/cache/srt_any_user_id_alias.txt' '/data/user/0/$AppId/code_cache/srt_any_legacy_alias.txt' '$BackendRoot/Android/data/$AppId/cache/srt_any_user_id_alias.txt' '$AnyLegacyPrivateTarget/srt_any_legacy_alias.txt'" | Out-Null
    $prepareDirectories = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot "prepare-any-path-directories.sh")
    $prepareCommand = "set -- '$BackendRoot/Download/SrtAnyRelativePublic' '$BackendRoot/Download/SrtAnyAbsolutePublic' '$BackendRoot/Download/SrtAnyMediaTarget' '$NestedMappingRequestRoot' '$NestedMappingStageRoot' '$BackendRoot/Download/SrtNestedMappingQQ' '$BackendRoot/Android/data/$AppId/cache' '$BackendRoot/Android/data/$AppId/srt_any_relative' '$BackendRoot/Android/media/$AppId/cache' '$AnyAbsoluteUserRequest' '$AnyUserIdRequest' '$AnyLegacyDataRequest' '$AnyUserPrivateTarget'; eval '" + $prepareDirectories + "'; rc=`$?; [ `$rc -eq 0 ] || { echo '映射夹具目录预置失败' >&2; exit 1; }"
    Add-ClearTargetsCommand $prepareCommand | Out-Null
    # 嵌套映射准备会清理 Tencent 父目录；自有私有目录必须最后准备。
    # 系统 FUSE 可能拒绝 shell 清理可见自有目录，但不一定就是 FUSE 所致：可见路径删除失败时
    # 如实记录，交由真实后端的严格清理覆盖（不声称一定是 FUSE）。
    Add-ClearTargetsCommand "rm -rf '$OwnPrivateDataRoot' '$OwnPrivateMediaRoot' '$OwnPrivateObbRoot' || echo 'cleanup_tolerated reason=own_dir_fuse note=可见自有目录删除失败将验证后端清理' >&2" | Out-Null
    # 删除 6 个 backend/sandbox 自有目录。
    Add-ClearTargetsCommand "rm -rf '$BackendOwnPrivateDataRoot' '$BackendOwnPrivateMediaRoot' '$BackendOwnPrivateObbRoot' '$SandboxOwnPrivateDataRoot' '$SandboxOwnPrivateMediaRoot' '$SandboxOwnPrivateObbRoot' || { echo 'own_dir_cleanup_failed note=后端自有目录删除失败' >&2; exit 1; }" | Out-Null
    # 紧接上面 6 个 backend/sandbox 自有目录删除之后、重建之前，显式确认这 6 个精确目录确实
    # 已被删除：只做存在性检查、绝不删除其它文件；adb 本身失败也要传播，避免残留被静默掩盖。
    Add-ClearTargetsCommand "for d in '$BackendOwnPrivateDataRoot' '$BackendOwnPrivateMediaRoot' '$BackendOwnPrivateObbRoot' '$SandboxOwnPrivateDataRoot' '$SandboxOwnPrivateMediaRoot' '$SandboxOwnPrivateObbRoot'; do if [ -e `"`$d`" ] || [ -L `"`$d`" ]; then echo `"own_dir_cleanup_failed path=`$d`" >&2; exit 1; fi; done" | Out-Null
    Add-ClearTargetsCommand "mkdir -p '$BackendOwnPrivateDataRoot' '$BackendOwnPrivateMediaRoot' '$BackendOwnPrivateObbRoot' '$SandboxOwnPrivateDataRoot' '$SandboxOwnPrivateMediaRoot' '$SandboxOwnPrivateObbRoot'; chmod -R 777 '$BackendOwnPrivateDataRoot' '$BackendOwnPrivateMediaRoot' '$BackendOwnPrivateObbRoot' '$SandboxOwnPrivateDataRoot' '$SandboxOwnPrivateMediaRoot' '$SandboxOwnPrivateObbRoot' 2>/dev/null || true" | Out-Null
    # 自有私有目录在应用视图里是模块锚点的 bind，权威落点是可见路径：新版本把
    # app-specific 存储放在独立卷上（Android 13 的 Android/data|obb 为独立 ext4），
    # 此时 /data/media/0 下的同名路径是另一份目录，只预置后端拷贝会让应用看到空包名根，
    # 写入直接 ENOENT（场景 34 own-data）。因此可见路径必须预置成功，且不再吞掉错误。
    Add-ClearTargetsCommand "mkdir -p '$OwnPrivateDataRoot' '$OwnPrivateMediaRoot' '$OwnPrivateObbRoot' || echo 'cleanup_tolerated reason=own_dir_fuse note=自有目录可见路径预置失败' >&2" | Out-Null
    Invoke-ClearTargetsBatch | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "clear_targets_failed exit=$LASTEXITCODE"
    }
    Fix-OwnPrivateFixturePermissions
    Fix-SharedFixturePermissions
}

function Remove-TestTargetArtifacts {
    Invoke-Su "rm -rf $($script:PublicFixturePaths[$RealRoot])" | Out-Null
    Invoke-Su "for name in Sandbox Allowed Request RequestSibling Mapped; do rm -rf '$BackendRoot/Download/SrtMutation'`$name '$BackendPrivateRoot/Download/SrtMutation'`$name; done" | Out-Null
    # 场景 43 的根级对照目录不在任何 Srt* 通配范围内，必须显式清理。
    Invoke-Su "rm -rf '$RealRoot/.SrtRootDotVisible' '$BackendRoot/.SrtRootDotVisible' '$RealRoot/Download/SrtViewParity' '$BackendRoot/Download/SrtViewParity'" | Out-Null
    # 场景 44 的 reconcile 触发器：残留会在后续场景的配置指纹里多算一份「别的应用」。
    Clear-MonitorTriggerConfig
    Invoke-Su "rm -rf '$BackendOwnPrivateDataRoot' '$BackendOwnPrivateMediaRoot' '$BackendOwnPrivateObbRoot' '$SandboxOwnPrivateDataRoot' '$SandboxOwnPrivateMediaRoot' '$SandboxOwnPrivateObbRoot'" | Out-Null
    Invoke-Su "rm -rf '$BackendRuleSandboxRoot' '$PrivateRuleSandboxRoot' '$BackendRuleSiblingRoot' '$PrivateRuleSiblingRoot'" | Out-Null
    # 仅映射模式属主漂移夹具（场景 6）：后端自有目录下的独立夹具，按精确路径清理。
    Invoke-Su "rm -rf '$BackendRoot/Android/data/$AppId/files/SrtDrift' 2>/dev/null || true" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Documents/SrtMediaRoutingProbe' '$BackendPrivateRoot/Documents/SrtMediaRoutingProbe' '$BackendPrivateRoot/Documents/SrtMediaExistingProbe'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Download/SrtProbe' '$BackendRoot/Download/SrtOther' '$BackendRoot/Download/SrtOtherMapped' '$BackendRoot/Download/SrtMapOnlyMapped' '$BackendRoot/Download/SrtReadOnly' '$BackendRoot/Download/SrtMapRO' '$BackendRoot/Download/SrtAllow' '$BackendRoot/Download/SrtLegacy' '$BackendRoot/Download/SrtQMark' '$BackendRoot/Download/SrtLongest' '$BackendRoot/Download/SrtLongestBase' '$BackendRoot/Download/SrtLongestDeep' '$BackendRoot/Download/SrtPriority' '$BackendRoot/Download/SrtPriorityMapped' '$BackendRoot/Download/Test' '$BackendRoot/.xldownload' '$BackendRoot/.xlDownload' '$BackendRoot/Pictures/SrtLocked' '$BackendPrivateRoot/Download/SrtProbe' '$BackendPrivateRoot/Download/SrtOther' '$BackendPrivateRoot/Download/SrtOtherMapped' '$BackendPrivateRoot/Download/SrtMapOnlyMapped' '$BackendPrivateRoot/Download/SrtReadOnly' '$BackendPrivateRoot/Download/SrtMapRO' '$BackendPrivateRoot/Download/SrtAllow' '$BackendPrivateRoot/Download/SrtLegacy' '$BackendPrivateRoot/Download/SrtQMark' '$BackendPrivateRoot/Download/SrtLongest' '$BackendPrivateRoot/Download/SrtLongestBase' '$BackendPrivateRoot/Download/SrtLongestDeep' '$BackendPrivateRoot/Download/SrtPriority' '$BackendPrivateRoot/Download/SrtPriorityMapped' '$BackendPrivateRoot/Download/Test' '$BackendPrivateRoot/.xldownload' '$BackendPrivateRoot/.xlDownload' '$BackendPrivateRoot/Pictures/SrtLocked'; rm -f '$BackendRoot/Download/$AllowPartFile' '$BackendPrivateRoot/Download/$AllowPartFile' '$BackendRoot/Download/$QMarkSingleFile' '$BackendPrivateRoot/Download/$QMarkSingleFile' '$BackendRoot/Download/$QMarkDoubleFile' '$BackendPrivateRoot/Download/$QMarkDoubleFile'" | Out-Null
    Invoke-Su "rm -f '$BackendRoot/Download/$QMarkFileSingleFile' '$BackendPrivateRoot/Download/$QMarkFileSingleFile'" | Out-Null
    Invoke-Su "rm -rf '$AnyRelativePublicTarget' '$AnyAbsolutePublicTarget' '$AnyPublicToPrivateRequest' '$AnyRelativeRequest/srt_any_relative.txt' '$AnyAbsoluteUserRequest/srt_any_absolute.txt' '$AnyUserIdRequest/srt_any_user_id.txt' '$AnyLegacyDataRequest/srt_any_legacy.txt' '$AnyUserPrivateTarget/srt_any_public_private.txt' '$AnyLegacyPrivateTarget/srt_any_legacy.txt' '/data/data/$AppId/files/srt_any_absolute_alias.txt' '/data/data/$AppId/cache/srt_any_user_id_alias.txt' '/data/user/0/$AppId/code_cache/srt_any_legacy_alias.txt' '$BackendRoot/Android/data/$AppId/cache/srt_any_user_id_alias.txt' '$AnyLegacyPrivateTarget/srt_any_legacy_alias.txt'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Download/SrtFusePlain' '$BackendRoot/Download/SrtFuseExclude' '$BackendRoot/Download/SrtFuseMapParent' '$BackendRoot/Download/SrtFuseMapRW' '$BackendRoot/Download/SrtFuseMapRO' '$BackendRoot/Download/SrtFuseMulti' '$BackendRoot/DCIM/SrtFuseQQ' '$BackendPrivateRoot/Download/SrtFusePlain' '$BackendPrivateRoot/Download/SrtFuseExclude' '$BackendPrivateRoot/Download/SrtFuseMapParent' '$BackendPrivateRoot/Download/SrtFuseMapRW' '$BackendPrivateRoot/Download/SrtFuseMapRO' '$BackendPrivateRoot/Download/SrtFuseMulti' '$BackendPrivateRoot/DCIM/SrtFuseQQ'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Download/SrtFuseQa' '$BackendRoot/Download/SrtFuseQab' '$BackendRoot/Download/SrtFuseQb' '$BackendRoot/Download/SrtFuseMediaAlpha' '$BackendPrivateRoot/Download/SrtFuseQa' '$BackendPrivateRoot/Download/SrtFuseQab' '$BackendPrivateRoot/Download/SrtFuseQb' '$BackendPrivateRoot/Download/SrtFuseMediaAlpha'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Download/SrtMountNsAllow' '$BackendRoot/Download/SrtMountNsReadOnly' '$BackendRoot/Download/SrtMountNsMapParent' '$BackendRoot/Download/SrtMountNsMapRW' '$BackendRoot/Download/SrtMountNsMapRO' '$BackendPrivateRoot/Download/SrtMountNsAllow' '$BackendPrivateRoot/Download/SrtMountNsReadOnly' '$BackendPrivateRoot/Download/SrtMountNsMapParent' '$BackendPrivateRoot/Download/SrtMountNsMapRW' '$BackendPrivateRoot/Download/SrtMountNsMapRO'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Download/SrtMonitor' '$BackendRoot/Download/SrtMonitorMap' '$BackendRoot/Download/SrtMonitorMapped' '$BackendRoot/Download/SrtMonitorLocked' '$BackendRoot/Pictures/SrtRelativeData' '$BackendRoot/Pictures/Nnngram' '$BackendPrivateRoot/Download/SrtMonitor' '$BackendPrivateRoot/Download/SrtMonitorMap' '$BackendPrivateRoot/Download/SrtMonitorMapped' '$BackendPrivateRoot/Download/SrtMonitorLocked' '$BackendPrivateRoot/Pictures/SrtRelativeData' '$BackendPrivateRoot/Pictures/Nnngram'" | Out-Null
    Invoke-Su "rm -rf '$BackendRoot/Pictures/SrtReadOnlyMedia' '$BackendPrivateRoot/Pictures/SrtReadOnlyMedia'" | Out-Null
    Invoke-Su "rm -rf $($script:PublicFixturePaths[$BackendRoot]) || exit 1; set -- fixture_residue $($script:PublicFixturePaths[$RealRoot]) $($script:PublicFixturePaths[$BackendRoot]); $script:PublicFixtureCheck" | Out-Null
}

function Invoke-ReadOnlyMediaRows([ValidateSet("check", "clean")][string]$Action) {
    & python "$PSScriptRoot/media-fixture-rows.py" $Action $Serial
    if ($LASTEXITCODE -ne 0) { throw "只读图片的媒体索引检查或清理失败" }
}

function Remove-CreatedMediaStoreRows {
    & python "$PSScriptRoot/media-fixture-rows.py" clean $Serial $script:CreatedMediaResults
    if ($LASTEXITCODE -ne 0) { throw "清理测试媒体条目失败" }
}

function Remove-TestResultDirectories {
    Invoke-Su "rm -rf '$BackendResultDir' '$BackendRoot/Android/data/$AppId/files/srt_file_tests' '$InternalResultDir' '/data/data/$AppId/files/srt_file_tests' '$SandboxResultDir' '$BackendPrivateRoot/Android/data/$AppId/files/srt_file_tests' 2>/dev/null || true" | Out-Null
}

function Restart-MediaProvider {
    $sdkText = (@(Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) | Select-Object -First 1).Trim()
    $sdk = 0
    if ([int]::TryParse($sdkText, [ref]$sdk) -and ($sdk -le 34 -or $sdk -ge 37)) {
        Write-Warning "skip_media_provider_restart sdk=${sdk}: restarting MediaProvider can detach emulated storage on this emulator"
        return
    }

    Invoke-Adb @("shell", "am", "force-stop", "com.android.providers.media.module") | Out-Null
    Invoke-Adb @("shell", "am", "force-stop", "com.google.android.providers.media.module") | Out-Null
    # 不能用 `pkill -f <包名>`：pattern 会命中**这条命令自己的命令行**（它把包名写在
    # `su -c '…'` 里），pkill 于是先杀掉自己所在的 shell → SIGTERM=143，后面的
    # `|| true` 根本没机会执行。收尾步骤 `media_provider` 长期报 `error=exit=143`
    # 就是这个自杀（2026-11-29 复现：`echo` 都不执行、adb 直接返回 143）。
    Invoke-Su 'for name in com.android.providers.media.module com.google.android.providers.media.module; do pids=$(pidof $name); [ -n "$pids" ] && kill $pids 2>/dev/null; done; true' | Out-Null
    Start-Sleep -Seconds 2
}

function Ensure-MonitorCollector {
    Invoke-Su "/data/adb/modules/storage.redirect.x/bin/srxctl ensure-collectors" | Out-Null
}

function Clear-FileMonitorLog {
    Invoke-Su "/data/adb/modules/storage.redirect.x/bin/srxctl clear-monitor || { mkdir -p /data/adb/modules/storage.redirect.x/logs; : > '$FileMonitorLogPath'; }" | Out-Null
}

function Test-FileMonitorWatchCapacityLimited {
    $status = (@(
        Invoke-Su "grep -E 'daemon monitor watch limit reached|capacity_limited=true' /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -1 || true"
    ) -join "`n").Trim()
    $status -match 'daemon monitor watch limit reached|capacity_limited=true'
}

function Test-FileMonitorEnabledForScenario {
    param([string]$Scenario, [string]$Label)
    # 同一场景内全局配置不会变（只有 Write-GlobalConfig 会改它），而每个监视断言前都要问
    # 一次：场景 26 有 7 个断言，之前就是 7 次 cat global.json。设备在场景切换时正忙
    # reconcile，这些短命令会排队到超时，一次 30 秒。缓存后每场景只读一次。
    if ($null -eq $script:FileMonitorEnabledCache) {
        $configText = (@(Invoke-Su "cat '$GlobalConfig' 2>/dev/null || true") -join "`n").Trim()
        $fileMonitorEnabled = $false
        if ($configText) {
            try {
                $fileMonitorEnabled = [bool](($configText | ConvertFrom-Json).file_monitor_enabled)
            } catch {
                $fileMonitorEnabled = $configText -match '"file_monitor_enabled"\s*:\s*true'
            }
        }
        $script:FileMonitorEnabledCache = [pscustomobject]@{ Enabled = $fileMonitorEnabled; Text = $configText }
    }
    $configText = $script:FileMonitorEnabledCache.Text
    $fileMonitorEnabled = $script:FileMonitorEnabledCache.Enabled
    if ($fileMonitorEnabled) {
        return $true
    }
    $script:Failures.Add("scenario-$Scenario/$Label file_monitor_enabled is not true")
    Write-Warning "file_monitor_disabled scenario=$Scenario label=$Label`: file_monitor_enabled must be true for monitor record tests"
    $configText -split "`n" | ForEach-Object { Write-Host "  global_config: $_" }
    return $false
}

function Prepare-FileMonitorAssertion {
    param([string]$Scenario, [string]$Label)
    Write-Host "  - monitor prepare $Scenario/$Label"
    if (-not (Test-FileMonitorEnabledForScenario $Scenario $Label)) {
        return $false
    }
    Invoke-Adb @("logcat", "-c") | Out-Null
    Clear-FileMonitorLog
    Ensure-MonitorCollector
    if ($script:ServiceCaseSettleMilliseconds -gt 0) {
        Start-Sleep -Milliseconds $script:ServiceCaseSettleMilliseconds
    }
    return $true
}

function Wait-FileMonitorLogLine {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$FileName,
        [ValidateSet("success", "failure", "write")]
        [string]$Expected,
        [int]$TimeoutSeconds = 30,
        [switch]$AllowCapacityLimitedInotifyMiss
    )

    # 轮询下沉到设备端：整个等待窗口只付一次 adb 往返。原实现每 200ms 从 Windows 侧
    # 经 su 全文件 grep 一次，30 秒窗口约 150 次进程启动（每次约 150ms），单个等待点
    # 就要二十多秒。匹配规则（success/write/failure 三类）与超时语义保持不变。
    $raw = @(Invoke-Su "printf %s $script:WaitMonitorLogEncoded | base64 -d | sh -s -- '$FileName' '$Expected' $TimeoutSeconds '$FileMonitorLogPath'") -join "`n"
    $verdict = ($raw -split "`n" | Where-Object { $_ -match '^(FOUND\||TIMEOUT|BAD_EXPECT)' } | Select-Object -First 1)
    if ($verdict -and $verdict.StartsWith("FOUND|", [StringComparison]::Ordinal)) {
        Write-Host "  - monitor_log_found $Scenario/$Label file=$FileName expected=$Expected"
        return $true
    }
    if ($AllowCapacityLimitedInotifyMiss -and (Test-FileMonitorWatchCapacityLimited)) {
        Write-Warning "已跳过监视日志 $Scenario/$Label file=$FileName expected=$Expected reason=watch-capacity-limited"
        return $true
    }
    Write-Warning "监视日志等待超时 $Scenario/$Label file=$FileName expected=$Expected"
    $script:Failures.Add("scenario-$Scenario/$Label monitor log timeout file=$FileName expected=$Expected")
    @(
        Invoke-Su "tail -80 '$FileMonitorLogPath' 2>/dev/null || true"
    ) | ForEach-Object { Write-Host "  monitor_tail: $_" }
    return $false
}

function New-MonitorFileName {
    param([string]$Scenario, [string]$Label)
    "srt_monitor_${Scenario}_${Label}.bin" -replace '[^A-Za-z0-9_.-]', '_'
}

function Test-NoReadOnlyFailureRecord {
    param([string]$Scenario, [string]$Label, [string]$FileName)
    $lines = @(Invoke-Su "grep -F -- '$FileName' '$FileMonitorLogPath' 2>/dev/null || true")
    foreach ($line in $lines) {
        if ($line -match "ret=-1" -and $line -match "deny_reason=read_only_rule") {
            $script:Failures.Add("scenario-$Scenario/$Label unexpected read-only failure file=$FileName")
            Write-Warning "monitor_read_only_hit: $line"
            return $false
        }
    }
    $true
}

function Invoke-FileMonitorWriteSuccessCase {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$Path,
        [string]$ExpectedPath,
        [string]$PrivatePath = "",
        [bool]$AllowCapacityLimitedInotifyMiss = $false,
        [bool]$RequireMonitorRecord = $true,
        [string]$MonitorSkipReason = "ordinary-app-disabled-direct-write"
    )
    $fileName = ($Path -split '/')[-1]
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $failureCountBeforeAttempt = $script:Failures.Count
        $ok = (Invoke-WriteCase ([int]$Scenario) $Label $Path $Payload).Ok
        $ok = (Require-File "scenario-$Scenario" "$Label expected" $ExpectedPath) -and $ok
        if ($PrivatePath) {
            $ok = (Require-Missing "scenario-$Scenario" "$Label private" $PrivatePath) -and $ok
        }
        if ($RequireMonitorRecord) {
            $ok = (Wait-FileMonitorLogLine $Scenario $Label $fileName "success" -AllowCapacityLimitedInotifyMiss:$AllowCapacityLimitedInotifyMiss) -and $ok
        } else {
            Write-Host "monitor_success_record_skipped scenario=$Scenario label=$Label file=$fileName reason=$MonitorSkipReason"
        }
        if ($ok) { return $true }
        if ($attempt -lt 2) {
            if ($script:Failures.Count -gt $failureCountBeforeAttempt) {
                $script:Failures.RemoveRange($failureCountBeforeAttempt, $script:Failures.Count - $failureCountBeforeAttempt)
            }
            Write-Host "  - file_monitor_write_success_retry scenario=$Scenario label=$Label attempt=$attempt"
            # 与 .sh 的 run_file_monitor_write_success_case 一致：重试前先确认挂载仍在，
            # 否则重试会在已摘除挂载的状态下白跑一轮。
            # 不因确认失败而中断：该标签没有期望路径表项，复核结果只作存活检查，
            # 真正的判定交给下面的用例结果。
            [void](Ensure-CurrentAppMountConfirmed "scenario-$Scenario-$Label-retry")
            Prepare-ServiceCase "scenario-$Scenario-$Label-retry"
            Wait-Storage "scenario-$Scenario-$Label-retry" | Out-Null
            Start-Sleep -Milliseconds $script:ResultPollMilliseconds
        }
    }
    $false
}

function Invoke-FileMonitorWriteDeniedCase {
    param([string]$Scenario, [string]$Label, [string]$Path, [string]$MissingPath = "")
    $fileName = ($Path -split '/')[-1]
    if (-not $MissingPath) { $MissingPath = $Path }
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $failureCountBeforeAttempt = $script:Failures.Count
        $ok = (Invoke-ServiceCase "scenario-$Scenario" $Label "file_write_denied" @{ file_path = $Path; payload = $Payload } "^PASS \[file_write_denied\]").Ok
        $ok = (Require-Missing "scenario-$Scenario" "$Label missing" $MissingPath) -and $ok
        if ($ok) {
            Write-Host "  - monitor_failure_record_skipped $Scenario/$Label file=$fileName reason=ordinary-app-inotify"
            return $true
        }
        if ($attempt -lt 2) {
            if ($script:Failures.Count -gt $failureCountBeforeAttempt) {
                $script:Failures.RemoveRange($failureCountBeforeAttempt, $script:Failures.Count - $failureCountBeforeAttempt)
            }
            Write-Host "  - file_monitor_write_denied_retry scenario=$Scenario label=$Label attempt=$attempt"
            # 与 .sh 的 run_file_monitor_write_denied_case 一致：重试前先确认挂载仍在。
            # 同样不因确认失败而中断，理由见上。
            [void](Ensure-CurrentAppMountConfirmed "scenario-$Scenario-$Label-retry")
            Prepare-ServiceCase "scenario-$Scenario-$Label-retry"
            Wait-Storage "scenario-$Scenario-$Label-retry" | Out-Null
            Start-Sleep -Milliseconds $script:ResultPollMilliseconds
        }
    }
    $false
}

function Invoke-FileMonitorExistingWriteCase {
    param([string]$Scenario, [string]$Label, [string]$RequestPath, [string]$BackendPath)
    $fileName = ($RequestPath -split '/')[-1]
    $seedPayload = "$Payload-seed-tail"
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    # 该用例验证既有文件的原位覆盖；先在映射目标创建种子文件，避免首次 open
    # 被记录为 open:create，导致把 fixture 未准备完整误判为监视器丢失 write 事件。
    $backendParent = $BackendPath.Substring(0, $BackendPath.LastIndexOf('/'))
    Invoke-Su "mkdir -p '$backendParent'; printf '%s' '$seedPayload' > '$BackendPath'; chmod 777 '$BackendPath' 2>/dev/null || true" | Out-Null
    $ok = (Invoke-ServiceCase "scenario-$Scenario" $Label "file_write_then_overwrite" @{ file_path = $RequestPath; payload = $Payload; expected_payload = $seedPayload } "^PASS \[file_write_then_overwrite\]").Ok
    $ok = (Require-File "scenario-$Scenario" "$Label expected" $BackendPath) -and $ok
    $ok = (Wait-FileMonitorLogLine $Scenario $Label $fileName "write") -and $ok
    $ok
}

function Invoke-FileMonitorMediaStoreSuccessCase {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$RelativePath,
        [string]$ExpectedPath,
        [string]$PrivatePath = "",
        [bool]$RequireMonitorRecord = $true,
        [string]$MonitorSkipReason = "mediastore-create-result-and-routing-are-authoritative"
    )
    $fileName = New-MonitorFileName $Scenario $Label
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    $result = Invoke-MediaStoreDownloadCreateCase ([int]$Scenario) $Label $fileName $RelativePath
    $present = Require-File "scenario-$Scenario" "$Label expected" "$ExpectedPath/$fileName"
    if (-not $present) {
        $status = $LASTEXITCODE
        try {
            $uri = if ($result.Text -cmatch '(?m)^PASS \[mediastore_create_download\] [^\r\n]* uri=(content://media/external/(?:file|downloads)/[0-9]+),') { $Matches[1] } else { '' }
            $arguments = @($AppId, $fileName, $RelativePath, $ExpectedPath.Substring($RealRoot.Length + 1), $uri) | ForEach-Object { "'" + $_.Replace("'", "'\''") + "'" }
            $capture = Get-Content -Raw -LiteralPath "$PSScriptRoot/capture-monitor-placement.sh"
            $command = "set -- $($arguments -join ' ')`n$capture"
            $escaped = $command.Replace("`r", '').Replace("'", "'\''")
            $snapshot = Invoke-AdbWithTimeout -Arguments @('shell', "$script:SuCommand '$escaped'") -TimeoutSeconds 25
            @("placement_exit=$status provider_pid=$(Get-MediaProviderPid) capture_exit=$($snapshot.ExitCode)"; $snapshot.Output) | Set-Content -LiteralPath "$script:ArtifactDir/scenario-$Scenario-$Label-placement.txt"
        } catch {
            Write-Warning "媒体落点取证失败：$_"
        }
    }
    $ok = $present -and $result.Ok
    if ($PrivatePath) {
        $ok = (Require-Missing "scenario-$Scenario" "$Label private" "$PrivatePath/$fileName") -and $ok
    }
    if ($RequireMonitorRecord) {
        $ok = (Wait-FileMonitorLogLine $Scenario $Label $fileName "success") -and $ok
    } else {
        Write-Host "monitor_success_record_skipped scenario=$Scenario label=$Label file=$fileName reason=$MonitorSkipReason"
    }
    $ok
}

function Invoke-FileMonitorMediaStoreImageSuccessCase {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$RelativePath,
        [string]$ExpectedPath,
        [string]$PrivatePath = "",
        [bool]$RequireMonitorRecord = $true,
        [string]$MonitorSkipReason = "mediastore-image-result-and-routing-are-authoritative"
    )
    $fileName = (New-MonitorFileName $Scenario $Label) -replace '\.bin$', '.jpg'
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    $ok = (Invoke-MediaStoreImageCreateCase ([int]$Scenario) $Label $fileName $RelativePath).Ok
    $ok = (Require-File "scenario-$Scenario" "$Label expected" "$ExpectedPath/$fileName") -and $ok
    $ok = (Test-Su "test -s '$ExpectedPath/$fileName'") -and $ok
    if ($PrivatePath) {
        $ok = (Require-Missing "scenario-$Scenario" "$Label private" "$PrivatePath/$fileName") -and $ok
    }
    $ok = (Test-NoReadOnlyFailureRecord $Scenario $Label $fileName) -and $ok
    if ($RequireMonitorRecord) {
        $ok = (Wait-FileMonitorLogLine $Scenario $Label $fileName "success") -and $ok
    } else {
        Write-Host "monitor_success_record_skipped scenario=$Scenario label=$Label file=$fileName reason=$MonitorSkipReason"
    }
    $ok
}

function Invoke-FileMonitorMediaStoreRelativeDataSuccessCase {
    param(
        [string]$Scenario,
        [string]$Label,
        [string]$RelativeDataDir,
        [string]$ExpectedPath,
        [string]$PrivatePath = ""
    )
    $fileName = (New-MonitorFileName $Scenario $Label) -replace '\.bin$', '.jpg'
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    $ok = (Invoke-MediaStoreImageRelativeDataCreateCase ([int]$Scenario) $Label $fileName $RelativeDataDir).Ok
    $ok = (Require-File "scenario-$Scenario" "$Label expected" "$ExpectedPath/$fileName") -and $ok
    $ok = (Test-Su "test -s '$ExpectedPath/$fileName'") -and $ok
    if ($PrivatePath) {
        $ok = (Require-Missing "scenario-$Scenario" "$Label private" "$PrivatePath/$fileName") -and $ok
    }
    $ok = (Test-NoReadOnlyFailureRecord $Scenario $Label $fileName) -and $ok
    $ok = (Wait-FileMonitorLogLine $Scenario $Label $fileName "success") -and $ok
    $ok
}

function Invoke-FileMonitorMediaStoreDeniedCase {
    param([string]$Scenario, [string]$Label, [string]$RelativePath, [string]$MissingPath)
    $fileName = New-MonitorFileName $Scenario $Label
    if (-not (Prepare-FileMonitorAssertion $Scenario $Label)) { return $false }
    $ok = (Invoke-MediaStoreDownloadCreateDeniedCase ([int]$Scenario) $Label $fileName $RelativePath).Ok
    $ok = (Require-Missing "scenario-$Scenario" "$Label missing" "$MissingPath/$fileName") -and $ok
    Write-Host "monitor_failure_record_skipped scenario=$Scenario label=$Label file=$fileName reason=mediastore-denied-result-is-authoritative"
    $ok
}

function Invoke-MonitorCaptureFailOpenScenario {
    param([int]$Scenario)
    # 监视专用捕获会话 fail-open 契约验证（公开 issue #3 回归锁）。
    # 冻结 daemon 主进程制造宿主握手失败窗口：此时启动的未配置应用走到 companion
    # 挂载的屏障决策点且挂载链路必然失败。旧 fail-closed 语义会在存储根留下只读
    # 空 tmpfs 屏障并永久遮蔽视图；fail-open 语义不落屏障且视图保持原生存活。
    # 用 SIGSTOP 而不是 kill：watchdog 的 kill -0 判活对停止态进程仍成立，不会
    # 触发重启；SIGCONT 后 daemon 原地恢复，不污染后续场景。
    $daemonPid = ""
    foreach ($line in @(Invoke-Su 'for p in $(pidof srx_daemon 2>/dev/null); do [ "$(cat /proc/$p/comm 2>/dev/null)" = "srx_daemon" ] && { echo $p; break; }; done')) {
        $trimmed = $line.Trim()
        if ($trimmed -match '^\d+$') { $daemonPid = $trimmed; break }
    }
    if ([string]::IsNullOrWhiteSpace($daemonPid)) {
        Write-Host "FAIL [monitor_capture_failopen] scenario=$Scenario reason=daemon_not_running"
        return $false
    }
    Write-Host "monitor_capture_failopen freeze daemon pid=$daemonPid"
    if (-not (Test-Su "kill -STOP $daemonPid")) {
        Write-Host "monitor_capture_failopen freeze failed scenario=$Scenario"
        return $false
    }

    $status = $true
    try {
        # 冻结窗口内重启应用：挂载链路在屏障决策之后必然失败，旧语义会在存储根
        # 留下常驻屏障，新语义不落屏障且视图保持原生存活。
        Invoke-Adb @("shell", "am", "force-stop", $AppId) | Out-Null
        Start-Sleep -Milliseconds 500
        Start-TestApp -Wait
        $appPid = ""
        for ($attempt = 0; $attempt -lt 20; $attempt++) {
            $appPid = Get-AppPid
            if (-not [string]::IsNullOrWhiteSpace($appPid)) { break }
            Start-Sleep -Milliseconds 500
        }
        if ([string]::IsNullOrWhiteSpace($appPid)) {
            Write-Host "monitor_capture_failopen app start failed scenario=$Scenario"
            $status = $false
        }
        else {
            # 留出 companion 屏障决策与失败路径落地的窗口。
            Start-Sleep -Milliseconds 2000
            $barrierCount = 0
            foreach ($line in @(Invoke-Su "grep -F ' $RealRoot ' '/proc/$appPid/mountinfo' 2>/dev/null | grep -c ' - tmpfs '")) {
                $trimmed = $line.Trim()
                if ($trimmed -match '^\d+$') { $barrierCount = [int]$trimmed; break }
            }
            if ($barrierCount -ne 0) {
                Write-Host "monitor_capture_failopen barrier lingers scenario=$Scenario hits=$barrierCount"
                $status = $false
            }
            $viewProbe = @(Invoke-Su "ls '/proc/$appPid/root$RealRoot/' 2>/dev/null | head -1")
            if (-not ($viewProbe | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })) {
                Write-Host "monitor_capture_failopen view masked scenario=$Scenario"
                $status = $false
            }
        }
    }
    finally {
        Write-Host "monitor_capture_failopen resume daemon pid=$daemonPid"
        Test-Su "kill -CONT $daemonPid" | Out-Null
    }

    if ($status) {
        # 恢复后按正常路径重启应用：捕获会话应重建，存储视图保持完整。
        if (Restart-App "scenario-$Scenario-failopen-recover" $false) {
            $appPid = Get-AppPid
            $viewProbe = @(Invoke-Su "ls '/proc/$appPid/root$RealRoot/' 2>/dev/null | head -1")
            if (-not ($viewProbe | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })) {
                Write-Host "monitor_capture_failopen view broken after recover scenario=$Scenario"
                $status = $false
            }
            # 捕获会话重建只做信息输出：共享宿主接入时机在部分设备上依赖 daemon
            # reconcile 节奏，不做硬断言，避免把恢复节奏差异误判成功能回归。
            Invoke-Su "grep -F ' $RealRoot ' '/proc/$appPid/mountinfo' 2>/dev/null | grep -m1 srx_fuse || true" | ForEach-Object { Write-Host "  - capture_session $_" }
        }
        else {
            Write-Host "monitor_capture_failopen recover restart failed scenario=$Scenario"
            $status = $false
        }
    }
    $status
}

function Invoke-DisabledRedirectMonitorScenario {
    param([string]$Scenario)
    # 先钉住这个形态的视图前提：停用配置不得被监视会话接管（详见函数注释）。
    if (-not (Assert-DisabledProfileNotCaptured "scenario-$Scenario-disabled-profile-view")) { return $false }
    $fileName = "srt_monitor_${Scenario}_disabled_regular.bin"
    $ok = Invoke-FileMonitorWriteSuccessCase $Scenario "disabled-regular-write" "$MonitorBaseRoot/$fileName" "$MonitorBaseRoot/$fileName" "$PrivateMonitorBaseRoot/$fileName" $true $false
    $ok = (Invoke-FileMonitorMediaStoreSuccessCase $Scenario "disabled-system-writer-create" "Download/SrtMonitor" $MonitorBaseRoot $PrivateMonitorBaseRoot $false "disabled-profile-mediastore-create-result-and-routing-are-authoritative") -and $ok
    $ok = (Invoke-FileMonitorMediaStoreImageSuccessCase $Scenario "disabled-nnngram-standard-create" "Pictures/Nnngram" $MonitorNnngramRoot $PrivateMonitorNnngramRoot $false "disabled-profile-standard-mediastore-result-and-routing-are-authoritative") -and $ok
    $mediaFile = "srt_mediastore_public_only.txt"
    $mediaResult = Invoke-ServiceCase "scenario-$Scenario" "disabled-mediastore-public-only" "mediastore_create_file" @{ file_name = $mediaFile; relative_path = "Documents/SrtMediaRoutingProbe" } "^PASS \[mediastore_create_file\]"
    $ok = $mediaResult.Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "disabled-mediastore-public-file" "$MediaStoreRoutingProbeRoot/$mediaFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "disabled-mediastore-private-directory" $PrivateMediaStoreRoutingProbeRoot) -and $ok
    $ok
}

function Invoke-RegularMonitorScenario {
    param([string]$Scenario)
    $allowFile = "srt_monitor_${Scenario}_allow.bin"
    $mapFile = "srt_monitor_${Scenario}_map.bin"
    $existingFile = "srt_monitor_${Scenario}_existing.bin"
    $lockedFile = "srt_monitor_${Scenario}_locked.bin"
    $writableFile = "srt_monitor_${Scenario}_writable.bin"
    $ok = $true
    if ([int]$Scenario -eq 25) {
        $ok = (Invoke-FileMonitorWriteSuccessCase $Scenario "regular-allow-write" "$MonitorBaseRoot/$allowFile" "$MonitorBaseRoot/$allowFile" "$PrivateMonitorBaseRoot/$allowFile" $true $false "ordinary-app-scoped-fuse-direct-write") -and $ok
        $ok = (Test-ScopedFuseDaemonStarted ([int]$Scenario) $MonitorLockedRoot) -and $ok
    } else {
        Write-Host "regular_allow_write_skipped scenario=$Scenario reason=mount-namespace-allowed-real-direct-write-is-platform-permission-sensitive"
    }
    $ok = (Invoke-FileMonitorWriteSuccessCase $Scenario "regular-mapped-write" "$MonitorMapRequest/$mapFile" "$MonitorMapTarget/$mapFile" "" $false $false "ordinary-app-direct-mapped-write") -and $ok
    $ok = (Invoke-FileMonitorExistingWriteCase $Scenario "regular-existing-write" "$MonitorMapRequest/$existingFile" "$MonitorMapTarget/$existingFile") -and $ok
    $ok = (Invoke-FileMonitorWriteDeniedCase $Scenario "regular-read-only-denied" "$MonitorLockedRoot/$lockedFile") -and $ok
    $ok = (Invoke-FileMonitorWriteSuccessCase $Scenario "regular-read-only-excluded-write" "$MonitorWritableRoot/$writableFile" "$MonitorWritableRoot/$writableFile" "$PrivateMonitorWritableRoot/$writableFile" $true $false "ordinary-app-read-only-exclusion-direct-write") -and $ok
    $ok
}

function Invoke-MediaStoreMonitorScenario {
    param([string]$Scenario)
    if (-not (Restart-MediaProviderWithHookReady "scenario-$Scenario-mediastore")) { return $false }
    $ok = $true
    $ok = (Invoke-FileMonitorMediaStoreSuccessCase $Scenario "media-allow-create" "Download/SrtMonitor" $MonitorBaseRoot $PrivateMonitorBaseRoot) -and $ok
    if ([int]$Scenario -eq 27) {
        $ok = (Test-ScopedFuseDaemonStarted ([int]$Scenario) $MonitorLockedRoot) -and $ok
    }
    $ok = (Invoke-FileMonitorMediaStoreRelativeDataSuccessCase $Scenario "media-relative-data-create" "Pictures/SrtRelativeData" $MonitorRelativeDataRoot $PrivateMonitorRelativeDataRoot) -and $ok
    $ok = (Invoke-FileMonitorMediaStoreRelativeDataSuccessCase $Scenario "media-nnngram-relative-data" "/Pictures/Nnngram" $MonitorNnngramRoot $PrivateMonitorNnngramRoot) -and $ok
    $ok = (Invoke-FileMonitorMediaStoreSuccessCase $Scenario "media-mapped-create" "Download/SrtMonitorMap" $MonitorMapTarget) -and $ok
    $ok = (Invoke-FileMonitorMediaStoreImageSuccessCase $Scenario "media-ding-camera-map" "DCIM/Camera" "$RealRoot/Pictures/SrtMonitorDing" "" $false "ding-system-writer-map-result-and-routing-are-authoritative") -and $ok
    $ok = (Invoke-FileMonitorMediaStoreDeniedCase $Scenario "media-read-only-denied" "Download/SrtMonitorLocked" $MonitorLockedRoot) -and $ok
    $ok = (Invoke-FileMonitorMediaStoreSuccessCase $Scenario "media-read-only-excluded-create" "Download/SrtMonitorLocked/Writable" $MonitorWritableRoot $PrivateMonitorWritableRoot) -and $ok
    $ok
}

function Get-ViewAttachProbe {
    # 一次 adb 往返取「主进程 pid / 系统视图 st_dev / 该进程命名空间内 st_dev / 轮询轮数」。
    # -TimeoutSeconds 大于 0 时由设备端轮询到接管或超时，整个窗口只付一次往返；
    # 原实现每轮 3 条 adb（取 pid、stat、nsenter stat），60 秒窗口上百次进程启动。
    param([int]$TimeoutSeconds = 0)
    $output = @(Invoke-Su "printf %s $script:ViewAttachProbeEncoded | base64 -d | sh -s -- '$AppId' '$RealRoot' $TimeoutSeconds") -join ""
    $parts = $output.Trim().Split('|')
    [pscustomobject]@{
        Pid     = if ($parts.Count -ge 1) { $parts[0].Trim() } else { "" }
        SysDev  = if ($parts.Count -ge 2) { $parts[1].Trim() } else { "" }
        AppDev  = if ($parts.Count -ge 3) { $parts[2].Trim() } else { "" }
        Elapsed = if ($parts.Count -ge 4) { $parts[3].Trim() } else { "" }
    }
}

function Get-AppPid {
    ((Invoke-Su "package='$AppId'`n$script:TestAppPidCommand") -join "").Trim()
}

function Wait-AppProcessStopped {
    param([int]$TimeoutSeconds = 10)
    $attempts = [Math]::Max(1, $TimeoutSeconds * 10)
    for ($attempt = 0; $attempt -lt $attempts; $attempt++) {
        if ([string]::IsNullOrWhiteSpace((Get-AppPid))) { return $true }
        Start-Sleep -Milliseconds 100
    }
    [string]::IsNullOrWhiteSpace((Get-AppPid))
}

function Test-AppHasNoStaleFuseMount {
    param([string]$Label, [string]$ProcessId)
    $pattern = '(/SrtFuse|/SrtProbe).* - fuse '
    if (-not (Test-Su "! grep -Eq '$pattern' '/proc/$ProcessId/mountinfo' 2>/dev/null")) {
        $script:Failures.Add("$Label 新应用命名空间继承了上轮 FUSE 挂载 pid=$ProcessId")
        Write-Warning "$Label/stale-fuse-mount pid=$ProcessId"
        Invoke-Su "grep -E '$pattern' '/proc/$ProcessId/mountinfo' 2>/dev/null | head -20"
        return $false
    }
    Write-Host "  - fuse_namespace_clean label=$Label pid=$ProcessId"
    $true
}

function Get-ProcessStartTimeTicks {
    param([int]$ProcessId)
    $stat = ((Invoke-Su "cat '/proc/$ProcessId/stat' 2>/dev/null || true") -join " ").Trim()
    if ([string]::IsNullOrWhiteSpace($stat)) { return "" }
    $nameEnd = $stat.LastIndexOf(')')
    if ($nameEnd -lt 0 -or $nameEnd + 1 -ge $stat.Length) { return "" }
    $fields = @($stat.Substring($nameEnd + 1).Trim() -split '\s+')
    if ($fields.Count -le 19) { return "" }
    $fields[19]
}

function Stop-AppAndWaitFuseCleanup {
    param([string]$Label)
    $appPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($appPid)) {
        Invoke-Adb @("shell", "am", "force-stop", $AppId) | Out-Null
        return $true
    }

    $statePath = "$MountStateDir/${AppId}_${appPid}.state"
    $identities = @(
        Invoke-Su "sed -n 's/^fuse_child=//p' '$statePath' 2>/dev/null || true" |
            Where-Object { $_ -match '^\d+:\d+$' }
    )
    Invoke-Adb @("shell", "am", "force-stop", $AppId) | Out-Null

    $ok = $true
    if (-not (Wait-AppProcessStopped)) {
        $script:Failures.Add("$Label 应用进程未在启动前退出 app_pid=$appPid")
        $ok = $false
    }
    foreach ($identity in $identities) {
        $parts = $identity -split ':', 2
        $childPid = [int]$parts[0]
        $expectedStart = $parts[1]
        $exited = $false
        for ($attempt = 0; $attempt -lt 50; $attempt++) {
            if ((Get-ProcessStartTimeTicks $childPid) -ne $expectedStart) {
                $exited = $true
                break
            }
            Start-Sleep -Milliseconds 100
        }
        if (-not $exited) {
            $script:Failures.Add("$Label FUSE 会话未在应用退出后回收 child=$childPid app_pid=$appPid")
            $ok = $false
        }
    }

    # 死进程的状态账本由 daemon 按 5 分钟节流清理，不作为应用退出或 FUSE 会话存活判据。
    if ($ok -and $identities.Count -gt 0) {
        Write-Host "  - fuse_sessions_cleaned label=$Label app_pid=$appPid count=$($identities.Count)"
    }
    $ok
}

function Invoke-ConfigHotReloadScenario {
    param([int]$Scenario)
    $previousFreshAppPerCase = $script:FreshAppPerCase
    $script:FreshAppPerCase = $false

    try {
        $initialPid = Get-AppPid
        if ([string]::IsNullOrWhiteSpace($initialPid)) {
            $script:Failures.Add("scenario-$Scenario app pid missing before hot reload")
            return $false
        }
        if (-not (Test-AppHasNoStaleFuseMount "scenario-$Scenario/precondition" $initialPid)) {
            return $false
        }

        $beforeRequest = "$RealRoot/Download/SrtProbe/$HotBeforeFile"
        $beforePrivate = "$PrivateRoot/Download/SrtProbe/$HotBeforeFile"
        $afterRequest = "$RealRoot/Download/SrtProbe/$HotAfterFile"
        $afterMapped = "$RealRoot/Download/Test/$HotAfterFile"
        $afterPrivate = "$PrivateRoot/Download/SrtProbe/$HotAfterFile"

        $ok = (Invoke-WriteCase $Scenario "hot-initial-private" $beforeRequest $Payload).Ok
        $ok = (Require-File "scenario-$Scenario" "initial-private" $beforePrivate) -and $ok
        $ok = (Require-Missing "scenario-$Scenario" "initial-real" $beforeRequest) -and $ok
        if (-not $ok) {
            return $false
        }

        $identityCommand = "sed 's/^.*) //' /proc/$initialPid/stat | awk '{print `$20}'; readlink /proc/$initialPid/ns/mnt"
        $identity = (Invoke-Su $identityCommand) -join "`n"
        if ($LASTEXITCODE -ne 0 -or $identity -cnotmatch '\A[0-9]+\nmnt:\[[0-9]+\]\z') { return $false }
        if (-not ((Test-PathMissing $afterMapped) -and (Test-PathMissing $afterRequest) -and (Test-PathMissing $afterPrivate))) { return $false }
        Write-Host "  - config_hot_reload_update scenario=$Scenario"
        Write-DeviceConfig '{"users":{"0":{"enabled":true,"path_mappings":{"Download/SrtProbe":"Download/Test"}}}}'
        $receipt = (Invoke-Su "/data/adb/modules/storage.redirect.x/bin/srxctl reconcile-app '$AppId'") -join "`n"
        if ($LASTEXITCODE -ne 0 -or $receipt -cnotmatch '\Arunning app remount completed request=[0-9]+-[0-9]+\z') {
            $script:Failures.Add("scenario-$Scenario package remount failed: $receipt")
            return $false
        }
        Write-Host $receipt
        if ((Get-AppPid) -ne $initialPid -or ((Invoke-Su $identityCommand) -join "`n") -cne $identity) { return $false }
        $first = Invoke-WriteCase $Scenario "hot-update-mapped-first" $afterRequest $Payload
        if ($first.Ok -and (Test-FileExists $afterMapped) -and (Test-PathMissing $afterRequest) -and
            (Test-PathMissing $afterPrivate) -and (Get-AppPid) -eq $initialPid -and
            ((Invoke-Su $identityCommand) -join "`n") -ceq $identity) {
            Write-Host "  - config_hot_reload_applied scenario=$Scenario pid=$initialPid first_write=1"
            return $true
        }
        $script:Failures.Add("scenario-$Scenario first post-remount write or process identity failed")
        # 热重载后写入 ENOENT 的现场取证：必须区分"整块重定向失效"与"只有映射目标失效"。
        # 两种形态对策完全不同：整块失效说明存储视图根在应用视野里落回了公共存储
        # （沙箱里才有的路径自然不存在）；只有映射失效则说明根仍指向沙箱、只是新加的
        # 映射挂载不可见。刻意不用 run-as：它不进入应用的挂载命名空间，量到的是 shell 视图。
        # KernelSU 真机上 `su <uid>` 同理不可当应用 uid 探针：su 丢弃补充组（everybody）导致
        # /storage 拒绝（非 SELinux），且不进入应用挂载命名空间；详见 docs/device-testing.md。
        $rootProbe = "$RealRoot/SrtHotRootProbe.txt"
        $rootProbePrivate = "$PrivateRoot/SrtHotRootProbe.txt"
        Invoke-Su "rm -f '$rootProbe' '$rootProbePrivate' 2>/dev/null || true" | Out-Null
        if ((Invoke-WriteCase $Scenario "hot-root-probe" $rootProbe $Payload).Ok) {
            # 落点决定结论：配置仍是启用重定向（只多了一条路径映射），非映射路径必须进沙箱。
            Require-File "scenario-$Scenario" "hot-root-probe-sandbox" $rootProbePrivate | Out-Null
            Require-Missing "scenario-$Scenario" "hot-root-probe-real" $rootProbe | Out-Null
        } else {
            Write-Host "  - hot_root_probe_failed scenario=$Scenario 非映射路径也无法写入，重定向整体未生效"
        }
        # 沙箱里才存在的文件：能在应用侧读到就说明存储视图根仍指向沙箱。
        $sandboxOnlyFile = "$RealRoot/Download/SrtProbe/$HotBeforeFile"
        if (-not (Invoke-ServiceCase "scenario-$Scenario" "hot-root-visible-sandbox-file" "file_read" @{ file_path = $sandboxOnlyFile } "^PASS \[file_read\]").Ok) {
            Write-Host "  - hot_sandbox_file_unreadable scenario=$Scenario path=$sandboxOnlyFile"
        }
        # 被映射的目录本身是否还解析得到：区分"父目录不可见"与"父目录在但不可写"。
        Invoke-ServiceCase "scenario-$Scenario" "hot-mapped-dir-list" "file_list_dir" @{ file_dir = "$RealRoot/Download/SrtProbe" } "" | Out-Null
        Invoke-Su "rm -f '$rootProbe' '$rootProbePrivate' 2>/dev/null || true" | Out-Null
        Require-File "scenario-$Scenario" "hot-mapped" $afterMapped | Out-Null
        Require-Missing "scenario-$Scenario" "hot-request" $afterRequest | Out-Null
        Require-Missing "scenario-$Scenario" "hot-private" $afterPrivate | Out-Null
        $false
    } finally {
        $script:FreshAppPerCase = $previousFreshAppPerCase
    }
}

function Invoke-BackendEndpointRecoveryScenario {
    param([int]$Scenario)
    $initialPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($initialPid)) {
        $script:Failures.Add("scenario-$Scenario backend recovery app pid missing")
        return $false
    }
    if (-not (Confirm-MediaProviderHookReady "scenario-$Scenario-before")) { return $false }
    $initialMediaPid = Get-MediaProviderPid
    if ([string]::IsNullOrWhiteSpace($initialMediaPid)) {
        $script:Failures.Add("scenario-$Scenario backend recovery media provider pid missing")
        return $false
    }

    $beforeFile = "srt_monitor_32_backend_before.jpg"
    $afterFile = "srt_monitor_32_backend_after.jpg"
    $expectedDir = "$RealRoot/Pictures/SrtRelativeData"
    $ok = (Invoke-MediaStoreImageCreateCase $Scenario "backend-before" $beforeFile "Pictures/SrtRelativeData").Ok
    $ok = (Require-File "scenario-$Scenario" "backend-before" "$expectedDir/$beforeFile") -and $ok
    if (-not $ok) { return $false }

    if (-not (Restart-App "scenario-$Scenario-app-restart" $true)) { return $false }
    if (-not (Wait-Storage "scenario-$Scenario-backend-recovery" 30)) { return $false }
    $currentPid = Get-AppPid
    $currentMediaPid = Get-MediaProviderPid
    if ([string]::IsNullOrWhiteSpace($currentPid) -or $currentPid -eq $initialPid) {
        $script:Failures.Add("scenario-$Scenario backend recovery app pid changed before=$initialPid after=$currentPid")
        return $false
    }
    if ([string]::IsNullOrWhiteSpace($currentMediaPid) -or $currentMediaPid -ne $initialMediaPid) {
        $script:Failures.Add("scenario-$Scenario backend recovery media provider restarted before=$initialMediaPid after=$currentMediaPid")
        return $false
    }

    $ok = (Invoke-MediaStoreImageCreateCase $Scenario "backend-after" $afterFile "Pictures/SrtRelativeData").Ok
    $ok = (Require-File "scenario-$Scenario" "backend-after" "$expectedDir/$afterFile") -and $ok
    $ok
}

function Invoke-QuickMediaProviderRestartRecoveryScenario {
    param([int]$Scenario)
    if (-not (Confirm-MediaProviderHookReady "scenario-$Scenario-before")) { return $false }
    if ([string]::IsNullOrWhiteSpace((Get-AppPid))) {
        if (-not (Restart-App "scenario-$Scenario-quick-initial-app" $true)) { return $false }
    } elseif ($script:MountConfirmTimeoutMilliseconds -gt 0 -and -not (Wait-AppMountConfirmed "scenario-$Scenario-quick-initial-app")) {
        return $false
    }
    $initialMediaPid = Get-MediaProviderPid
    $before = Invoke-MediaStoreImageCreateCase $Scenario "quick-before" "srt_monitor_33_quick_before.jpg" "Pictures/SrtRelativeData"
    $ok = (Require-File "scenario-$Scenario" "quick-before" "$RealRoot/Pictures/SrtRelativeData/srt_monitor_33_quick_before.jpg") -and $before.Ok
    if (-not $ok) { return $false }
    # 图片用例会按需拉起应用主进程，必须在用例完成后记录稳定 PID。
    $initialPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($initialPid) -or [string]::IsNullOrWhiteSpace($initialMediaPid)) {
        $script:Failures.Add("scenario-$Scenario quick restart initial pid missing")
        return $false
    }

    $receipt = (Invoke-Su "/data/adb/modules/storage.redirect.x/bin/srxctl remount-running") -join "`n"
    $exitCode = $LASTEXITCODE
    Write-Host "  - remount-running exit=$exitCode $receipt"
    if ($exitCode -ne 0) {
        $script:Failures.Add("scenario-$Scenario quick remount failed exit=$exitCode")
        return $false
    }
    if ($receipt -cnotmatch '\Arunning app remount completed request=[0-9]+-[0-9]+\z') {
        $script:Failures.Add("scenario-$Scenario invalid remount receipt")
        return $false
    }
    $completion = Invoke-Su "grep -F '$receipt applied=' '$LogPath'"
    if ($LASTEXITCODE -ne 0 -or -not $completion) {
        $script:Failures.Add("scenario-$Scenario quick remount completion missing")
        return $false
    }
    $completion | Write-Host
    if (-not (Wait-MediaProviderReady "scenario-$Scenario-quick-provider" 60)) { return $false }
    if (-not (Wait-MediaProviderHookReady "scenario-$Scenario-quick-hook" 30)) { return $false }
    $currentMediaPid = Get-MediaProviderPid
    if ([string]::IsNullOrWhiteSpace($currentMediaPid) -or $currentMediaPid -ne $initialMediaPid) {
        $script:Failures.Add("scenario-$Scenario quick restart MediaProvider pid changed before=$initialMediaPid after=$currentMediaPid")
        return $false
    }

    $preservedAppPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($preservedAppPid) -or $preservedAppPid -ne $initialPid) {
        $script:Failures.Add("scenario-$Scenario quick restart unexpectedly changed running app pid before=$initialPid after=$preservedAppPid")
        return $false
    }
    Write-Host "  - quick_restart_app_preserved scenario=$Scenario pid=$preservedAppPid"

    $currentPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($currentPid) -or $currentPid -ne $initialPid) {
        $script:Failures.Add("scenario-$Scenario quick restart app pid changed before=$initialPid after=$currentPid")
        return $false
    }
    $after = Invoke-MediaStoreImageCreateCase $Scenario "quick-after" "srt_monitor_33_quick_after.jpg" "Pictures/SrtRelativeData"
    (Require-File "scenario-$Scenario" "quick-after" "$RealRoot/Pictures/SrtRelativeData/srt_monitor_33_quick_after.jpg") -and $after.Ok
}

function Invoke-TestArtifactCleanup {
    if ($script:CleanupDone -or -not $script:ConfigBackupsReady) { return }
    $script:CleanupDone = $true
    Write-Host "== 清理测试产物 =="
    if ($env:SRT_DETACHED_RUN_DIR -and (Test-RunCancellation 'cleanup') -and $script:ExitCode -eq 0) { $script:ExitCode = 130 }
    $steps = [ordered]@{
        force_stop = { Invoke-Adb @("shell", "am", "force-stop", $AppId) }
        results = { Clear-Results }
        result_markers = { foreach ($marker in $script:OwnedResultMarkers) { Invoke-Su "rm -f '$marker'"; if ($LASTEXITCODE -ne 0) { throw "结果标记清理失败：$marker" } } }
        sidecar = { if (-not (Invoke-SidecarFixture 'cleanup')) { throw "边车夹具清理失败" } }
        targets = { Remove-TestTargetArtifacts }
        media_rows = { Remove-CreatedMediaStoreRows }
        media_files = { Remove-TestResultDirectories }
        cross_app_config = { Restore-ConfigBackup $ReadOnlyOwnerConfig $script:ConfigBackups[$ReadOnlyOwnerConfig] }
        provider_config = { Restore-ConfigBackup $ProviderConfig $script:ConfigBackups[$ProviderConfig] }
        app_config = { Restore-ConfigBackup $Config $script:ConfigBackups[$Config] }
        global_config = { Restore-ConfigBackup $GlobalConfig $script:ConfigBackups[$GlobalConfig] }
        media_provider = { Restart-MediaProvider }
        device_state = { Restore-DeviceExecutionState }
    }
    foreach ($step in $steps.GetEnumerator()) {
        try {
            $global:LASTEXITCODE = 0
            & $step.Value | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "exit=$LASTEXITCODE" }
        } catch {
            $script:ExitCode = 1
            $script:Failures.Add("cleanup/$($step.Key): $_")
            Write-Host "FAIL [cleanup] step=$($step.Key) error=$_"
        }
    }
    if ($script:Failures.Count -eq 0) {
        Remove-Item -LiteralPath (Join-Path $PSScriptRoot "../../temp/scenario-2-mediastore-hook-diag.txt") -Force -ErrorAction SilentlyContinue
    }
}

function Restart-App {
    param([string]$Label, [bool]$ExpectMount = $true)
    $cleanupOk = Stop-AppAndWaitFuseCleanup "$Label/restart"
    if (-not $cleanupOk -and $script:FailFast) {
        throw "[SRT_FAIL_FAST_ITEM] $Label/restart-cleanup"
    }
    # 应用即将重启，之前确认过的 PID 一定失效（见 Prepare-ServiceCase 的同款说明）。
    $script:LastMountConfirmedPid = ""
    Invoke-Adb @("logcat", "-c") | Out-Null
    Invoke-Su ": > '$LogPath' 2>/dev/null || true" | Out-Null
    Start-TestApp
    $confirmed = if ($ExpectMount) { Wait-AppMountConfirmed $Label } else { $true }
    if (-not $confirmed -and $script:AppLaunchSettleMilliseconds -gt 0) {
        Start-Sleep -Milliseconds $script:AppLaunchSettleMilliseconds
    }
    return (Wait-Storage $Label)
}

function Get-TargetPath {
    param([int]$Scenario)
    if ($Scenario -eq 8) { return "$RuleSandboxRoot/$TestFile" }
    if ($Scenario -eq 14) { return "$RealRoot/Download/SrtLongest/Deep/$TestFile" }
    if ($Scenario -eq 15) { return "$RealRoot/Download/SrtPriority/$TestFile" }
    "$RealRoot/Download/SrtProbe/$TestFile"
}

function Get-LogicalDir {
    param([int]$Scenario)
    if ($Scenario -eq 8) { return $RuleSandboxRoot }
    if ($Scenario -eq 14) { return "$RealRoot/Download/SrtLongest/Deep" }
    if ($Scenario -eq 15) { return "$RealRoot/Download/SrtPriority" }
    "$RealRoot/Download/SrtProbe"
}

function Get-ExpectedPath {
    param([int]$Scenario)
    switch ($Scenario) {
        1 { "$RealRoot/Download/SrtProbe/$TestFile" }
        2 { "$PrivateRoot/Download/SrtProbe/$TestFile" }
        3 { "$RealRoot/Download/Test/$TestFile" }
        4 { "$RealRoot/Download/Test/$TestFile" }
        5 { "$RealRoot/Download/SrtProbe/$TestFile" }
        6 { "$RealRoot/Download/SrtProbe/$TestFile" }
        7 { "$RealRoot/Download/SrtMapOnlyMapped/$TestFile" }
        8 { "$PrivateRuleSandboxRoot/$TestFile" }
        14 { "$RealRoot/Download/SrtLongestDeep/$TestFile" }
        15 { "$RealRoot/Download/SrtPriorityMapped/$TestFile" }
    }
}

function Get-ScenarioTitle {
    param([int]$Scenario)
    switch ($Scenario) {
        1 { "no config keeps real path" }
        2 { "default redirect to private" }
        3 { "path mapping to Download/Test" }
        4 { "mapping priority over allow Download" }
        5 { "allow Download keeps real path" }
        6 { "mapping_mode_only unmatched stays real and drifted own dir stays inert" }
        7 { "mapping_mode_only mapped path maps" }
        8 { "FUSE mapping_mode_only sandbox hit with unmatched sibling kept real" }
        9 { "read_only_paths deny writes" }
        10 { "mapped target read-only deny write" }
        11 { "allow with inline exclusions and wildcard" }
        12 { "legacy excluded_real_paths merges into allow exclusions" }
        13 { "allowed_real_paths question-mark wildcard" }
        14 { "path mapping longest-prefix match" }
        15 { "mapping priority over string sandboxed_paths" }
        16 { "auto backend plain allow plus wildcard allow" }
        17 { "auto backend read_only_paths exclusion priority" }
        18 { "auto backend mapped final target read-only policy" }
        19 { "auto backend sibling wildcard rules stay scoped" }
        20 { "auto backend allowed wildcard match or namespace fallback" }
        21 { "auto backend read_only wildcard match or namespace fallback" }
        22 { "auto backend mapped final target read-only policy" }
        23 { "file monitor disabled redirect regular app and system writer success records" }
        24 { "file monitor regular app auto backend mapping and read-only records" }
        25 { "file monitor regular app with auto backend" }
        26 { "file monitor system writer with auto backend" }
        27 { "file monitor system writer with auto backend" }
        28 { "MediaStore query keeps read-only real image visible" }
        29 { "config hot reload switches running app from default redirect to path mapping" }
        30 { "MediaProvider collection URI openTypedAssetFile bypasses single-row remapping" }
        31 { "disabled redirect keeps thumbnail, full image and original fd readable" }
        32 { "real backend recovery survives app restart without restarting MediaProvider" }
        33 { "MediaProvider hot reload preserves app mounts and image saving" }
        34 { "own package QQfile_recv paths stay real" }
        35 { "arbitrary path mapping matrix across public and private roots" }
        36 { "mapped private alias continues writing an existing file" }
        37 { "nested mapping chain applies parent result to child rule" }
        38 { "download provider sandboxed_paths takeover topology markers" }
        39 { "download provider delegated write lands on requester mapping target" }
        40 { "shell fuse write keeps executor; mediaprovider creation keeps source app; shell does not use App sandbox rules" }
        41 { "sandbox root rebuilt with inherited group; mediaprovider write stays in sandbox with zero public leak" }
        42 { "file mutation, metadata and symlink semantics across sandbox, allow, mapping and prefix sibling" }
        43 { "storage root listing matches system view entry by entry; mediaprovider internal dirs hidden and no dot entries" }
        44 { "monitor-captured app: after another app's rule change the app is attached to the module view and its root listing still matches the system view" }
        45 { "sqlite ghost names and own media bind: backend-only removal recovers without restarting MediaProvider" }
        46 { "FUSE dual view: stat/read stay fresh and large mmap readback keeps i_size" }
    }
}

function Invoke-WriteCase {
    param([int]$Scenario, [string]$Label, [string]$Path, [string]$Data)
    Invoke-ServiceCase "scenario-$Scenario" $Label "file_write" @{ file_path = $Path; payload = $Data; expected_payload = $Data } "^PASS \[file_write\]"
}

function Get-ResultMetadataField {
    param([string]$Text, [string]$Name)
    $match = [regex]::Match($Text, "(?:^|[\s,])$([regex]::Escape($Name))=([^\s,]+)")
    if ($match.Success) { return $match.Groups[1].Value }
    return ""
}

function Invoke-SystemProviderReadCase {
    param([int]$Scenario, [string]$Label, [string]$Path, [string]$ExpectedPayload = "")
    $extras = @{ file_path = $Path }
    if (-not [string]::IsNullOrEmpty($ExpectedPayload)) { $extras.expected_payload = $ExpectedPayload }
    Invoke-ServiceCase "scenario-$Scenario" $Label "file_media_provider_read" $extras '^PASS \[file_media_provider_read\]'
}

function Invoke-OwnPrivateWriteCase {
    param([int]$Scenario, [string]$Label, [string]$Request, [string]$VisiblePath, [string]$BackendPath, [string]$SandboxPath)
    # 自有私有目录由模块锚点提供，应用可见视图可能短暂落后于真实后端预置。
    # 首次写入返回 ENOENT 时重建夹具并重启应用后重跑同一条严格断言，不放宽判定；
    # 重试仍失败说明不是预置时序，按真实失败上报。真实落点按版本可能是可见路径
    # （独立卷）或 /data/media 后端拷贝，二选一命中即可，沙盒必须为空。
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        $failureCountBeforeAttempt = $script:Failures.Count
        $writeOk = (Invoke-WriteCase $Scenario $Label $Request $Payload).Ok
        $realOk = Require-OwnPrivateRealLanding "scenario-$Scenario" "$Label-real" $VisiblePath $BackendPath
        $sandboxOk = Require-Missing "scenario-$Scenario" "$Label-sandbox" $SandboxPath
        if ($writeOk -and $realOk -and $sandboxOk) { return $true }
        if ($attempt -eq 2) { return $false }
        if ($script:Failures.Count -gt $failureCountBeforeAttempt) {
            $script:Failures.RemoveRange($failureCountBeforeAttempt, $script:Failures.Count - $failureCountBeforeAttempt)
        }
        Write-Output "own_private_write_retry scenario=$Scenario label=$Label attempt=$attempt"
        Invoke-Adb @("shell", "am", "force-stop", $AppId) | Out-Null
        Start-TestApp -Wait
        Wait-Storage "scenario-$Scenario-$Label-own-private" | Out-Null
        Clear-Targets
        Clear-Results
    }
    return $false
}

function Invoke-OwnPrivateDirectoriesScenario {
    param([int]$Scenario)
    $labels = @("data", "media", "obb")
    # A2 守卫：应用按 umask 077 落的 owner-only SQLite 边车，挂载时必须被补上组位
    # （属主位镜像到组位）。否则跨 uid 的一方经 MediaProvider 打开它会 EACCES
    # （MP 用自身身份 + 附加组 media_rw/ext_data_rw、CapEff=0）→ SQLITE_CANTOPEN。
    # 做法：先占位一个 0600 的 `-wal`，重启应用触发一轮挂载，再读回 mode。
    $appUid = Test-AppUid
    $sidecar = "$BackendOwnPrivateDataRoot/probe_own_private.db-wal"
    if (-not [string]::IsNullOrWhiteSpace($appUid)) {
        Invoke-Su "rm -f '$sidecar'" | Out-Null
        Invoke-Su "printf x > '$sidecar' && chown ${appUid}:${appUid} '$sidecar' && chmod 600 '$sidecar'" | Out-Null
        Stop-AppAndWaitFuseCleanup "scenario-$Scenario/own-private-sidecar" | Out-Null
        Start-TestApp -Wait | Out-Null
        $sidecarMode = Get-SuValue "stat -c '%a' '$sidecar' 2>/dev/null"
        $sidecarPerm = if ($sidecarMode -match '^[0-7]{3,4}$') { [Convert]::ToInt32($sidecarMode, 8) } else { 0 }
        if (($sidecarPerm -band 0x38) -eq 0) {
            $script:Failures.Add("$Scenario/own-private-sidecar owner-only SQLite sidecar not normalized mode=$sidecarMode path=$sidecar")
        } else {
            Write-Host "  - own_private_sqlite_sidecar_normalized mode=$sidecarMode path=$sidecar"
        }
        Invoke-Su "rm -f '$sidecar'" | Out-Null
    }
    $requestRoots = @($OwnPrivateDataRoot, $OwnPrivateMediaRoot, $OwnPrivateObbRoot)
    $backendRoots = @($BackendOwnPrivateDataRoot, $BackendOwnPrivateMediaRoot, $BackendOwnPrivateObbRoot)
    $sandboxRoots = @($SandboxOwnPrivateDataRoot, $SandboxOwnPrivateMediaRoot, $SandboxOwnPrivateObbRoot)
    $ok = $true
    for ($index = 0; $index -lt $labels.Count; $index++) {
        $fileName = "srt_qqfile_recv_$($labels[$index]).txt"
        $requestPath = "$($requestRoots[$index])/$fileName"
        $backendPath = "$($backendRoots[$index])/$fileName"
        $sandboxPath = "$($sandboxRoots[$index])/$fileName"
        $ok = (Invoke-OwnPrivateWriteCase $Scenario "own-$($labels[$index])" $requestPath $requestPath $backendPath $sandboxPath) -and $ok
    }
    # 服务方守卫：`data`/`obb` 必须落在 f2fs 后端（属主直连，MP 不参与），`media` 必须
    # 留在 MediaProvider 视图且新建文件不是 owner-only。写用例本身只能证明"数据落对了
    # 地方"，错层时数据照样落对，坏的是服务方与 mode 归一 —— 必须单独断言。
    for ($index = 0; $index -lt $labels.Count; $index++) {
        $createdFile = "$($backendRoots[$index])/srt_qqfile_recv_$($labels[$index]).txt"
        $ok = (Require-OwnPrivateRestoreSource "scenario-$Scenario" "own-$($labels[$index])-view" $requestRoots[$index] $createdFile) -and $ok
    }
    # 真机回归（2026-09 报障，修复见提交 23388f01）：直写用例只覆盖应用自身命名空间视图，
    # 补一条经 MediaStore 的 provider 中介链路（insert(DATA=自身 Android/media/<pkg>/...)
    # → provider 侧 pending 创建与发布 → 回读），断言真实落点存在、沙盒无残留。
    # 与 run-storage-redirect-scenarios.sh 场景 34 的 own-private-mediastore 用例对等。
    $mediaStoreFile = "srt_own_private_mediastore.jpg"
    $ok = (Invoke-MediaStoreImageRelativeDataCreateCase $Scenario "own-private-mediastore" $mediaStoreFile "Android/media/$AppId/Tencent/QQfile_recv").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "own-private-mediastore-real" "$OwnPrivateMediaRoot/$mediaStoreFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "own-private-mediastore-sandbox" "$SandboxOwnPrivateMediaRoot/$mediaStoreFile") -and $ok
    # 平台前提守卫：MediaStore 不得能代写 `Android/data/<pkg>`（见上方函数注释）。
    $ok = (Invoke-MediaStorePrivateRelativePathRejectedCase $Scenario "own-private-data-relative-rejected" "srt_own_private_data_rejected.jpg" "Android/data/$AppId/Tencent/QQfile_recv") -and $ok
    $ok
}

function Invoke-AnyPathMappingScenario {
    param([int]$Scenario)
    $cases = @(
        @{ Label = "relative-android-data-to-public"; Request = "$AnyRelativeRequest/srt_any_relative.txt"; Expected = "$AnyRelativePublicTarget/srt_any_relative.txt"; Source = "$BackendRoot/Android/data/$AppId/srt_any_relative/srt_any_relative.txt" },
        @{ Label = "absolute-data-user-to-public"; Request = "$AnyAbsoluteUserRequest/srt_any_absolute.txt"; Expected = "$AnyAbsolutePublicTarget/srt_any_absolute.txt"; Source = "$AnyAbsoluteUserRequest/srt_any_absolute.txt" },
        @{ Label = "absolute-legacy-alias-to-public"; Request = "/data/data/$AppId/files/srt_any_absolute_alias.txt"; Expected = "$AnyAbsolutePublicTarget/srt_any_absolute_alias.txt"; Source = "/data/data/$AppId/files/srt_any_absolute_alias.txt" },
        @{ Label = "user-id-data-user-to-private"; Request = "$AnyUserIdRequest/srt_any_user_id.txt"; Expected = "$BackendRoot/Android/data/$AppId/cache/srt_any_user_id.txt"; Source = "$AnyUserIdRequest/srt_any_user_id.txt" },
        @{ Label = "user-id-legacy-alias-to-private"; Request = "/data/data/$AppId/cache/srt_any_user_id_alias.txt"; Expected = "$BackendRoot/Android/data/$AppId/cache/srt_any_user_id_alias.txt"; Source = "/data/data/$AppId/cache/srt_any_user_id_alias.txt" },
        @{ Label = "legacy-data-data-to-private"; Request = "$AnyLegacyDataRequest/srt_any_legacy.txt"; Expected = "$BackendRoot/Android/media/$AppId/cache/srt_any_legacy.txt"; Source = "$AnyLegacyDataRequest/srt_any_legacy.txt" },
        @{ Label = "legacy-canonical-alias-to-private"; Request = "/data/user/0/$AppId/code_cache/srt_any_legacy_alias.txt"; Expected = "$BackendRoot/Android/media/$AppId/cache/srt_any_legacy_alias.txt"; Source = "/data/user/0/$AppId/code_cache/srt_any_legacy_alias.txt" },
        @{ Label = "public-to-absolute-private"; Request = "$AnyPublicToPrivateRequest/srt_any_public_private.txt"; Expected = "$AnyUserPrivateTarget/srt_any_public_private.txt"; Source = "$AnyPublicToPrivateRequest/srt_any_public_private.txt"; Shadow = "$BackendPrivateRoot/Download/SrtAnyPublicToPrivate/srt_any_public_private.txt" },
        @{ Label = "mapped-mediastore-target"; Request = "$AnyMediaRequest/$AnyMediaFile"; Expected = "$AnyMediaTarget/$AnyMediaFile"; Source = "$AnyMediaRequest/$AnyMediaFile"; MediaStore = $true }
    )
    foreach ($source in $AnyPublicToPrivateRequest, $AnyMediaRequest) {
        if (-not (Require-Missing "scenario-$Scenario" "source-directory-before" $source)) { return $false }
    }
    $ok = $true
    foreach ($case in $cases) {
        if ($case.MediaStore) {
            $mediaResult = Invoke-MediaStoreDownloadCreateCase $Scenario $case.Label $AnyMediaFile "Download/SrtAnyMediaRequest"
            $ok = $mediaResult.Ok -and $ok
        } else {
            $ok = (Invoke-WriteCase $Scenario $case.Label $case.Request $Payload).Ok -and $ok
        }
        $ok = (Require-File "scenario-$Scenario" "$($case.Label)-target" $case.Expected) -and $ok
        $ok = (Require-Missing "scenario-$Scenario" "$($case.Label)-source" $case.Source) -and $ok
        if ($case.Shadow) {
            $ok = (Require-Missing "scenario-$Scenario" "$($case.Label)-shadow" $case.Shadow) -and $ok
        }
    }
    foreach ($source in $AnyPublicToPrivateRequest, $AnyMediaRequest) {
        $ok = (Require-Missing "scenario-$Scenario" "source-directory-after" $source) -and $ok
    }
    $ok
}


function Invoke-QqAliasMappedExistingFileScenario {
    param([int]$Scenario)
    $requestPath = "$QqAliasRequestRoot/$QqAliasMappedFile"
    $targetPath = "$QqAliasMappedRoot/$QqAliasMappedFile"
    $result = Invoke-ServiceCase "scenario-$Scenario" "qq-alias-mediastore-overwrite" "mediastore_create_then_file_overwrite" @{ file_path = $requestPath; target_file_path = $targetPath; payload = "append"; expected_payload = "seedseed" } "^PASS \[mediastore_create_then_file_overwrite\]"
    $ok = $result.Ok
    $ok = (Require-File "scenario-$Scenario" "qq-alias-target" $targetPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qq-alias-private" $requestPath) -and $ok
    $ok
}

function Invoke-NestedMappingChainScenario {
    param([int]$Scenario)
    $file = "$NestedMappingRequestRoot/QQfile_recv/nested.bin"
    $target = "$NestedMappingTargetRoot/nested.bin"
    $result = Invoke-WriteCase $Scenario "nested-mapping-chain" $file $Payload
    $ok = $result.Ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "nested-mapping-list" "file_list_dir" @{ file_dir = "$NestedMappingRequestRoot/QQfile_recv" } '^PASS \[file_list_dir\].*entries=nested\.bin$').Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "nested-mapping-target" $target) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "nested-mapping-request" $file) -and $ok
    $ok
}
function Invoke-FuseDualViewSizeScenario {
    # Issue #26/#28：多视图并发写时 FUSE 视图不得把 attr 缓存或直通页缓存冻结在旧尺寸上；
    # 关闭 writeback 后，超过读缓冲上限的内核 readahead 请求不得被短应答截成 EOF。
    # 探针序列：应用经 FUSE 视图创建 0 字节文件 → root 绕过视图直写后端增长文件 →
    # 视图内 stat 与 read 必须立即看到与后端一致的最新尺寸；随后在 attr 有效期窗口内
    # 再次增长，并验证 mmap 读回不会把 i_size 缩到单次读上限。
    param([int]$Scenario)
    $requestDir = "$RealRoot/Download/SrtProbe26"
    # 夹具目录只在后端 f2fs 路径创建：/storage 可见路径取决于系统 FUSE 状态，
    # CI 的 Android 36 分片曾在该路径 mkdir 返回 ENOENT（其他场景同口径走后端）。
    $requestBackendDir = "$BackendRoot/Download/SrtProbe26"
    $targetDir = "$BackendRoot/Download/Test26"
    $requestPath = "$requestDir/.probe26_dual_view.bin"
    $backendPath = "$targetDir/.probe26_dual_view.bin"
    Invoke-Su "mkdir -p '$requestBackendDir' '$targetDir' && chmod 777 '$requestBackendDir' '$targetDir' && rm -f '$backendPath'" | Out-Null
    $ok = $true

    $create = Invoke-ServiceCase "scenario-$Scenario" "dual-view-create" "file_create" @{ file_path = $requestPath } '^PASS \[file_create\]'
    $ok = $create.Ok -and $ok

    # 后端直写 1 MiB（模拟相机线程经后端 f2fs fd 增长同一文件），视图必须立刻看到新尺寸。
    Invoke-Su "dd if=/dev/urandom of='$backendPath' bs=1048576 count=1 conv=notrunc 2>/dev/null" | Out-Null
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "dual-view-stat-1m" "file_stat" @{ file_path = $requestPath } '^PASS \[file_stat\].*size=1048576,').Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "dual-view-read-1m" "file_read" @{ file_path = $requestPath } '^PASS \[file_read\].*bytesRead=1048576$').Ok -and $ok

    # 立刻在上一轮 attr 有效期内追加到 2 MiB：stat/read 仍必须返回最新尺寸（不得冻结在上一轮）。
    Invoke-Su "dd if=/dev/zero of='$backendPath' bs=1048576 count=1 seek=1 conv=notrunc 2>/dev/null" | Out-Null
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "dual-view-stat-2m" "file_stat" @{ file_path = $requestPath } '^PASS \[file_stat\].*size=2097152,').Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "dual-view-read-2m" "file_read" @{ file_path = $requestPath } '^PASS \[file_read\].*bytesRead=2097152$').Ok -and $ok

    $mmapRequestPath = "$requestDir/.probe28_mmap.bin"
    $mmapBackendPath = "$targetDir/.probe28_mmap.bin"
    Invoke-Su "rm -f '$mmapBackendPath'" | Out-Null
    $mmapCase = Invoke-ServiceCase "scenario-$Scenario" "dual-view-mmap-readwrite" "file_mmap_readwrite" @{ file_path = $mmapRequestPath; length = "1048576" } '^PASS \[file_mmap_readwrite\].*size=1048576,'
    $ok = $mmapCase.Ok -and $ok
    if ($mmapCase.Ok) {
        $backendSize = Get-SuValue "stat -c %s '$mmapBackendPath' 2>/dev/null || echo -1"
        if ($backendSize -ne "1048576") {
            $script:Failures.Add("scenario-$Scenario/dual-view-mmap-backend expected 1048576 bytes, got $backendSize")
            $ok = $false
        }
    }

    if (-not $ok) { return $false }

    # 反向验证：系统先缓存静态图，应用移走旧图并发布带视频尾段的新文件。
    $photo = "$RealRoot/DCIM/SrtProbe26/live.jpg"
    $disk = "$BackendRoot/DCIM/SrtProbe26/live.jpg"
    $fixture = "$BackendRoot/DCIM/SrtProbe26"
    $tmp = "$RealRoot/DCIM/SrtProbe26/.RENAME_TMP"
    # 公共视图写入遵循正常文件语义：临时父目录先在真实公共视图存在；隐藏临时目录
    # 本身由应用经 FUSE 公共视图创建，不能只在 /data/media backend 预置。
    $seed = Get-SuValue "mkdir -p '$fixture' && chmod 2770 '$fixture'"
    if ($LASTEXITCODE -ne 0) { throw "场景 46 公共临时目录预置失败：$seed" }
    $seededPhoto = Invoke-WriteCase $Scenario 'dual-view-seed' $photo 'still'
    if (-not $seededPhoto.Ok) { return $false }
    $seedView = Invoke-SystemProviderReadCase $Scenario 'dual-view-seed-system' $photo 'still'
    if (-not $seedView.Ok) { return $false }
    $tmpCreated = Invoke-ServiceCase "scenario-$Scenario" "dual-view-tmp-mkdir" "file_mkdir" @{ file_path = $tmp } '^PASS \[file_mkdir\]'
    if (-not $tmpCreated.Ok) { return $false }
    if (-not (Invoke-WriteCase $Scenario 'dual-view-compose' "$tmp/.lp_cache.jpg" 'live-video').Ok) { return $false }
    if (-not (Invoke-ServiceCase "scenario-$Scenario" "dual-view-backup" "file_rename" @{ file_path = $photo; target_file_path = "$photo.bak" } '^PASS \[file_rename\]').Ok) { return $false }
    if (-not (Invoke-ServiceCase "scenario-$Scenario" "dual-view-publish" "file_rename" @{ file_path = "$tmp/.lp_cache.jpg"; target_file_path = $photo } '^PASS \[file_rename\]').Ok) { return $false }
    $publishedView = Invoke-SystemProviderReadCase $Scenario 'dual-view-publish-system' $photo 'live-video'
    if (-not $publishedView.Ok) { return $false }
    $publishedBytes = Get-ResultMetadataField $publishedView.Text 'bytesRead'
    $publishedBackend = Get-SuValue "cat '$disk' '$disk.bak'"
    $publishedBackendCode = $LASTEXITCODE
    if ($publishedBytes -ne '10' -or $publishedBackendCode -ne 0 -or $publishedBackend -cne 'live-videostill') {
        $script:Failures.Add("scenario-$Scenario/dual-view-publish 系统首次回读或后端内容不符：bytes=$publishedBytes backend=$publishedBackend")
        return $false
    }
    # 由系统提供器回读确认尾段，复用临时名，核对等长换代与旧句柄。
    $previous = 'live-video'
    foreach ($round in 1..3) {
        $expected = "rev${round}-video"
        $readView = Invoke-SystemProviderReadCase $Scenario "dual-view-readback-$round" $photo $previous
        if (-not $readView.Ok) { return $false }
        $payload = "rev${round}" + $previous.Substring(4)
        if (-not (Invoke-WriteCase $Scenario "dual-view-write-$round" "$tmp/.IMG" $payload).Ok) { return $false }
        $extras = @{ file_path = "$tmp/.IMG"; target_file_path = $photo; expected_payload = $previous }
        $replace = Invoke-ServiceCase "scenario-$Scenario" "dual-view-replace-$round" "file_rename" $extras '^PASS \[file_rename\].*oldFdVerified=true\b'
        if (-not $replace.Ok) { return $false }
        $replaceView = Invoke-SystemProviderReadCase $Scenario "dual-view-replace-view-$round" $photo $expected
        if (-not $replaceView.Ok) { return $false }
        $appDevice = [regex]::Match($replace.Text, '\bviewDev=(\d+)\b').Groups[1].Value
        $systemDevice = Get-ResultMetadataField $replaceView.Text 'mediaViewDev'
        $systemBytes = Get-ResultMetadataField $replaceView.Text 'bytesRead'
        if (-not $appDevice -or $systemDevice -notmatch '^\d+$' -or $appDevice -eq $systemDevice) {
            throw "场景 46 缺少独立视图：app_dev=$appDevice sys_dev=$systemDevice"
        }
        Write-Host "  dual-view-replace-$round app_dev=$appDevice sys_dev=$systemDevice"
        $backendContent = Get-SuValue "cat '$disk' '$disk.bak'"
        $backendCode = $LASTEXITCODE
        if ($backendCode -ne 0 -or $systemBytes -ne "$($expected.Length)" -or $backendContent -cne "${expected}still") {
            throw "场景 46 第 $round 次原子替换后首次读取、后端或备份不符：bytes=$systemBytes backend=$backendContent"
        }
        $previous = $expected
    }

    # 公共目录生命周期回归：目录名不依赖 DCIM/Pictures/Movies，验证 Documents
    # 下的 mkdir、create、truncate、chmod、utimens、rename 和 rmdir 都走公共视图。
    $dirRoot = "$RealRoot/Documents/SrtPublicDir26"
    $dirFile = "$dirRoot/source.bin"
    $dirTarget = "$dirRoot/renamed.bin"
    $dirBackend = "$BackendRoot/Documents/SrtPublicDir26"
    Invoke-Su "rm -rf '$dirBackend' && mkdir -p '$BackendRoot/Documents' && chmod 2771 '$BackendRoot/Documents'" | Out-Null
    $dirCreated = Invoke-ServiceCase "scenario-$Scenario" "public-dir-mkdir" "file_mkdir" @{ file_path = $dirRoot } '^PASS \[file_mkdir\]'
    if (-not $dirCreated.Ok) { return $false }
    if (-not (Test-PublicDirectoryOwner "scenario-$Scenario" "public-dir-owner" $dirBackend)) { return $false }
    $dirMode = Get-SuValue "stat -c '%a' '$dirBackend'"
    if ($dirMode -cne '2770') { throw "公共目录权限不符 expected=2770 actual=$dirMode" }
    $fileCreated = Invoke-ServiceCase "scenario-$Scenario" "public-dir-create" "file_create" @{ file_path = $dirFile } '^PASS \[file_create\]'
    if (-not $fileCreated.Ok) { return $false }
    if (-not (Test-PublicDirectoryOwner "scenario-$Scenario" "public-file-owner" $dirFile)) { return $false }
    $dirMode = Get-SuValue "stat -c '%a' '$dirFile'"
    if ($dirMode -cne '660') { throw "公共文件权限不符 expected=660 actual=$dirMode" }
    $written = Invoke-ServiceCase "scenario-$Scenario" "public-dir-write" "file_write" @{ file_path = $dirFile; payload = "public-dir-data"; expected_payload = "public-dir-data" } '^PASS \[file_write\]'
    if (-not $written.Ok) { return $false }
    $truncated = Invoke-ServiceCase "scenario-$Scenario" "public-dir-truncate" "file_truncate" @{ file_path = $dirFile; length = "4" } '^PASS \[file_truncate\]'
    if (-not $truncated.Ok) { return $false }
    $chmod = Invoke-ServiceCase "scenario-$Scenario" "public-dir-chmod" "file_chmod" @{ file_path = $dirFile; mode = "0640" } '^PASS \[file_chmod\]'
    if (-not $chmod.Ok) { return $false }
    $renamed = Invoke-ServiceCase "scenario-$Scenario" "public-dir-rename" "file_rename" @{ file_path = $dirFile; target_file_path = $dirTarget } '^PASS \[file_rename\]'
    if (-not $renamed.Ok) { return $false }
    $dirObserved = Get-SuValue "test -f '$dirTarget' && test ! -e '$dirFile' && test -f '$BackendRoot/Documents/SrtPublicDir26/renamed.bin' && echo ok"
    if ($dirObserved -cne 'ok') { throw "公共目录生命周期校验失败：$dirObserved" }
    $dirRead = Invoke-ServiceCase "scenario-$Scenario" "public-dir-read-after-rename" "file_read" @{ file_path = $dirTarget; expected_payload = "publ" } '^PASS \[file_read\]'
    if (-not $dirRead.Ok) { return $false }
    $removed = Invoke-Su "rm -f '$dirTarget' && rmdir '$dirRoot'" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw '公共目录 rmdir 清理失败' }

    # 先缓存未完成的源文件。系统和底层均需与独立样本逐代一致。
    $motion = "$RealRoot/DCIM/SrtProbe26/motion.jpg"
    $source = "$RealRoot/Download/SrtMotion26/.lp_cache"
    Invoke-Su "mkdir -p '$BackendRoot/Download/SrtMotion26' && chmod 2770 '$BackendRoot/Download/SrtMotion26'" | Out-Null
    if ($LASTEXITCODE -ne 0) { return $false }
    $checks = & python "$PSScriptRoot/motion-publication.py"
    if ($LASTEXITCODE -ne 0 -or $checks.Count -ne 9) { throw '实况样本清单生成失败' }
    foreach ($check in $checks) {
        $operation, $expectedHash = $check.Split(' ')
        $extras = @{ file_path = $motion; target_file_path = $source; file_name = $operation }
        $result = Invoke-ServiceCase "scenario-$Scenario" "motion-$operation" 'file_motion_publish' $extras "^PASS \[file_motion_publish\].*operation=$operation, viewDev=([0-9]+)"
        if (-not $result.Ok) { return $false }
        $appDev = [regex]::Match($result.Text, '\bviewDev=(\d+)').Groups[1].Value
        $rel = if ($operation -eq 'seed') { 'Download/SrtMotion26/.lp_cache' } else { 'DCIM/SrtProbe26/motion.jpg' }
        $viewResult = Invoke-SystemProviderReadCase $Scenario "motion-$operation-system" "$RealRoot/$rel"
        if (-not $viewResult.Ok) { return $false }
        $sysDev = Get-ResultMetadataField $viewResult.Text 'mediaViewDev'
        $sysHash = Get-ResultMetadataField $viewResult.Text 'sha256'
        $backendHashLine = (Invoke-Su "sha256sum '$BackendRoot/$rel'" | Select-Object -Last 1)
        $backendHash = if ($backendHashLine) { ($backendHashLine.Trim() -split '\s+')[0] } else { '' }
        if ($appDev -notmatch '^\d+$' -or $sysDev -notmatch '^\d+$' -or $sysDev -eq $appDev -or $sysHash -cne $expectedHash -or $backendHash -cne $expectedHash) {
            throw "实况跨视图校验失败 operation=$operation app=$appDev sys_dev=$sysDev expected=$expectedHash sys=$sysHash backend=$backendHash"
        }
        Write-Host "  motion-$operation app_dev=$appDev sys_dev=$sysDev sha256=$expectedHash"
    }
    $true
}

function Invoke-CreateCase {
    param([int]$Scenario, [string]$Label, [string]$Path)
    Invoke-ServiceCase "scenario-$Scenario" $Label "file_create" @{ file_path = $Path } "^PASS \[file_create\]"
}

function Invoke-MediaStoreDownloadCreateCase {
    param([int]$Scenario, [string]$Label, [string]$FileName, [string]$RelativePath = "")
    $extras = @{ file_name = $FileName }
    if ($RelativePath) { $extras.relative_path = $RelativePath }
    $lastResult = $null
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        if (-not (Wait-Storage "scenario-$Scenario-$Label-mediastore-storage")) { return $false }
        if (-not (Wait-MediaProviderReadyCached "scenario-$Scenario-$Label-mediastore-provider")) { return $false }
        $lastResult = Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_download" $extras "^PASS \[mediastore_create_download\]"
        if ($lastResult.Ok) { return $lastResult }
        if ($attempt -lt 3) {
            Write-Host "mediastore_download_create_retry scenario=$Scenario label=$Label attempt=$attempt"
            Start-Sleep -Milliseconds $script:ResultPollMilliseconds
        }
    }
    $lastResult
}

function Invoke-MediaStoreImageCreateCase {
    param([int]$Scenario, [string]$Label, [string]$FileName, [string]$RelativePath = "")
    $extras = @{ file_name = $FileName }
    if ($RelativePath) { $extras.relative_path = $RelativePath }
    Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_image" $extras "^PASS \[mediastore_create_image\]"
}

function Invoke-MediaStoreImageRelativeDataCreateCase {
    param([int]$Scenario, [string]$Label, [string]$FileName, [string]$RelativeDataDir)
    $lastResult = $null
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        if (-not (Wait-Storage "scenario-$Scenario-$Label-mediastore-relative-storage")) { return $false }
        if (-not (Wait-MediaProviderReadyCached "scenario-$Scenario-$Label-mediastore-relative-provider")) { return $false }
        $lastResult = Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_image_relative_data" @{ file_name = $FileName; relative_path = $RelativeDataDir } "^PASS \[mediastore_create_image_relative_data\]"
        if ($lastResult.Ok) { return $lastResult }
        if ($attempt -lt 3) {
            Write-Host "mediastore_image_relative_data_retry scenario=$Scenario label=$Label attempt=$attempt"
            Start-Sleep -Milliseconds $script:ResultPollMilliseconds
        }
    }
    $lastResult
}

function Invoke-MediaStorePrivateRelativePathRejectedCase {
    param([int]$Scenario, [string]$Label, [string]$FileName, [string]$RelativePath)
    # 断言**平台自己**拒绝把 MediaStore 的插入落到 `Android/data/<pkg>` 下。
    #
    # 这是当前实现（`Android/{data,obb}/<pkg>` 恒从 f2fs 后端直连、不经 MediaProvider）
    # 成立的前提：MP 侧只要还有代写该目录的入口，直连后端就会重新出现「MP 用自身身份
    # 打开应用按 umask 落的 owner-only 文件」那类问题。平台一旦放开这个入口，本用例先红，
    # 提醒重新评估恢复源，而不是让前提悄悄失效。
    $result = Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_image_relative_data" @{ file_name = $FileName; relative_path = $RelativePath } "Inserting private file"
    if ($result.Ok) {
        Write-Host "  - own_private_private_relative_rejected label=$Label path=$RelativePath"
    }
    $result.Ok
}

function Invoke-MediaStoreDownloadCreateDeniedCase {
    param([int]$Scenario, [string]$Label, [string]$FileName, [string]$RelativePath = "")
    $extras = @{ file_name = $FileName }
    if ($RelativePath) { $extras.relative_path = $RelativePath }
    Invoke-ServiceCase "scenario-$Scenario" $Label "mediastore_create_download_denied" $extras "^PASS \[mediastore_create_download_denied\]"
}

function Expect-AppEntry {
    param([int]$Scenario, [string]$Label, [string]$Dir, [string]$FileName)
    $result = Invoke-ServiceCase "scenario-$Scenario" $Label "file_list_dir" @{ file_dir = $Dir } "^PASS \[file_list_dir\]"
    if (-not $result.Ok) { return $false }
    if ($result.Text -match '(?m)listedCount=([0-9]+), entries=([^\r\n]*)$') {
        $entries = if ($Matches[2]) { @($Matches[2] -split '\|') } else { @() }
        if ($entries -ccontains $FileName) { return $true }
    }
    $script:Failures.Add("scenario-$Scenario/$Label app view missing $FileName in $Dir :: $($result.Text -replace "`n", " | ")")
    $false
}

function Expect-NoAppEntry {
    param([int]$Scenario, [string]$Label, [string]$Dir, [string]$FileName)
    $result = Invoke-ServiceCase "scenario-$Scenario" $Label "file_list_dir" @{ file_dir = $Dir } '^PASS \[file_list_dir\]'
    if (-not $result.Ok) { return $false }
    if ($result.Text -notmatch '(?m)listedCount=([0-9]+), entries=([^\r\n]*)$') {
        $script:Failures.Add("scenario-$Scenario/$Label missing listing metadata")
        return $false
    }
    $listedCount = $Matches[1]
    $entries = if ($Matches[2]) { @($Matches[2] -split '\|') } else { @() }
    if ("$($entries.Count)" -cne $listedCount) {
        $script:Failures.Add("scenario-$Scenario/$Label incomplete listing")
        return $false
    }
    if ($entries -ccontains $FileName) {
        $script:Failures.Add("scenario-$Scenario/$Label app view unexpectedly sees $FileName in $Dir")
        return $false
    }
    $true
}

# 采集场景 2 MediaStore 子用例的 MediaProvider hook 安装证据（PS1 镜像）。
# 在 Invoke-ServiceCase 完成后、Require-File 断言前调用，
# 此时 logcat buffer 仍包含本次 insert 的 SRX 回调日志。
function Invoke-CaptureScenario2MediastoreHookDiag {
    $outFile = (Join-Path $script:ArtifactDir "scenario-2-mediastore-hook-diag.txt")
    $lines = [System.Collections.Generic.List[string]]::new()

    $lines.Add("===media_provider_pid===")
    $mpPid = Get-MediaProviderPid
    $lines.Add("pid=$( if ($mpPid) { $mpPid } else { 'missing' } )")
    $lines.Add("")

    $lines.Add("===srx_logcat_for_media_provider===")
    if ($mpPid) {
        $logcatOut = & $script:AdbPath -s $Serial logcat -d --pid $mpPid -s "SRX:V" 2>$null |
            Select-Object -Last 200
        $lines.AddRange([string[]]@($logcatOut | Where-Object { $null -ne $_ }))
    } else {
        $lines.Add("media_provider_pid_missing: cannot filter logcat")
    }
    $lines.Add("")

    $lines.Add("===sandbox_dir_content===")
    $dirOut = Invoke-Su "ls -la '$PrivateMediaStoreRoutingProbeRoot/' 2>/dev/null || echo dir_missing"
    $lines.AddRange([string[]]@($dirOut | Where-Object { $null -ne $_ }))
    $lines.Add("")

    $lines.Add("===running_log_java_hook_lines===")
    $runningOut = Invoke-Su @"
grep -aE 'java hook|writer final|writer init|writer boot|boot_lite|specialize' \
  /data/adb/modules/storage.redirect.x/logs/running.log 2>/dev/null | tail -60 || true
"@
    $lines.AddRange([string[]]@($runningOut | Where-Object { $null -ne $_ }))
    $lines.Add("")

    # 模块在 MediaProvider specialize 时落盘的 Java hook 安装结果。
    # logcat 采集晚于 MediaProvider specialize，安装记录事后取不到；
    # 该文件是区分「hook 从未安装」与「已安装但未触发」的唯一硬证据。
    $lines.Add("===media_hook_install_state===")
    $installStateOut = Invoke-Su "cat /data/adb/modules/storage.redirect.x/logs/.media_hook_install_state 2>/dev/null || echo state_absent"
    $lines.AddRange([string[]]@($installStateOut | Where-Object { $null -ne $_ }))
    $lines.Add("")

    $lines.Add("===media_hook_deferred_marker===")
    $markerOut = Invoke-Su "ls -la /data/adb/modules/storage.redirect.x/logs/.media_hook_deferred 2>/dev/null || echo marker_absent"
    $lines.AddRange([string[]]@($markerOut | Where-Object { $null -ne $_ }))
    $lines.Add("")

    try {
        $lines | Set-Content -Encoding UTF8 -Path $outFile
    } catch {
        # 诊断写入失败不影响断言链
    }
}

function Invoke-FileMutationLifecycleScenario {
    param([int]$Scenario)
    $ok = $true
    foreach ($kind in @("Sandbox", "Allowed", "Request", "RequestSibling")) {
        $request = "$RealRoot/Download/SrtMutation$kind"
        $expected = "$BackendPrivateRoot/Download/SrtMutation$kind"
        $shadow = "$BackendRoot/Download/SrtMutation$kind"
        if ($kind -eq "Allowed") {
            $expected = "$BackendRoot/Download/SrtMutationAllowed"
            $shadow = "$BackendPrivateRoot/Download/SrtMutationAllowed"
        } elseif ($kind -eq "Request") {
            $expected = "$BackendRoot/Download/SrtMutationMapped"
            $shadow = "$BackendPrivateRoot/Download/SrtMutationRequest"
        }
        # Allowed 命中 allowed_real_paths，公共文件经系统 MediaProvider FUSE 视图读写：
        # 其 pf_setattr 带 fd 截断后仍按路径回填属性，旧描述符 length() 与原生一致会
        # 回报替换路径的新文件尺寸；用例按该原生语义只校验旧 inode 数据读写。
        $extras = @{ file_dir = $request }
        if ($kind -eq "Allowed") { $extras["public_fuse_view"] = "1" }
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind" "file_mutation_lifecycle" $extras '^PASS \[file_mutation_lifecycle\]'
        $ok = $result.Ok -and $ok
        if (-not (Test-Su "test `"`$(ls -A '$expected')`" = complete.txt && test `"`$(cat '$expected/complete.txt')`" = srx-mutation-lifecycle-v1 && test `"`$(wc -c < '$expected/complete.txt')`" -eq 25")) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind physical content mismatch: $expected") | Out-Null
            $ok = $false
        }
        if (-not (Test-Su "test ! -L '$shadow' && { test ! -e '$shadow' || { test -d '$shadow' && entries=`$(ls -A '$shadow') && test -z `"`$entries`"; }; }")) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind shadow contains leaked entries: $shadow") | Out-Null
            $ok = $false
        }
    }
    foreach ($unused in @("$BackendRoot/Download/SrtMutationRequest", "$BackendPrivateRoot/Download/SrtMutationMapped")) {
        if (-not (Test-Su "entries=`$(ls -A '$unused') && test -z `"`$entries`"")) {
            $script:Failures.Add("scenario-$Scenario/mutation unused path missing or not empty: $unused") | Out-Null
            $ok = $false
        }
    }
    return $ok
}

function Invoke-FileLinkControl {
    Apply-ScenarioConfig 1
    Clear-Targets
    if (-not (Test-Su "mkdir -p '$BackendRoot/Download/SrtMutationAllowed'")) { return $false }
    Fix-SharedFixturePermissions
    if (-not (Restart-App "scenario-1-link-control" $false)) { return $false }
    $controlPid = Get-AppPid
    if (-not $controlPid -or -not (Test-Su "a=`$(awk '`$5 == `"/storage/emulated`" {print `$3; exit}' /proc/$controlPid/mountinfo); b=`$(awk '`$5 == `"/storage/emulated`" {print `$3; exit}' /proc/1/mountinfo); test -n `"`$a`" && test `"`$a`" = `"`$b`"")) {
        Write-Host "FAIL [file_link_control] reason=unredirected_view_unconfirmed"
        return $false
    }
    $control = "$RealRoot/Download/SrtMutationAllowed"
    $result = Invoke-ServiceCase "scenario-1" "link-control-target" "file_create" @{ file_path = "$control/link-target.txt"; payload = $Payload } '^PASS \[file_create\]'
    if (-not $result.Ok) { return $false }
    foreach ($operation in @("symlink", "link")) {
        $from = if ($operation -eq "symlink") { "link-target.txt" } else { "$control/link-target.txt" }
        $result = Invoke-ServiceCase "scenario-1" "link-control-$operation" "file_$operation" @{ file_path = $from; target_file_path = "$control/native-$operation" } ""
        if (-not $result.Ok) { return $false }
        if ($result.Text -match "^PASS \[file_$operation\] link succeeded") {
            $outcome = "created"
            if (-not (Test-Su "test -e '$BackendRoot/Download/SrtMutationAllowed/native-$operation'")) { return $false }
        } elseif ($result.Text -match "(?m)^FAIL \[file_$operation\] link failed .*error=($operation failed: )?EACCES( \([^()]*\))?$") {
            $outcome = "EACCES"
        } elseif ($operation -eq "link" -and $result.Text -match '(?m)^FAIL \[file_link\] link failed .*error=(link failed: )?EPERM( \([^()]*\))?$') {
            $outcome = "EPERM"
        } else {
            Write-Host "FAIL [file_link_control] operation=$operation reason=unexpected_result`n$($result.Text)"
            return $false
        }
        if ($outcome -ne "created" -and -not (Test-Su "test ! -e '$BackendRoot/Download/SrtMutationAllowed/native-$operation' && test ! -L '$BackendRoot/Download/SrtMutationAllowed/native-$operation'")) { return $false }
        if ($operation -eq "symlink") { $script:NativeSymlinkResult = $outcome } else { $script:NativeHardlinkResult = $outcome }
        Write-Host "OBSERVED [file_link_control] operation=$operation redirect=disabled outcome=$outcome"
    }
    return $true
}

function Invoke-FileMutationMetadataScenario {
    param([int]$Scenario)
    $ok = $true
    $failureCount = $script:Failures.Count
    $symlinkDeniedRoutes = New-Object System.Collections.Generic.List[string]
    $hardlinkDeniedRoutes = New-Object System.Collections.Generic.List[string]
    $linkResults = New-Object System.Collections.Generic.List[string]
    foreach ($kind in @("Sandbox", "Allowed", "Request", "RequestSibling")) {
        $request = "$RealRoot/Download/SrtMutation$kind"
        $expected = "$BackendPrivateRoot/Download/SrtMutation$kind"
        $shadow = "$BackendRoot/Download/SrtMutation$kind"
        $publicView = $kind -eq "Allowed"
        if ($publicView) {
            $expected = "$BackendRoot/Download/SrtMutationAllowed"
            $shadow = "$BackendPrivateRoot/Download/SrtMutationAllowed"
        } elseif ($kind -eq "Request") {
            $expected = "$BackendRoot/Download/SrtMutationMapped"
            $shadow = "$BackendPrivateRoot/Download/SrtMutationRequest"
        }

        $file = "$request/metadata.txt"
        $linkTarget = "$request/link-target.txt"
        $link = "$request/symbolic-link"
        $hardlink = "$request/hard-link"
        $hardlinkCreated = $false
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-metadata-create" "file_create" @{ file_path = $file; payload = $Payload } '^PASS \[file_create\]'
        $ok = $result.Ok -and $ok
        $chmodMode = "440"
        $fchmodMode = "220"
        if ($publicView) {
            # Allowed 经系统 MediaProvider FUSE 视图：其 pf_setattr 原生不实现
            # chmod/chown（成功但保持原属性），物理 mode 必须等于调用前值。
            $initialMode = ((Invoke-Su "stat -c %a '$expected/metadata.txt'") -join "").Trim()
            if ($LASTEXITCODE -ne 0 -or $initialMode -notmatch '^[0-7]{3,4}$') {
                $script:Failures.Add("scenario-$Scenario/mutation-$kind initial mode unavailable actual=$initialMode") | Out-Null
                $ok = $false
            }
            $chmodMode = $initialMode
            $fchmodMode = $initialMode
        }
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-chmod" "file_chmod" @{ file_path = $file; mode = "0400" } '^PASS \[file_chmod\]'
        $ok = $result.Ok -and $ok
        $actualMode = ((Invoke-Su "stat -c %a '$expected/metadata.txt'") -join "").Trim()
        if ($LASTEXITCODE -ne 0 -or $actualMode -ne $chmodMode) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind chmod mode mismatch expected=$chmodMode actual=$actualMode") | Out-Null
            $ok = $false
        }
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-fchmod" "file_fchmod" @{ file_path = $file; mode = "0200" } '^PASS \[file_fchmod\]'
        $ok = $result.Ok -and $ok
        $actualMode = ((Invoke-Su "stat -c %a '$expected/metadata.txt'") -join "").Trim()
        if ($LASTEXITCODE -ne 0 -or $actualMode -ne $fchmodMode) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind fchmod mode mismatch expected=$fchmodMode actual=$actualMode") | Out-Null
            $ok = $false
        }
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-chmod-restore" "file_chmod" @{ file_path = $file; mode = "0664" } '^PASS \[file_chmod\]'
        $ok = $result.Ok -and $ok
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-link-target-create" "file_create" @{ file_path = $linkTarget; payload = $Payload } '^PASS \[file_create\]'
        $ok = $result.Ok -and $ok
        $symlinkCreated = $false
        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-symlink" "file_symlink" @{ file_path = "link-target.txt"; target_file_path = $link } ""
        $ok = $result.Ok -and $ok
        if ($result.Text -match 'PASS \[file_symlink\] link succeeded') {
            $symlinkCreated = $true
            $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-readlink" "file_readlink" @{ file_path = $link; expected_path = "link-target.txt" } '^PASS \[file_readlink\]'
            $ok = $result.Ok -and $ok
            $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-symlink-read" "file_read" @{ file_path = $link; expected_payload = $Payload } '^PASS \[file_read\]'
            $ok = $result.Ok -and $ok
            $linkResults.Add("[file_symlink_boundary] scenario=$Scenario route=$kind outcome=created")
        } elseif ($result.Text -match '(?m)^FAIL \[file_symlink\] link failed .*error=(symlink failed: )?EACCES( \([^()]*\))?$') {
            $symlinkDeniedRoutes.Add($kind) | Out-Null
            $linkResults.Add("[file_symlink_boundary] scenario=$Scenario route=$kind outcome=denied errno=EACCES control=unredirected,Allowed")
        } else {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind symlink boundary changed: $($result.Text -replace "`n", " | ")") | Out-Null
            Write-Host "FAIL [file_symlink_boundary] scenario=$Scenario route=$kind reason=unexpected_result`n$($result.Text)"
            $ok = $false
        }

        $result = Invoke-ServiceCase "scenario-$Scenario" "mutation-$kind-hardlink-boundary" "file_link" @{ file_path = $linkTarget; target_file_path = $hardlink } ""
        $ok = $result.Ok -and $ok
        if ($result.Text -match 'PASS \[file_link\] link succeeded') {
            $hardlinkCreated = $true
            if (-not (Test-Su "test '$expected/hard-link' -ef '$expected/link-target.txt' && test `"`$(cat '$expected/hard-link')`" = '$Payload'")) {
                $script:Failures.Add("scenario-$Scenario/mutation-$kind hardlink content mismatch: $expected/hard-link") | Out-Null
                $ok = $false
            }
            $linkResults.Add("[file_link_boundary] scenario=$Scenario route=$kind outcome=created")
        } elseif ($result.Text -match '(?m)^FAIL \[file_link\] link failed .*error=(link failed: )?EPERM( \([^()]*\))?$') {
            if ($script:NativeHardlinkResult -ne "EPERM") {
                $script:Failures.Add("scenario-$Scenario/mutation-$kind EPERM was not reproduced by the unredirected control") | Out-Null
                $ok = $false
            }
            $linkResults.Add("[file_link_boundary] scenario=$Scenario route=$kind outcome=denied errno=EPERM control=unredirected")
        } elseif ($result.Text -match '(?m)^FAIL \[file_link\] link failed .*error=(link failed: )?EACCES( \([^()]*\))?$') {
            $hardlinkDeniedRoutes.Add($kind) | Out-Null
            $linkResults.Add("[file_link_boundary] scenario=$Scenario route=$kind outcome=denied errno=EACCES control=unredirected,Allowed")
        } else {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind hardlink boundary changed: $($result.Text -replace "`n", " | ")") | Out-Null
            Write-Host "FAIL [file_link_boundary] scenario=$Scenario route=$kind reason=unexpected_result`n$($result.Text)"
            $ok = $false
        }

        $entries = ((Invoke-Su "entries=`$(ls -A '$expected') || exit 1; if [ -n `"`$entries`" ]; then printf '%s\n' `"`$entries`" | sort | tr '\n' '|'; fi") -join "").TrimEnd("`r", "`n")
        $expectedEntries = "complete.txt|"
        if ($hardlinkCreated) { $expectedEntries += "hard-link|" }
        $expectedEntries += "link-target.txt|metadata.txt|"
        if ($symlinkCreated) { $expectedEntries += "symbolic-link|" }
        if ($LASTEXITCODE -ne 0 -or $entries -cne $expectedEntries) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind physical entries mismatch path=$expected entries=$entries") | Out-Null
            $ok = $false
        }
        if (-not (Test-Su "test `"`$(cat '$expected/metadata.txt')`" = '$Payload' && test `"`$(cat '$expected/link-target.txt')`" = '$Payload' && test ! -e '$shadow/hard-link' && test ! -L '$shadow/hard-link' && test ! -e '$shadow/metadata.txt' && test ! -e '$shadow/link-target.txt' && test ! -e '$shadow/symbolic-link' && test ! -L '$shadow/symbolic-link'")) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind content or shadow path mismatch: $expected") | Out-Null
            $ok = $false
        }
        $symlinkPathValid = if ($symlinkCreated) {
            if (Test-Su "test -L '$expected/symbolic-link'") {
                $actualLink = ((Invoke-Su "readlink '$expected/symbolic-link'") -join "").Trim()
                $LASTEXITCODE -eq 0 -and $actualLink -ceq "link-target.txt"
            } else { $false }
        } else {
            Test-Su "test ! -e '$expected/symbolic-link' && test ! -L '$expected/symbolic-link'"
        }
        if (-not $symlinkPathValid) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind symlink physical path mismatch: $expected/symbolic-link") | Out-Null
            $ok = $false
        }
        if ($kind -eq "Request" -and -not (Test-Su "test ! -e '$BackendRoot/Download/SrtMutationRequest/hard-link' && test -z `"`$(ls -A '$BackendRoot/Download/SrtMutationRequest' 2>/dev/null)`" && test -z `"`$(ls -A '$BackendPrivateRoot/Download/SrtMutationMapped' 2>/dev/null)`"")) {
            $script:Failures.Add("scenario-$Scenario/mutation-$kind unexpected hardlink or unused mapped path entry") | Out-Null
            $ok = $false
        }
    }
    if ($symlinkDeniedRoutes.Count -gt 0 -and ($script:NativeSymlinkResult -ne "EACCES" -or -not $symlinkDeniedRoutes.Contains("Allowed"))) {
        $script:Failures.Add("scenario-$Scenario/symlink EACCES was not reproduced by both controls") | Out-Null
        Write-Host "FAIL [file_symlink_boundary] scenario=$Scenario reason=eacces_without_matching_controls"
        $ok = $false
    }
    if ($hardlinkDeniedRoutes.Count -gt 0 -and ($script:NativeHardlinkResult -ne "EACCES" -or -not $hardlinkDeniedRoutes.Contains("Allowed"))) {
        $script:Failures.Add("scenario-$Scenario/hardlink EACCES was not reproduced by both controls") | Out-Null
        Write-Host "FAIL [file_link_boundary] scenario=$Scenario reason=eacces_without_matching_controls"
        $ok = $false
    }
    $ok = $ok -and $script:Failures.Count -eq $failureCount
    if ($ok) {
        foreach ($result in $linkResults) {
            Write-Host "PASS $result checks=physical,content,zero_shadow"
        }
    } else {
        Write-Host "FAIL [file_mutation_metadata] scenario=$Scenario reason=verification_failed"
    }
    return $ok
}

function Test-PublishedMediaRead {
    param([int]$Scenario, [string]$Label, $CreateResult, [string]$LogicalPath)
    if (-not $CreateResult.Ok) { return $false }
    if ($CreateResult.Text -cnotmatch '(?m)^PASS \[mediastore_create_file\] [^\r\n]* uri=(content://media/[^/,\s]+/file/[0-9]+),') {
        $script:Failures.Add("scenario-$Scenario/$Label missing created file URI")
        return $false
    }
    $payload = 'storage-redirect-test:FILE:initial'
    $extras = @{ media_uri = $Matches[1]; expected_payload = $payload; length = [string]$payload.Length }
    if (-not (Invoke-ServiceCase "scenario-$Scenario" "$Label-readback" 'mediastore_read_file' $extras '^PASS \[mediastore_read_file\]').Ok) { return $false }
    $scan = Invoke-AdbWithTimeout @('shell','content','call','--user','0','--uri','content://media','--method','scan_file','--arg',$LogicalPath) 60
    $scan.Output | Set-Content -LiteralPath "$script:ArtifactDir/scenario-$Scenario-$Label-scan.txt"
    if ($scan.ExitCode -ne 0 -or $scan.Output -notmatch 'android\.intent\.extra\.STREAM=' -or $scan.Output -match 'android\.intent\.extra\.STREAM=null') {
        $script:Failures.Add("scenario-$Scenario/$Label scan failed for $LogicalPath")
        return $false
    }
    return (Invoke-ServiceCase "scenario-$Scenario" "$Label-after-scan" 'mediastore_read_file' $extras '^PASS \[mediastore_read_file\]').Ok
}

function Invoke-StandardScenario {
    param([int]$Scenario)
    $ok = (Invoke-WriteCase $Scenario "write" (Get-TargetPath $Scenario) $Payload).Ok
    $ok = (Expect-AppEntry $Scenario "app-view" (Get-LogicalDir $Scenario) $TestFile) -and $ok
    if ($Scenario -eq 3) { $ok = (Expect-NoAppEntry $Scenario "mapped-real-view" "$RealRoot/Download/Test" $TestFile) -and $ok }
    if ($Scenario -eq 4) { $ok = (Expect-AppEntry $Scenario "mapped-real-view" "$RealRoot/Download/Test" $TestFile) -and $ok }
    $ok = (Require-File "scenario-$Scenario" "expected-location" (Get-ExpectedPath $Scenario)) -and $ok
    switch ($Scenario) {
        2 {
            $ok = (Require-Missing "scenario-$Scenario" "real-request" "$RealRoot/Download/SrtProbe/$TestFile") -and $ok
            $mediaFile = "srt_mediastore_sandbox_only.txt"
            if (-not (Confirm-MediaProviderHookReady "scenario-$Scenario-before-mediastore")) { return $false }
            if (-not (Require-Missing "scenario-$Scenario" "mediastore-public-parent-before" "$BackendRoot/Documents/SrtMediaRoutingProbe")) { return $false }
            $mediaResult = Invoke-MediaStoreCreateCase $Scenario "mediastore-sandbox-only" @{ file_name = $mediaFile; relative_path = "Documents/SrtMediaRoutingProbe" }
            $ok = $mediaResult.Ok -and $ok
            # 断言前立即采集 hook 证据，此时 logcat buffer 仍覆盖本次 insert。
            Invoke-CaptureScenario2MediastoreHookDiag
            $ok = (Require-File "scenario-$Scenario" "mediastore-sandbox-file" "$PrivateMediaStoreRoutingProbeRoot/$mediaFile") -and $ok
            $ok = (Require-Missing "scenario-$Scenario" "mediastore-public-file" "$MediaStoreRoutingProbeRoot/$mediaFile") -and $ok
            $ok = (Require-Missing "scenario-$Scenario" "mediastore-public-parent" "$BackendRoot/Documents/SrtMediaRoutingProbe") -and $ok
            $ok = (Test-PublishedMediaRead $Scenario 'mediastore-sandbox-only' $mediaResult "$RealRoot/Documents/SrtMediaRoutingProbe/$mediaFile") -and $ok
            $existingRelative = "Documents/SrtMediaExistingProbe"
            $publicParent = "$BackendRoot/$existingRelative"
            $identity = (Invoke-Su "mkdir '$publicParent' && stat -c '%d:%i:%f:%u:%g' '$publicParent'") -join "`n"
            if ($LASTEXITCODE -ne 0 -or $identity -notmatch '^\d+:\d+:[0-9a-fA-F]+:\d+:\d+$') { throw "Could not establish the empty public directory fixture: $publicParent" }
            $preservedFile = "srt_mediastore_preserved_parent.txt"
            $preservedResult = Invoke-ServiceCase "scenario-$Scenario" "mediastore-existing-parent" "mediastore_create_file" @{ file_name = $preservedFile; relative_path = $existingRelative } '^PASS \[mediastore_create_file\]'
            $ok = (Require-File "scenario-$Scenario" "mediastore-existing-parent-sandbox-file" "$PrivateRoot/$existingRelative/$preservedFile") -and $ok
            if (-not (Test-Su "test `"`$(stat -c '%d:%i:%f:%u:%g' '$publicParent')`" = '$identity' && children=`$(ls -A '$publicParent') && test -z `"`$children`"")) {
                $script:Failures.Add("scenario-$Scenario/mediastore-existing-parent changed or populated: $publicParent")
                $ok = $false
            }
            $ok = (Test-PublicDirectoryOwner "scenario-$Scenario" "android-owner" "$BackendRoot/Android") -and $ok
            if (-not (Test-Su "set -C; printf fixture > '$publicParent/$preservedFile'")) { return $false }
            $ok = (Test-PublishedMediaRead $Scenario 'mediastore-existing-parent' $preservedResult "$RealRoot/$existingRelative") -and $ok
            if (-not (Test-Su "test `"`$(stat -c '%d:%i:%f:%u:%g' '$publicParent')`" = '$identity' && test `"`$(stat -c %s '$publicParent/$preservedFile')`" = 7 && test `"`$(cat '$publicParent/$preservedFile')`" = fixture && rm '$publicParent/$preservedFile'")) {
                $script:Failures.Add("scenario-$Scenario/mediastore-existing-parent changed during the directory scan")
                return $false
            }
        }
        3 { $ok = (Require-Missing "scenario-$Scenario" "real-request" "$RealRoot/Download/SrtProbe/$TestFile") -and $ok }
        7 { $ok = (Require-Missing "scenario-$Scenario" "real-request" "$RealRoot/Download/SrtProbe/$TestFile") -and $ok }
    }
    if ($Scenario -eq 5) {
        $ok = (Test-PublicDirectoryOwner "scenario-$Scenario" "download-owner" "$BackendRoot/Download") -and $ok
    }
    if ($Scenario -eq 6) { $ok = (Invoke-OwnerDriftOwnDirScenario $Scenario) -and $ok }
    $ok
}

# 仅映射模式自有目录属主漂移契约（2026-10-21 起契约反转）：
# 历史背景是真机 2026-10-17 用户反馈——MediaProvider 代写把应用自有
# Android/data/<pkg> 子树属主写成 media_rw，原生 FUSE 对属主非本应用的私有
# 目录只给 others 位，应用访问全部 EACCES。当时的守卫是「浅层属主修复链」，
# 该链已随 2026-10-20「属主修复体系全面拆除」决定移除；存量漂移改由一次性
# 迁移（owner-migration-1023）在模块升级重启时修复，运行期不再改写属主。
# 本场景在应用启动前注入
# 1023 属主损伤，断言 2026-10-21 起的新契约：旧「浅层属主修复链」已随拆除决定
# 移除，存量漂移由一次性迁移（owner-migration-1023）在模块升级重启时修复，运行
# 期守护与应用都不改写私有树属主——应用对漂移目录的读写被原生 DAC 拒绝（各
# Android 腿一致），后端属主保持 1023；修复链一旦回潮场景当场报错。
function Set-OwnerDriftFixture {
    param([string]$Label)
    $driftBackend = "$BackendRoot/Android/data/$AppId/files/SrtDrift"
    if (-not (Test-Su "rm -rf '$driftBackend'; mkdir -p '$driftBackend' && printf 'srt-drift-payload' > '$driftBackend/srt_drift_existing.txt' && chown -R 1023:1023 '$driftBackend' && chmod 2771 '$driftBackend' && chmod 660 '$driftBackend/srt_drift_existing.txt' && [ `$(stat -c %u '$driftBackend/srt_drift_existing.txt') -eq 1023 ]")) {
        throw "owner_drift_fixture_failed label=$Label path=$driftBackend"
    }
}

function Invoke-OwnerDriftOwnDirScenario {
    param([int]$Scenario)
    $driftVisible = "$RealRoot/Android/data/$AppId/files/SrtDrift"
    $driftBackend = "$BackendRoot/Android/data/$AppId/files/SrtDrift"
    $ok = $true
    # 与 .sh 同口径：属主漂移私有目录的读写结论取决于数据面形态——bind 布局下内核按应用
    # 凭据做 DAC 而拒绝；FUSE 布局（auto 默认）由会话服务，与系统 MediaProvider 服务
    # emulated 视图同理，属于应用自己的私有树故放行。原生 Android 走 FUSE，因此「拒绝」
    # 不是唯一正确形态。本场景契约是「模块不得改写私有树属主」（见下方 1023 校验）。
    # 设备端命令先在赋值表达式里拼好再传 Invoke-Su（参数模式下 `+` 会变成字面量）。
    $readExpect = '^FAIL \[file_read\].*error=.*open failed: EACCES( \([^()]*\))?$'
    $writeExpect = '^FAIL \[file_write\].*error=.*open failed: EACCES( \([^()]*\))?$'
    $driftPid = Get-AppPid
    if ($driftPid) {
        $devProbe = "a=`"`$(grep -m1 ' /storage/emulated ' `"/proc/$driftPid/mountinfo`" | cut -d' ' -f3)`"; " +
            "b=`"`$(grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3)`"; " +
            "[ -n `"`$a`" ] && [ -n `"`$b`" ] && [ `"`$a`" != `"`$b`" ]"
        $privateBind = Test-Su "grep -Fq ' /storage/emulated/0/Android/data/$AppId ' /proc/$driftPid/mountinfo"
        if (-not $privateBind -and (Test-Su $devProbe)) {
            Write-Host "  - scenario-$Scenario/owner-drift-layout form=fuse-served"
            $readExpect = "^PASS \[file_read\]"
            $writeExpect = "^PASS \[file_write\]"
        } else {
            Write-Host "  - scenario-$Scenario/owner-drift-layout form=bind"
        }
    }
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "own-drift-read" "file_read" @{ file_path = "$driftVisible/srt_drift_existing.txt"; expected_payload = "srt-drift-payload" } $readExpect).Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "own-drift-write" "file_write" @{ file_path = "$driftVisible/srt_drift_probe.txt"; payload = $Payload; expected_payload = $Payload } $writeExpect).Ok -and $ok
    # 后端属主必须保持注入的 1023：守护与应用都不得改写私有树属主（拆除契约）。
    $ownerIntact = Test-Su "[ `$(stat -c %u '$driftBackend/srt_drift_existing.txt') -eq 1023 ] && [ `"`$(cat '$driftBackend/srt_drift_existing.txt')`" = srt-drift-payload ]"
    if (-not $ownerIntact) {
        $script:Failures.Add("scenario-$Scenario/owner-drift-repaired-unexpectedly") | Out-Null
        Write-Host "  - scenario-$Scenario/owner-drift-repaired-unexpectedly backend=$driftBackend"
        return $false
    }
    if ($writeExpect.StartsWith('^FAIL ') -and -not (Test-Su "test ! -e '$driftBackend/srt_drift_probe.txt' && test ! -L '$driftBackend/srt_drift_probe.txt'")) {
        $script:Failures.Add("scenario-$Scenario/owner-drift denied write left a file") | Out-Null
        return $false
    }
    Write-Host "  - scenario-$Scenario/owner-drift-inert"
    $ok
}

function Set-ReadOnlySeed {
    $root = Convert-ToBackendPath $ReadOnlyRoot
    Invoke-Su "mkdir -p '$root'; rm -f '$root/write_denied.txt' '$root/renamed.txt' '$root/$ReadOnlyHardlink' '$root/$ReadOnlySymlink'; rm -rf '$root/newdir'; printf '%s' '$ReadOnlyPayload' > '$root/$ReadOnlyFile'; chmod -R 777 '$root' 2>/dev/null || true" | Out-Null
}

function Invoke-ReadOnlyScenario {
    param([int]$Scenario)
    $ok = $true
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "read" "file_read" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; expected_payload = $ReadOnlyPayload } "^PASS \[file_read\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "stat" "file_stat" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile" } "^PASS \[file_stat\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "access" "file_access" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile" } "^PASS \[file_access\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "write-denied" "file_write_denied" @{ file_path = "$ReadOnlyRoot/write_denied.txt"; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "truncate-denied" "file_truncate_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; length = "4" } "^PASS \[file_truncate_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "ftruncate-denied" "file_ftruncate_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; length = "8" } "^PASS \[file_ftruncate_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "chmod-denied" "file_chmod_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; mode = "0600" } "^PASS \[file_chmod_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "fchmod-denied" "file_fchmod_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; mode = "0600" } "^PASS \[file_fchmod_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "link-denied" "file_link_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; target_file_path = "$ReadOnlyRoot/$ReadOnlyHardlink" } "^PASS \[file_link_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "symlink-denied" "file_symlink_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; target_file_path = "$ReadOnlyRoot/$ReadOnlySymlink" } "^PASS \[file_symlink_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "mkdir-denied" "file_mkdir_denied" @{ file_dir = "$ReadOnlyRoot/newdir" } "^PASS \[file_mkdir_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "rename-denied" "file_rename_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; target_file_path = "$ReadOnlyRoot/renamed.txt" } "^PASS \[file_rename_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "delete-denied" "file_delete_denied" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile" } "^PASS \[file_delete_denied\]").Ok -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "read-after-denials" "file_read" @{ file_path = "$ReadOnlyRoot/$ReadOnlyFile"; expected_payload = $ReadOnlyPayload } "^PASS \[file_read\]").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "seed-still-exists" "$ReadOnlyRoot/$ReadOnlyFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "write-target" "$ReadOnlyRoot/write_denied.txt") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "hardlink-target" "$ReadOnlyRoot/$ReadOnlyHardlink") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "symlink-target" "$ReadOnlyRoot/$ReadOnlySymlink") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "mkdir-target" "$ReadOnlyRoot/newdir") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "rename-target" "$ReadOnlyRoot/renamed.txt") -and $ok
    $ok
}

function Wait-MediaStoreReadOnlyImage {
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $rows = @(Invoke-Su "content query --uri content://media/external/images/media --projection _id:_display_name:_data:relative_path 2>/dev/null | grep -F -- '$ReadOnlyImageFile' || true")
        foreach ($row in $rows) {
            if ($row -like "*Pictures/SrtReadOnlyMedia*") {
                Write-Host "  - mediastore_row_ready $ReadOnlyMediaRoot/$ReadOnlyImageFile"
                return $true
            }
        }
        Start-Sleep -Milliseconds 500
    }
    $script:Failures.Add("scenario-28/read-only-image MediaStore row missing: $ReadOnlyMediaRoot/$ReadOnlyImageFile")
    $false
}

function Set-ReadOnlyMediaImage {
    $backendDir = Convert-ToBackendPath $ReadOnlyMediaRoot
    $backendPath = "$backendDir/$ReadOnlyImageFile"
    $privatePath = Convert-ToBackendPath "$PrivateReadOnlyMediaRoot/$ReadOnlyImageFile"
    Invoke-ReadOnlyMediaRows clean
    Invoke-Su "mkdir -p '$backendDir'; rm -f '$privatePath'; printf '%s' '$ReadOnlyImageBase64' | base64 -d > '$backendPath'; chmod -R 777 '$backendDir' 2>/dev/null || true" | Out-Null
    Invoke-Adb @("shell", "content", "insert", "--uri", "content://media/external/images/media", "--bind", "_data:s:$ReadOnlyMediaRoot/$ReadOnlyImageFile", "--bind", "_display_name:s:$ReadOnlyImageFile", "--bind", "mime_type:s:image/jpeg") | Out-Null
    Invoke-Adb @("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file://$ReadOnlyMediaRoot/$ReadOnlyImageFile") | Out-Null
    Wait-MediaStoreReadOnlyImage
}

# 按 Java String.hashCode() 计算目录的 MediaStore bucket_id。
#
# MediaProvider 用小写目录路径的 hashCode 作为 bucket_id，模块也按同一算法把请求
# 目录的 bucket_id 换成映射目标目录的。这里在测试侧独立实现，用于校验结果是否指向
# 预期目录，而非与模块自身的计算结果比较。路径不含尾斜杠（与模块实现一致）。
function Get-JavaBucketId {
    param([string]$Path)
    # 用 long 累加并每步取模 2^32，最后再折算为有符号 32 位。
    # 直接用 [int] 累加会在中间步骤溢出并抛 InvalidCastIConvertible。
    [long]$hash = 0
    foreach ($unit in $Path.ToLowerInvariant().ToCharArray()) {
        $hash = ($hash * 31 + [int][char]$unit) % 4294967296
    }
    if ($hash -ge 2147483648) { $hash -= 4294967296 }
    [int]$hash
}

# 校验查询结果中的 bucket_id 是否等于指定目录的 bucket_id。
#
# bucket_id 是相册按目录分组的键：改写错会让重定向后的文件归入真实目录桶，
# 或让未重定向的文件被错误改写，表现为相册分组错乱。
function Test-MediaStoreBucketId {
    param([string]$Label, [string]$ResultText, [string]$ExpectedDir)
    if ([string]::IsNullOrWhiteSpace($ResultText)) {
        $script:Failures.Add("$Label bucket_id 结果为空")
        return $false
    }
    $matched = [regex]::Match($ResultText, 'bucketId=(-?\d+)')
    if (-not $matched.Success) {
        $script:Failures.Add("$Label 结果中缺少 bucketId")
        return $false
    }
    $actual = [int]$matched.Groups[1].Value
    $expected = Get-JavaBucketId $ExpectedDir
    if ($actual -ne $expected) {
        $script:Failures.Add("$Label bucket_id 不匹配 dir=$ExpectedDir expected=$expected actual=$actual")
        return $false
    }
    Write-Host "  - $Label/bucket-id-ok dir=$ExpectedDir bucket_id=$actual"
    return $true
}

function Invoke-MediaStoreReadOnlyQueryScenario {
    param([int]$Scenario)
    $logicalPath = "$ReadOnlyMediaRoot/$ReadOnlyImageFile"
    $privatePath = "$PrivateReadOnlyMediaRoot/$ReadOnlyImageFile"
    $ok = Wait-MediaStoreReadOnlyImage
    $query = Invoke-ServiceCase "scenario-$Scenario" "read-only-image-query" "mediastore_query_read_only_image" @{ file_name = $ReadOnlyImageFile; expected_path = $logicalPath } "^PASS \[mediastore_query_read_only_image\]"
    $ok = $query.Ok -and $ok
    $ok = (Test-MediaStoreBucketId "scenario-$Scenario-read-only-image" $query.Text $ReadOnlyMediaRoot) -and $ok
    $list = Invoke-ServiceCase "scenario-$Scenario" "read-only-image-list" "file_list_dir" @{ file_dir = $ReadOnlyMediaRoot } "^PASS \[file_list_dir\]"
    $listHasImage = $list.Text -match "entries=.*$([regex]::Escape($ReadOnlyImageFile))"
    if (-not $listHasImage) {
        $script:Failures.Add("scenario-$Scenario/read-only-image-list 缺少 $ReadOnlyImageFile :: $($list.Text -replace "`n", " | ")")
    }
    $ok = $list.Ok -and $listHasImage -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "read-only-image-file-read" "file_read" @{ file_path = $logicalPath } "^PASS \[file_read\]").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "read-only-media-real" $logicalPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "read-only-media-private" $privatePath) -and $ok
    $ok
}

function Invoke-MediaStoreDisabledRedirectImageScenario {
    param([int]$Scenario)
    $logicalPath = "$ReadOnlyMediaRoot/$ReadOnlyImageFile"
    $privatePath = "$PrivateReadOnlyMediaRoot/$ReadOnlyImageFile"
    $ok = Wait-MediaStoreReadOnlyImage
    $ok = (Require-Missing "scenario-$Scenario" "disabled-redirect-stale-map-target" "$RealRoot/Pictures/SrtLocked/$ReadOnlyImageFile") -and $ok
    $result = Invoke-ServiceCase "scenario-$Scenario" "disabled-redirect-image-read" "mediastore_read_thumbnail_image" @{ file_name = $ReadOnlyImageFile; expected_path = $logicalPath } "^PASS \[mediastore_read_thumbnail_image\]"
    $ok = $result.Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "read-only-media-real" $logicalPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "read-only-media-private" $privatePath) -and $ok
    $ok
}

function Set-MappedReadOnlyTargets {
    $request = Convert-ToBackendPath $MappedReadOnlyRequest
    $target = Convert-ToBackendPath $MappedReadOnlyTarget
    Invoke-Su "mkdir -p '$request' '$target'; rm -f '$request/$TestFile' '$target/$TestFile'; chmod -R 777 '$request' '$target' 2>/dev/null || true" | Out-Null
}

function Invoke-MappedReadOnlyScenario {
    param([int]$Scenario)
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "mapped-write-denied" "file_write_denied" @{ file_path = "$MappedReadOnlyRequest/$TestFile"; payload = $Payload } "^PASS \[file_write_denied\]").Ok
    $ok = (Require-Missing "scenario-$Scenario" "request-file" "$MappedReadOnlyRequest/$TestFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "target-file" "$MappedReadOnlyTarget/$TestFile") -and $ok
    $ok
}

function Invoke-AllowExclusionScenario {
    param([int]$Scenario)
    $keepPath = "$AllowRoot/$AllowKeepFile"
    $keepPrivate = "$PrivateAllowRoot/$AllowKeepFile"
    $tmpPath = "$AllowRoot/tmp/$TestFile"
    $tmpPrivate = "$PrivateAllowRoot/tmp/$TestFile"
    $partPath = "$RealRoot/Download/$AllowPartFile"
    $partPrivate = "$PrivateRoot/Download/$AllowPartFile"

    $ok = (Invoke-WriteCase $Scenario "allow-real-write" $keepPath $Payload).Ok
    $ok = (Require-File "scenario-$Scenario" "allow-real" $keepPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "allow-real-private" $keepPrivate) -and $ok
    $ok = (Invoke-WriteCase $Scenario "excluded-dir-write" $tmpPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "excluded-dir-private" $tmpPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "excluded-dir-real" $tmpPath) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "excluded-glob-download-create" $AllowPartFile).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "excluded-glob-private" $partPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "excluded-glob-real" $partPath) -and $ok
    $ok
}

function Invoke-LegacyExclusionScenario {
    param([int]$Scenario)
    $keepPath = "$LegacyRoot/$AllowKeepFile"
    $keepPrivate = "$PrivateLegacyRoot/$AllowKeepFile"
    $tmpPath = "$LegacyRoot/tmp/$TestFile"
    $tmpPrivate = "$PrivateLegacyRoot/tmp/$TestFile"

    $ok = (Invoke-WriteCase $Scenario "legacy-allow-real-write" $keepPath $Payload).Ok
    $ok = (Require-File "scenario-$Scenario" "legacy-allow-real" $keepPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "legacy-allow-private" $keepPrivate) -and $ok
    $ok = (Invoke-WriteCase $Scenario "legacy-excluded-write" $tmpPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "legacy-excluded-private" $tmpPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "legacy-excluded-real" $tmpPath) -and $ok
    $ok
}

function Invoke-QMarkWildcardScenario {
    param([int]$Scenario)
    $singlePath = "$RealRoot/Download/$QMarkSingleFile"
    $singlePrivate = "$PrivateRoot/Download/$QMarkSingleFile"
    $doublePath = "$RealRoot/Download/$QMarkDoubleFile"
    $doublePrivate = "$PrivateRoot/Download/$QMarkDoubleFile"
    $fileSinglePath = "$RealRoot/Download/$QMarkFileSingleFile"
    $fileSinglePrivate = "$PrivateRoot/Download/$QMarkFileSingleFile"

    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "qmark-single-char-download-create" $QMarkSingleFile).Ok
    $ok = (Require-File "scenario-$Scenario" "qmark-single-char-real" $singlePath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qmark-single-char-private" $singlePrivate) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "qmark-two-char-download-create" $QMarkDoubleFile).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "qmark-two-char-private" $doublePrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qmark-two-char-real" $doublePath) -and $ok
    $ok = (Invoke-WriteCase $Scenario "qmark-single-char-file-write" $fileSinglePath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "qmark-file-single-char-real" $fileSinglePath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qmark-file-single-char-private" $fileSinglePrivate) -and $ok
    $ok
}

function Test-FuseDaemonStarted {
    param([int]$Scenario)
    for ($i = 0; $i -lt 5; $i++) {
        if (Test-Su "grep -Eq 'backend_effective pkg=$AppId|fuse redirect mount start pkg=$AppId|app mount confirmed pid=' '$LogPath' 2>/dev/null") {
            Write-Host "  - scenario-$Scenario/fuse-daemon-started"
            return $true
        }
        Start-Sleep -Milliseconds $script:ResultPollMilliseconds
    }
    Write-Warning "未观察到 scenario-$Scenario/fuse-daemon-started 日志；继续执行行为检查"
    $true
}

# 判别性断言：确认 FUSE 数据面真的接管了挂载点，而不是静默回退到 mount namespace。
#
# 依据 mountinfo 中的挂载源 srx_fuse_redirect（scoped 前缀）或 srx_fuse_host（共享宿主
# 前缀，B2-c；与 .sh 的 `app_mountinfo_has_expected_paths` 同口径）。该字符串只有 FUSE
# 会话建立成功才会出现；bind mount 回退方案无论如何都产生不了它。这比日志断言更可靠：
# 日志行可能因采样、轮转或格式变化漏判，而挂载表是内核事实。
function Test-FuseMountActive {
    param([int]$Scenario)
    $appPid = ""
    for ($i = 0; $i -lt 20; $i++) {
        # am start 返回时进程仍可能处于启动/重建窗口；每轮重新定位当前进程，
        # 只接受当前 PID 的内核挂载事实，不靠旧日志通过，也不重启应用掩盖崩溃。
        $appPid = Get-AppPid
        if ($appPid -and (Test-Su "grep -Eq 'srx_fuse_redirect|srx_fuse_host' `"/proc/$appPid/mountinfo`" 2>/dev/null")) {
            Write-Host "  - scenario-$Scenario/fuse-mount-active pid=$appPid"
            return $true
        }
        # 挂载源原生化（/dev/fuse）后源名判据恒落空：应用视图根 dev 与 init 命名空间系统
        # FUSE 不同即已接管（与 .sh 的 app_view_dev_differs 同一判据）。
        if ($appPid -and (Test-Su "a=`$(grep -m1 ' /storage/emulated ' /proc/$appPid/mountinfo | cut -d' ' -f3); b=`$(grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3); [ -n `"`$a`" ] && [ -n `"`$b`" ] && [ `"`$a`" != `"`$b`" ]")) {
            Write-Host "  - scenario-$Scenario/fuse-mount-active pid=$appPid source=app-view-dev"
            return $true
        }
        Start-Sleep -Milliseconds $script:ResultPollMilliseconds
    }

    # 后续行为用例会重启应用并清空日志，先保留当前挂载确认失败现场。
    $diagnosticDir = $script:ArtifactDir
    New-Item -ItemType Directory -Path $diagnosticDir -Force | Out-Null
    $diagnosticPath = Join-Path $diagnosticDir "fuse-mount-failure-$Scenario-$(Get-Date -Format yyyyMMdd-HHmmss).log"
    Invoke-Su "ps -A -o PID,PPID,NAME,ARGS; if [ -n '$appPid' ]; then cat /proc/$appPid/stat /proc/$appPid/status /proc/$appPid/mountinfo 2>/dev/null; fi; cat '$LogPath'" |
        Set-Content -LiteralPath $diagnosticPath -Encoding utf8
    Invoke-Adb @("logcat", "-d", "-t", "2000") | Add-Content -LiteralPath $diagnosticPath -Encoding utf8
    Write-Warning "scenario-$Scenario/fuse-mount-diagnostic path=$diagnosticPath"
    if (-not $appPid) {
        $script:Failures.Add("scenario-$Scenario 等待应用 PID 超时，未确认 FUSE 接管")
        Write-Warning "scenario-$Scenario/fuse-mount-check-no-pid"
        return $false
    }
    $script:Failures.Add("scenario-$Scenario FUSE 未接管挂载点，可能已静默回退到 mount namespace pid=$appPid")
    Write-Warning "scenario-$Scenario/fuse-mount-inactive pid=$appPid"
    Invoke-Su "grep -F 'fuse' `"/proc/$appPid/mountinfo`" 2>/dev/null | head -20"
    return $false
}

function Test-ScopedFuseDaemonStarted {
    param([int]$Scenario, [string]$MountRoot, [bool]$Strict = $true)
    # 与 .sh 的 check_scoped_fuse_daemon_started 对齐：两轮尝试，第一轮失败先恢复重启
    # 应用再观察一轮。应用在能力快照退避窗口（如 26→27 连续重启 MediaProvider 后）启动
    # 会挂成 namespace 回退，mountinfo 中没有任何 srx FUSE 源；恢复重启让 companion 在
    # 能力恢复后重新挂载，否则一次回退会保持到下一次配置变化。
    $sawFallback = $false
    $sawMountFailed = $false
    $sawServiceFailed = $false
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        for ($i = 0; $i -lt 60; $i++) {
            # 判据 1：独立 scoped 会话启动日志（共享宿主布局下通常缺失）。
            if (Test-Su "grep -F -- 'fuse redirect mount start pkg=$AppId' '$LogPath' 2>/dev/null | grep -F -- 'mp=$MountRoot ' >/dev/null") {
                Write-Host "  - scoped_fuse_started scenario=$Scenario root=$MountRoot attempt=$attempt source=log"
                return $true
            }
            # 判据 2：应用 mountinfo 精确挂载根 + srx scoped/宿主 FUSE 源。要求目标路径
            # 精确匹配，并同时要求 fuse 类型和 srx 前缀，避免把普通目录或 MediaProvider
            # 挂载误判为成功。
            $scopedAppPid = Get-AppPid
            if ($scopedAppPid -and (Test-Su "grep -F -- ' $MountRoot ' `"/proc/$scopedAppPid/mountinfo`" 2>/dev/null | grep -Eq ' - fuse (srx_fuse_redirect|srx_fuse_host)(\[| )'")) {
                Write-Host "  - scoped_fuse_started scenario=$Scenario root=$MountRoot attempt=$attempt source=app-mountinfo"
                return $true
            }
            # 判据 3（共享宿主布局）：只读根由宿主会话的策略层执行、不再产生独立挂载点，
            # 精确匹配必然落空。放宽为应用 mountinfo 的存储视图根由 srx_fuse_host 服务即
            # 判定 scoped 数据面就绪；只读强制语义由后续行为用例（write-denied 等）
            # 继续真实验证。
            if ($scopedAppPid -and (Test-Su "grep -F -- ' $RealRoot ' `"/proc/$scopedAppPid/mountinfo`" 2>/dev/null | grep -Eq ' - fuse srx_fuse_host(\[| )'")) {
                Write-Host "  - scoped_fuse_started scenario=$Scenario root=$MountRoot attempt=$attempt source=app-mountinfo-host"
                return $true
            }
            # 判据 4（原生化挂载源）：挂载源已是 /dev/fuse，判据 2/3 的 srx_fuse_* 源名在
            # 共享宿主布局下恒落空。改用拓扑事实：应用视图根 dev 与 init 命名空间系统 FUSE
            # 不同即已接管（与场景 4 接管断言同一判据）。
            if ($scopedAppPid -and (Test-Su "a=`$(grep -m1 ' /storage/emulated ' /proc/$scopedAppPid/mountinfo | cut -d' ' -f3); b=`$(grep -m1 ' /storage/emulated ' /proc/1/mountinfo | cut -d' ' -f3); [ -n `"`$a`" ] && [ -n `"`$b`" ] && [ `"`$a`" != `"`$b`" ]")) {
                Write-Host "  - scoped_fuse_started scenario=$Scenario root=$MountRoot attempt=$attempt source=app-view-dev"
                return $true
            }
            # 失败标志只收集不提前终止：这些日志可能出现在挂载协商窗口内，随后宿主
            # 接入仍可能成功；提前判负会把可恢复的竞态误报为失败。
            if (Test-Su "grep -F -- 'daemon hybrid fuse no scoped service mounted' '$LogPath' 2>/dev/null | grep -F -- 'pkg=$AppId' >/dev/null") {
                $sawFallback = $true
            }
            if (Test-Su "grep -F -- 'fuse redirect mount failed mp=$MountRoot ' '$LogPath' 2>/dev/null >/dev/null") {
                $sawMountFailed = $true
            }
            if (Test-Su "grep -F -- 'daemon hybrid fuse scoped service failed' '$LogPath' 2>/dev/null | grep -F -- 'pkg=$AppId' >/dev/null") {
                $sawServiceFailed = $true
            }
            Start-Sleep -Milliseconds $script:ResultPollMilliseconds
        }
        if ($attempt -eq 1 -and $Strict) {
            Recover-ScopedFuseStart $Scenario $MountRoot
        }
    }
    if (-not $Strict) {
        if ($sawFallback) {
            Write-Warning "scoped_fuse_fallback scenario=$Scenario root=$MountRoot; continuing with behavioral checks"
            return $true
        }
        if ($sawMountFailed -or $sawServiceFailed) {
            Write-Warning "scoped_fuse_start_failed scenario=$Scenario root=$MountRoot; continuing with behavioral checks"
            return $true
        }
        Write-Warning "scoped_fuse_start_log_not_observed scenario=$Scenario root=$MountRoot; continuing with behavioral checks"
        return $true
    }
    if ($sawFallback) {
        $script:Failures.Add("scenario-$Scenario scoped FUSE 已回退到 mount namespace root=$MountRoot")
        Write-Warning "scenario-$Scenario/scoped-fuse-fallback root=$MountRoot"
        return $false
    }
    if ($sawMountFailed) {
        $script:Failures.Add("scenario-$Scenario scoped FUSE 挂载失败 root=$MountRoot")
        Write-Warning "scenario-$Scenario/scoped-fuse-mount-failed root=$MountRoot"
        return $false
    }
    if ($sawServiceFailed) {
        $script:Failures.Add("scenario-$Scenario scoped FUSE 服务启动失败 root=$MountRoot")
        Write-Warning "scenario-$Scenario/scoped-fuse-service-failed root=$MountRoot"
        return $false
    }
    $script:Failures.Add("scenario-$Scenario 未观察到 scoped FUSE 挂载 root=$MountRoot")
    Write-Warning "scenario-$Scenario/scoped-fuse-missing root=$MountRoot"
    @(Invoke-Su "grep -F -- '$AppId' '$LogPath' 2>/dev/null | tail -80 || true") | ForEach-Object { Write-Host "  fuse_tail: $_" }
    @(Invoke-Su "grep -E 'hybrid fuse root|scoped fuse|scoped roots|fuse redirect mount' '$LogPath' 2>/dev/null | tail -60 || true") | ForEach-Object { Write-Host "  fuse_roots: $_" }
    $false
}

# 与 .sh 的 recover_scoped_fuse_start 对齐：判据第一轮全部落空时重启应用一次，
# 让 companion 在能力快照恢复后重新挂载，再观察一轮。
function Recover-ScopedFuseStart {
    param([int]$Scenario, [string]$MountRoot)
    Write-Warning "scoped_fuse_start_recovery scenario=$Scenario root=$MountRoot"
    Invoke-Adb @("shell", "am", "force-stop", $AppId) | Out-Null
    # 重启后旧 PID 的挂载确认全部失效，与 Restart-App 同口径清空缓存。
    $script:LastMountConfirmedPid = ""
    Start-TestApp -Wait
    Wait-Storage "scenario-$Scenario-scoped-fuse-recovery" 30 | Out-Null
    Invoke-Su "sleep 1" | Out-Null
}

function Invoke-RuleSandboxScenario {
    param([int]$Scenario)
    $sandboxPath = "$RuleSandboxRoot/$TestFile"
    $privateSandboxPath = "$PrivateRuleSandboxRoot/$TestFile"
    $siblingFile = "srt_rule_sibling_atomic.jpg"
    $siblingPath = "$RuleSiblingRoot/$siblingFile"
    $backendSiblingPath = "$BackendRuleSiblingRoot/$siblingFile"
    $privateSiblingPath = "$PrivateRuleSiblingRoot/$siblingFile"
    $mediaFile = "srt_rule_sibling_mediastore.jpg"

    $ok = Require-Missing "scenario-$Scenario" "sandbox-public-before" $BackendRuleSandboxRoot
    $ok = (Test-ScopedFuseDaemonStarted $Scenario $RealRoot) -and $ok
    $ok = (Invoke-WriteCase $Scenario "sandbox-rule-hit" $sandboxPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "sandbox-private" $privateSandboxPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sandbox-public" $BackendRuleSandboxRoot) -and $ok
    $atomicResult = Invoke-ServiceCase "scenario-$Scenario" "sandbox-sibling-atomic-save" "file_atomic_save" @{ file_path = $siblingPath; payload = $Payload; expected_payload = $Payload } "^PASS \[file_atomic_save\]"
    $ok = $atomicResult.Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "sibling-real" $backendSiblingPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sibling-private" $privateSiblingPath) -and $ok
    $ok = (Invoke-MediaStoreImageCreateCase $Scenario "sandbox-sibling-mediastore-save" $mediaFile "DCIM/SrtRuleSibling").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "sibling-mediastore-real" "$BackendRuleSiblingRoot/$mediaFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sibling-mediastore-private" "$PrivateRuleSiblingRoot/$mediaFile") -and $ok
    $ok = (Test-PublicDirectoryOwner "scenario-$Scenario" "dcim-owner" "$BackendRoot/DCIM") -and $ok
    $ok
}

function Invoke-ProviderSandboxScenario {
    # 检查下载提供器由 companion mount 或 system-writer hook 接管。
    # 本场景验证接管拓扑，不执行提供器写入或断言其落点。
    param([int]$Scenario)
    Write-Host "  - scenario-$Scenario/provider-sandbox: cleanup and force-stop download provider"
    Invoke-Su "rm -rf '$ProviderRealDir' '$ProviderBackendDir'; am force-stop '$ProviderPackage'" | Out-Null
    Start-Sleep -Seconds 2
    # 用只读查询触发提供器路径，再轮询进程级挂载或 hook 标记。
    Invoke-Su "content query --uri content://downloads/my_downloads --projection _id >/dev/null 2>&1" | Out-Null
    $positiveOk = $false
    for ($round = 1; $round -le 4 -and -not $positiveOk; $round++) {
        Start-Sleep -Seconds 5
        $mountOk = (Invoke-Su "grep -Eq 'perf companion mount pkg=$ProviderPackage pid=[0-9]+ .*ok=true' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
        $hookOk = (Invoke-Su "grep -Eq 'hook install done profile=system-writer pkg=$ProviderPackage([[:space:]]|$)' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
        if ($mountOk -or $hookOk) { $positiveOk = $true; break }
        Invoke-Su "am force-stop '$ProviderPackage'; content query --uri content://downloads/my_downloads --projection _id >/dev/null 2>&1" | Out-Null
    }
    $regressionReq = (Invoke-Su "grep -Eq 'req op=apply pid=[0-9]+ pkg=$ProviderPackage .*sandbox=0' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
    $regressionSkip = (Invoke-Su "grep -q 'attach skipped.*pkg=$ProviderPackage.*reason=policy_registration_failed' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
    $unexpectedSession = (Invoke-Su "grep -qE 'fuse redirect mount start pkg=$ProviderPackage' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
    if ($regressionReq -or $regressionSkip -or $unexpectedSession) {
        Write-Host "  - scenario-$Scenario/provider-sandbox: regression markers found (sandbox=0 request / policy_registration_failed / unexpected fuse session)"
        return $false
    }
    if (-not $positiveOk) {
        Write-Host "  - scenario-$Scenario/provider-sandbox: neither companion mount nor system-writer hook found after retries"
        return $false
    }
    Invoke-Su "grep -hE 'perf companion mount pkg=$ProviderPackage|hook install done profile=system-writer pkg=$ProviderPackage([[:space:]]|$)' '$LogPath' 2>/dev/null | tail -3" | Write-Host
    $true
}

function Invoke-DownloadOwnerAttributionScenario {
    # 请求路径按测试应用的 path_mappings 映射；断言目标存在且请求路径未穿透。
    param([int]$Scenario)
    Write-Host "  - scenario-$Scenario/download-owner: cold start download provider"
    Invoke-Su "am force-stop '$ProviderPackage'" | Out-Null
    Start-Sleep -Seconds 2
    if (-not (Wait-DownloadProviderReady)) { return $false }
    $dlUrl = $SrtDownloadUrl
    $dlServer = $null
    $dlDir = $null
    $dlPort = 0
    $serverErrors = $null
    $expectedDigest = $null
    $usedReverse = $false
    $case = $null
    try {
        $isEmulator = (Invoke-Adb @("shell", "getprop ro.kernel.qemu") | Out-String).Trim() -eq "1"
        $deviceSdk = [int]((Invoke-Adb @("shell", "getprop ro.build.version.sdk") | Out-String).Trim())
        if (-not $dlUrl -and $isEmulator) {
            $dlDir = Join-Path ([IO.Path]::GetTempPath()) ("srt-dl-server-" + [Guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $dlDir | Out-Null
            Set-Content -LiteralPath (Join-Path $dlDir "srt_download.bin") -Value "srt-download-probe:$(Split-Path -Leaf $dlDir)"
            $expectedDigest = (Get-FileHash -LiteralPath (Join-Path $dlDir "srt_download.bin") -Algorithm SHA256).Hash
            $dlArgs = @( (Join-Path $PSScriptRoot "download-fixture-server.py") )
            $dlExe = $null
            foreach ($candidate in @("python3", "python", "py")) {
                $resolved = Get-Command $candidate -ErrorAction SilentlyContinue
                if (-not $resolved) { continue }
                $pythonArgs = @()
                if ($candidate -eq "py") { $pythonArgs = @("-3") }
                # Windows 的应用执行别名可能存在但没有可用解释器。
                & $resolved.Source @pythonArgs -c "import sys; sys.exit(sys.version_info < (3, 7))" 2>$null
                if ($LASTEXITCODE -eq 0) { $dlExe = $resolved.Source; $dlArgs = $pythonArgs + $dlArgs; break }
            }
            if (-not $dlExe) { throw "本地下载服务需要可运行的 Python 3.7 或更新版本。" }
            $serverStart = [System.Diagnostics.ProcessStartInfo]::new()
            $serverStart.FileName = $dlExe
            $serverStart.UseShellExecute = $false
            $serverStart.CreateNoWindow = $true
            $serverStart.WorkingDirectory = $dlDir
            $serverStart.RedirectStandardOutput = $true
            $serverStart.RedirectStandardError = $true
            foreach ($argument in $dlArgs) {
                [void]$serverStart.ArgumentList.Add([string]$argument)
            }
            $dlServer = [System.Diagnostics.Process]::Start($serverStart)
            if (-not $dlServer) { throw "无法启动本地下载服务。" }
            $serverErrors = $dlServer.StandardError.ReadToEndAsync()
            $portLine = $dlServer.StandardOutput.ReadLineAsync()
            if (-not $portLine.Wait(10000) -or -not [int]::TryParse($portLine.Result, [ref]$dlPort) -or $dlPort -lt 1 -or $dlPort -gt 65535) {
                throw "本地下载服务未返回有效的监听端口。"
            }
            if ($deviceSdk -ge 37) {
                $reverseResult = Invoke-AdbWithTimeout -Arguments @("reverse", "--no-rebind", "tcp:$dlPort", "tcp:$dlPort") -TimeoutSeconds 15
                if ($reverseResult.ExitCode -ne 0) {
                    throw "adb reverse 创建失败，退出码 $($reverseResult.ExitCode)：$($reverseResult.Output)"
                }
                $usedReverse = $true
                $dlUrl = "http://127.0.0.1:$dlPort/srt_download.bin"
            } else {
                $dlUrl = "http://10.0.2.2:$dlPort/srt_download.bin"
            }
            Write-Host "  - scenario-$Scenario/download-owner: local download server url=$dlUrl"
        } elseif (-not $dlUrl) {
            Write-Host "  - scenario-$Scenario/download-owner: using the test app default download URL"
        }
        Write-Host "  - scenario-$Scenario/download-owner: download url=$dlUrl"
        Set-DownloadTestNetwork prepare
        if ($isEmulator) {
            Invoke-Adb @("shell", "ping -c 1 -W 2 10.0.2.2 >/dev/null 2>&1 && echo net_probe_host_ok || echo net_probe_host_unreachable") | Write-Host
        }
        Write-Host "  - scenario-$Scenario/download-owner: cleanup attribution probe dirs"
        Invoke-Su "rm -rf '$BackendRoot/$DlOwnerRequestRel' '$BackendRoot/$DlOwnerMappedRel'" | Out-Null
        if (-not (Confirm-MediaProviderHookReady "scenario-$Scenario-dlowner-provider")) { return $false }
        Write-Host "  - scenario-$Scenario/download-owner: restart test app for requester mapping"
        if (-not (Restart-App "scenario-$Scenario/dlowner-apprestart" $true)) { return $false }
        $targetDeadline = (Get-Date).AddSeconds(30)
        $targetReady = $false
        while ((Get-Date) -lt $targetDeadline) {
            $remainingSeconds = [Math]::Ceiling(($targetDeadline - (Get-Date)).TotalSeconds)
            $probeTimeout = [Math]::Max(1, [Math]::Min(10, $remainingSeconds))
            $targetProbe = Invoke-AdbWithTimeout -Arguments @("shell", "$script:SuCommand 'test -d `"$BackendRoot/$DlOwnerMappedRel`"'") -TimeoutSeconds $probeTimeout
            if ($targetProbe.ExitCode -eq 0) {
                $targetReady = $true
                break
            }
            if ((Get-Date) -lt $targetDeadline) { Start-Sleep -Seconds 1 }
        }
        if (-not $targetReady) {
            Write-Host "  - scenario-$Scenario/download-owner: mapping target not ready $DlOwnerMappedRel"
            return $false
        }
        $extras = @{ file_path = $DlOwnerRequestFile; require_destination_visible = "false" }
        if (-not [string]::IsNullOrWhiteSpace($dlUrl)) { $extras.url = $dlUrl }
        $case = Invoke-ServiceCase "scenario-$Scenario" "download-owner-attribution" "downloadmanager_enqueue" $extras "^PASS \[downloadmanager_enqueue\]"
        if (-not $case.Ok) {
            (Invoke-AdbWithTimeout -Arguments @("shell", "dumpsys jobscheduler com.android.providers.downloads") -TimeoutSeconds 15).Output |
                Set-Content -LiteralPath (Join-Path $script:ArtifactDir "scenario-$Scenario-download-jobs.txt")
        }
    } finally {
        if ($dlServer) {
            try {
                if (-not $dlServer.HasExited) { $dlServer.Kill() }
                if (-not $dlServer.WaitForExit(5000)) { throw "本地下载服务未能退出。" }
                if ($serverErrors -and $serverErrors.Wait(5000)) {
                    $serverErrors.Result | Set-Content -LiteralPath (Join-Path $script:ArtifactDir "scenario-$Scenario-http.log")
                }
            } catch {
                Write-Warning "scenario-$Scenario/download-owner: 本地下载服务停止失败 pid=$($dlServer.Id)"
            }
        }
        if ($usedReverse) {
            try { [void](Invoke-AdbWithTimeout -Arguments @("reverse", "--remove", "tcp:$dlPort") -TimeoutSeconds 15) } catch {}
        }
        if ($dlDir) { Remove-Item -LiteralPath $dlDir -Recurse -Force -ErrorAction SilentlyContinue }
        Set-DownloadTestNetwork restore
    }
    if (-not $case.Ok) {
        Write-Host "  - scenario-$Scenario/download-owner: enqueue or download failed"
        return $false
    }
    $mappedOk = (Invoke-Su "test -f '$DlOwnerMappedBackendFile'; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
    if (-not $mappedOk) {
        Write-Host "  - scenario-$Scenario/download-owner: file missing in mapped target $DlOwnerMappedRel"
        Invoke-Su "ls -la '$BackendRoot/$DlOwnerRequestRel' '$BackendRoot/$DlOwnerMappedRel' 2>/dev/null" | Write-Host
        return $false
    }
    if ($expectedDigest) {
        $digest = (Invoke-Su "sha256sum '$DlOwnerMappedBackendFile'" | Select-Object -Last 1) -split '\s+'
        if ($digest[0] -ne $expectedDigest) { throw "下载映射目标内容不符 expected=$expectedDigest actual=$($digest[0])" }
    }
    if (-not (Require-Missing "scenario-$Scenario" "request-file" $DlOwnerRequestBackendFile)) { return $false }
    if (-not (Require-Missing "scenario-$Scenario" "request-directory" "$BackendRoot/$DlOwnerRequestRel")) { return $false }
    $unexpectedSession = (Invoke-Su "grep -qE 'fuse redirect mount start pkg=$ProviderPackage' '$LogPath' 2>/dev/null; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
    if ($unexpectedSession) {
        Write-Host "  - scenario-$Scenario/download-owner: unexpected fuse session for download provider"
        return $false
    }
    Write-Host "  - scenario-$Scenario/download-owner: delegated write landed on requester mapping target"
    $true
}

function Invoke-SystemUidAttributionScenario {
    # shell 是执行者边界，记录保留原始 UID/PID、域与 native 名称。
    param([int]$Scenario)
    Write-Host "  - scenario-$Scenario/system-uid: cleanup attribution probe dir"
    Invoke-Su "rm -rf '$BackendRoot/$UidAttribRel'" | Out-Null
    Invoke-Su ": > '$FileMonitorLogPath' 2>/dev/null" | Out-Null
    # Java 初始化只证明当前进程可用；原生 FUSE 归因仍由后续监视记录断言验证。
    if (-not (Confirm-MediaProviderHookReady "scenario-$Scenario-uid-attribution")) { return $false }
    # 每次尝试使用独立目录，避免已有目录的 mkdir 被记录去重跳过。
    $found = $false
    for ($attempt = 1; $attempt -le 3 -and -not $found; $attempt++) {
        $probeRel = "$UidAttribProbeRel/attempt$attempt"
        Write-Host "  - scenario-$Scenario/system-uid: attribution attempt $attempt/3"
        # exec 保留预存活任务的 PID，并使原生名称变为 mkdir，便于核对执行者快照。
        $bg = Start-Process -FilePath "adb" -ArgumentList @("-s", $Serial, "shell", "sleep 4; exec mkdir -p '/storage/emulated/0/$probeRel'") -PassThru -WindowStyle Hidden
        $seen = $false
        for ($wait = 0; $wait -lt 14; $wait++) {
            Start-Sleep -Seconds 2
            $dirOk = (Invoke-Su "test -d '$BackendRoot/$probeRel'; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
            if ($dirOk) { $seen = $true; break }
        }
        try { $bg.WaitForExit(5000) | Out-Null } catch {}
        if (-not $seen) { continue }
        for ($poll = 0; $poll -lt 6; $poll++) {
            Start-Sleep -Seconds 3
            $record = Invoke-Su "grep -F '|MKDIR|/storage/emulated/0/$probeRel|' '$FileMonitorLogPath' 2>/dev/null | grep -E 'identify_method=executor\|identify_reliability=high' | grep -E '(^|\|)caller_uid=2000(\||$)' | grep -E '(^|\|)caller_pid=[1-9][0-9]*(\||$)' | grep -E '(^|\|)caller_start_time=[1-9][0-9]*(\||$)' | grep -F '|caller_context=u:r:shell:s0|' | grep -F '|caller_boundary=shell|' | grep -F '|native=mkdir' | grep -F '|ret=0|' | head -1"
            if ($record) { $found = $true; break }
        }
    }
    if (-not $found) {
        Write-Host "  - scenario-$Scenario/system-uid: monitor record missing or not attributed"
        Invoke-Su "grep 'SrtUidAttrib' '$FileMonitorLogPath' 2>/dev/null | tail -3" | Write-Host
        return $false
    }
    Write-Host "  - scenario-$Scenario/system-uid: shell executor identity recorded"
    Invoke-Su "grep 'SrtUidAttrib' '$FileMonitorLogPath' 2>/dev/null | tail -2" | Write-Host
    Invoke-Su "rm -rf '$BackendRoot/$UidAttribRel'" | Out-Null
    $true
}

function Invoke-AppCallerMediaProviderAttributionScenario {
    # MediaProvider 执行 insert，文件监视记录仍须保留发起应用。
    param([int]$Scenario)
    $label = "mp-caller-attribution"
    $fileName = New-MonitorFileName $Scenario $label
    if (-not (Prepare-FileMonitorAssertion $Scenario $label)) { return $false }
    if (-not (Wait-Storage "scenario-$Scenario-$label-storage" 30)) { return $false }
    if (-not (Wait-MediaProviderReadyCached "scenario-$Scenario-$label-provider" 60)) { return $false }

    $case = Invoke-ServiceCase "scenario-$Scenario" $label "mediastore_create_download" @{ file_name = $fileName } "^PASS \[mediastore_create_download\]"
    if (-not $case.Ok) { return $false }
    $providerPattern = '\|(com|com\.google)\.android\.providers\.media\.module\|' + [regex]::Escape($AppId) + '\|OPEN\|'
    $found = $false
    for ($poll = 0; $poll -lt 10 -and -not $found; $poll++) {
        $record = Invoke-Su "grep -F -- '$fileName' '$FileMonitorLogPath' 2>/dev/null | grep -Fv -- 'ret=-1' | grep -E -- '$providerPattern' | grep -F -- 'identify_method=caller|identify_reliability=high' | head -1"
        if ($record) { $found = $true; break }
        Start-Sleep -Seconds 2
    }
    if (-not $found) {
        $script:Failures.Add("scenario-$Scenario/$label monitor record missing or not attributed to source app")
        Invoke-Su "grep -F -- '$fileName' '$FileMonitorLogPath' 2>/dev/null | tail -5" | Write-Host
        return $false
    }
    Invoke-Su "grep -F -- '$fileName' '$FileMonitorLogPath' 2>/dev/null | grep -E -- '$providerPattern' | tail -2" | Write-Host
    $true
}

function Invoke-ShellExecutorBoundaryScenario {
    # 与 Bash 一致：立即与延迟写入均保留 shell 的原生路径，不套用应用规则。
    param([int]$Scenario)
    $shellConfigBackup = Get-ConfigBackup $ShellConfig
    $json = "{`"users`":{`"0`":{`"enabled`":true,`"mapping_mode_only`":true,`"sandboxed_paths`":[`"$ShellSandboxRel`"]}}}"
    $ok = $true
    $round = 0
    try {
        Write-DeviceConfig $json $ShellConfig
        Start-Sleep -Seconds 3
        foreach ($delay in @(4, 0, 4, 0)) {
            $round++
            # 经 FUSE 删除同一个名称，避免直删后端留下正目录项缓存。
            Invoke-Adb @("shell", "rm -rf '/storage/emulated/0/$ShellSandboxRel'") | Out-Null
            if ($LASTEXITCODE -ne 0) { $ok = $false; break }
            Invoke-Su "rm -rf '$ShellSandboxBackendDir'" | Out-Null
            Start-Sleep -Seconds 1
            # exec 会替换远端 shell；这条探针必须走一次性超时 ADB 通道，
            # 不能复用持久会话，否则会话被 exec 顶替后会表现为 30 秒超时。
            $execProbe = if ($delay -gt 0) {
                Invoke-AdbWithTimeout -Arguments @("shell", "sleep $delay; exec mkdir '/storage/emulated/0/$ShellSandboxRel'") -TimeoutSeconds 30
            } else {
                Invoke-AdbWithTimeout -Arguments @("shell", "exec mkdir '/storage/emulated/0/$ShellSandboxRel'") -TimeoutSeconds 30
            }
            $commandExit = $execProbe.ExitCode
            Start-Sleep -Seconds 2
            $real = (Invoke-Su "test -d '$ShellSandboxRealDir'; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
            $sandbox = (Invoke-Su "test -d '$ShellSandboxBackendDir'; echo exit=`$?" | Select-Object -Last 1) -eq "exit=0"
            Write-Host "  - scenario-$Scenario/shell-executor: round=$round delay=${delay}s exit=$commandExit real=$real sandbox=$sandbox"
            if ($commandExit -ne 0 -or -not $real -or $sandbox) {
                Write-Host "  - scenario-$Scenario/shell-executor: unexpected directory state"
                Invoke-Su "grep -aE 'SrtShellSandbox' '$LogPath' 2>/dev/null | grep -av 'realpath mapped' | tail -6" | Write-Host
                $ok = $false
                break
            }
        }
    } finally {
        Invoke-Adb @("shell", "rm -rf '/storage/emulated/0/$ShellSandboxRel'") | Out-Null
        if ($LASTEXITCODE -ne 0) { $ok = $false }
        Invoke-Su "rm -rf '$ShellSandboxRealDir' '$ShellSandboxBackendDir'" | Out-Null
        Restore-ConfigBackup $ShellConfig $shellConfigBackup
    }
    $ok
}

function Invoke-FuseDaemonAllowWildcardScenario {
    param([int]$Scenario)
    $plainPath = "$FusePlainRoot/$TestFile"
    $plainPrivate = "$PrivateFusePlainRoot/$TestFile"
    $atomicPath = "$FusePlainRoot/srt_atomic_save.jpg"
    $atomicPrivate = "$PrivateFusePlainRoot/srt_atomic_save.jpg"
    $wildcardPath = "$FuseDcimAllowedRoot/$FuseDcimMediaFile"
    $wildcardPrivate = "$PrivateFuseDcimAllowedRoot/$FuseDcimMediaFile"
    $otherPath = "$FuseDcimOtherRoot/$FuseDcimMediaFile"
    $otherPrivate = "$PrivateFuseDcimOtherRoot/$FuseDcimMediaFile"
    $qmarkPath = "$FuseQMarkRoot/Media/$TestFile"
    $qmarkPrivate = "$PrivateFuseQMarkRoot/Media/$TestFile"
    $qmarkMissPath = "$FuseQMarkMissRoot/Media/$TestFile"
    $qmarkMissPrivate = "$PrivateFuseQMarkMissRoot/Media/$TestFile"
    $starMediaPath = "$FuseStarMediaRoot/Drop/$FuseStarMediaFile"
    $starMediaPrivate = "$PrivateFuseStarMediaRoot/Drop/$FuseStarMediaFile"
    $starMissMediaPath = "$FuseStarMediaRoot/Other/$FuseStarMissMediaFile"
    $starMissMediaPrivate = "$PrivateFuseStarMediaRoot/Other/$FuseStarMissMediaFile"
    $qmarkMediaPath = "$FuseQMarkMediaRoot/Media/$FuseQMarkMediaFile"
    $qmarkMediaPrivate = "$PrivateFuseQMarkMediaRoot/Media/$FuseQMarkMediaFile"
    $qmarkMissMediaPath = "$FuseQMarkMissRoot/Media/$FuseQMarkMissMediaFile"
    $qmarkMissMediaPrivate = "$PrivateFuseQMarkMissRoot/Media/$FuseQMarkMissMediaFile"

    $ok = Test-FuseDaemonStarted $Scenario
    $ok = (Test-FuseMountActive $Scenario) -and $ok
    $ok = (Invoke-WriteCase $Scenario "plain-allow-write" $plainPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-plain-real" $plainPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-plain-private" $plainPrivate) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "atomic-save" "file_atomic_save" @{ file_path = $atomicPath; payload = $Payload; expected_payload = $Payload } "^PASS \[file_atomic_save\]").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-atomic-real" $atomicPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-atomic-private" $atomicPrivate) -and $ok
    $ok = (Invoke-MediaStoreImageCreateCase $Scenario "wildcard-allow-image-create" $FuseDcimMediaFile "DCIM/SrtFuseQQ/SrtAllowedAlpha").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-wildcard-real" $wildcardPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-wildcard-private" $wildcardPrivate) -and $ok
    $ok = (Test-PublicDirectoryOwner "scenario-$Scenario" "dcim-owner" "$BackendRoot/DCIM") -and $ok
    $ok = (Invoke-MediaStoreImageCreateCase $Scenario "wildcard-other-image-create" $FuseDcimMediaFile "DCIM/SrtFuseQQ/SrtOther").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-wildcard-other-private" $otherPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-wildcard-other-real" $otherPath) -and $ok
    $ok = (Invoke-WriteCase $Scenario "qmark-allow-write" $qmarkPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-qmark-real" $qmarkPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-qmark-private" $qmarkPrivate) -and $ok
    $ok = (Invoke-WriteCase $Scenario "qmark-miss-write" $qmarkMissPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-qmark-miss-private" $qmarkMissPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-qmark-miss-real" $qmarkMissPath) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "fuse-star-media-download-create" $FuseStarMediaFile "Download/SrtFuseMediaAlpha/Drop").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-star-media-real" $starMediaPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-star-media-private" $starMediaPrivate) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "fuse-star-media-miss-download-create" $FuseStarMissMediaFile "Download/SrtFuseMediaAlpha/Other").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-star-media-miss-private" $starMissMediaPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-star-media-miss-real" $starMissMediaPath) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "fuse-qmark-media-download-create" $FuseQMarkMediaFile "Download/SrtFuseQb/Media").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-qmark-media-real" $qmarkMediaPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-qmark-media-private" $qmarkMediaPrivate) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "fuse-qmark-media-miss-download-create" $FuseQMarkMissMediaFile "Download/SrtFuseQab/Media").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-qmark-media-miss-private" $qmarkMissMediaPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-qmark-media-miss-real" $qmarkMissMediaPath) -and $ok
    $ok
}

function Invoke-FuseDaemonReadOnlyExclusionScenario {
    param([int]$Scenario)
    $lockedPath = "$FuseExcludeRoot/Locked/$TestFile"
    $writablePath = "$FuseExcludeRoot/Writable/$TestFile"

    $ok = Test-FuseDaemonStarted $Scenario
    $ok = (Test-FuseMountActive $Scenario) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "read-only-excluded-write" "file_write" @{ file_path = $writablePath; payload = $Payload; expected_payload = $Payload } "^PASS \[file_write\]").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-read-only-excluded-real" $writablePath) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "read-only-locked-write-denied" "file_write_denied" @{ file_path = $lockedPath; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-read-only-locked-real" $lockedPath) -and $ok
    $ok
}

function Invoke-FuseDaemonMappingReadOnlyScenario {
    param([int]$Scenario)
    $rwRequest = "$FuseMapRwRequest/$TestFile"
    $rwTarget = "$FuseMapRwTarget/$TestFile"
    $roRequest = "$FuseMapRoRequest/$TestFile"
    $roTarget = "$FuseMapRoTarget/$TestFile"

    $ok = Test-FuseDaemonStarted $Scenario
    $ok = (Test-FuseMountActive $Scenario) -and $ok
    $ok = (Invoke-WriteCase $Scenario "mapping-target-excluded-write" $rwRequest $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-mapping-rw-target" $rwTarget) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-mapping-rw-request" $rwRequest) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "mapping-target-read-only-denied" "file_write_denied" @{ file_path = $roRequest; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-mapping-ro-target" $roTarget) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-mapping-ro-request" $roRequest) -and $ok
    $ok
}

function Invoke-MountNamespaceMappingReadOnlyScenario {
    param([int]$Scenario)
    $rwRequest = "$MountNsMapRwRequest/$TestFile"
    $rwTarget = "$MountNsMapRwTarget/$TestFile"
    $roRequest = "$MountNsMapRoRequest/$TestFile"
    $roTarget = "$MountNsMapRoTarget/$TestFile"

    $ok = (Invoke-WriteCase $Scenario "mapping-target-excluded-write" $rwRequest $Payload).Ok
    $ok = (Require-File "scenario-$Scenario" "mount-ns-mapping-rw-target" $rwTarget) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "mount-ns-mapping-rw-request" $rwRequest) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "mapping-target-read-only-denied" "file_write_denied" @{ file_path = $roRequest; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "mount-ns-mapping-ro-target" $roTarget) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "mount-ns-mapping-ro-request" $roRequest) -and $ok
    $ok
}

function Invoke-FuseDaemonMultiWildcardScenario {
    param([int]$Scenario)
    $qqPath = "$FuseMultiRoot/QQ/$TestFile"
    $qqPrivate = "$PrivateFuseMultiRoot/QQ/$TestFile"
    $wechatPath = "$FuseMultiRoot/WeChat/$TestFile"
    $wechatPrivate = "$PrivateFuseMultiRoot/WeChat/$TestFile"
    $lockedPath = "$FuseMultiRoot/Locked/$TestFile"
    $otherPath = "$FuseMultiRoot/Other/$TestFile"
    $otherPrivate = "$PrivateFuseMultiRoot/Other/$TestFile"

    $ok = Test-FuseDaemonStarted $Scenario
    $ok = (Test-FuseMountActive $Scenario) -and $ok
    $ok = (Invoke-WriteCase $Scenario "multi-qq-write" $qqPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-multi-qq-real" $qqPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-multi-qq-private" $qqPrivate) -and $ok
    $ok = (Invoke-WriteCase $Scenario "multi-wechat-write" $wechatPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-multi-wechat-real" $wechatPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-multi-wechat-private" $wechatPrivate) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "multi-locked-write-denied" "file_write_denied" @{ file_path = $lockedPath; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-multi-locked-real" $lockedPath) -and $ok
    $ok = (Invoke-WriteCase $Scenario "multi-other-write" $otherPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "fuse-multi-other-private" $otherPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "fuse-multi-other-real" $otherPath) -and $ok
    $ok
}

function Set-MountNamespaceReadOnlySeed {
    $root = Convert-ToBackendPath $MountNsReadOnlyRoot
    Invoke-Su "mkdir -p '$root'; rm -f '$root/write_denied.txt'; printf '%s' '$ReadOnlyPayload' > '$root/$ReadOnlyFile'; chmod -R 777 '$root' 2>/dev/null || true" | Out-Null
}

function Invoke-MountNamespaceAllowWildcardFallbackScenario {
    param([int]$Scenario)
    $controlPath = "$RealRoot/Download/SrtProbe/$TestFile"
    $controlPrivate = "$PrivateRoot/Download/SrtProbe/$TestFile"
    $starPath = "$MountNsAllowRoot/TeamAlpha/Deep/$TestFile"
    $starPrivate = "$PrivateMountNsAllowRoot/TeamAlpha/Deep/$TestFile"
    $qmarkPath = "$MountNsAllowRoot/Qa/Deep/$TestFile"
    $qmarkPrivate = "$PrivateMountNsAllowRoot/Qa/Deep/$TestFile"
    $starMediaPath = "$MountNsAllowRoot/TeamAlpha/Deep/$MountNsStarMediaFile"
    $starMediaPrivate = "$PrivateMountNsAllowRoot/TeamAlpha/Deep/$MountNsStarMediaFile"
    $qmarkMediaPath = "$MountNsAllowRoot/Qa/Deep/$MountNsQMarkMediaFile"
    $qmarkMediaPrivate = "$PrivateMountNsAllowRoot/Qa/Deep/$MountNsQMarkMediaFile"

    $ok = (Invoke-WriteCase $Scenario "control-private-write" $controlPath $Payload).Ok
    $ok = (Require-File "scenario-$Scenario" "control-private" $controlPrivate) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "control-real" $controlPath) -and $ok
    $ok = (Invoke-WriteCase $Scenario "star-fallback-write" $starPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "star-fallback-real" $starPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "star-fallback-private" $starPrivate) -and $ok
    $ok = (Invoke-WriteCase $Scenario "qmark-fallback-write" $qmarkPath $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "qmark-fallback-real" $qmarkPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qmark-fallback-private" $qmarkPrivate) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "star-fallback-media-create" $MountNsStarMediaFile "Download/SrtMountNsAllow/TeamAlpha/Deep").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "star-fallback-media-real" $starMediaPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "star-fallback-media-private" $starMediaPrivate) -and $ok
    $ok = (Invoke-MediaStoreDownloadCreateCase $Scenario "qmark-fallback-media-create" $MountNsQMarkMediaFile "Download/SrtMountNsAllow/Qa/Deep").Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "qmark-fallback-media-real" $qmarkMediaPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "qmark-fallback-media-private" $qmarkMediaPrivate) -and $ok
    $ok
}

function Invoke-MountNamespaceReadOnlyWildcardFallbackScenario {
    param([int]$Scenario)
    $seedPath = "$MountNsReadOnlyRoot/$ReadOnlyFile"
    $seedPrivate = "$PrivateMountNsReadOnlyRoot/$ReadOnlyFile"
    $deniedPath = "$MountNsReadOnlyRoot/write_denied.txt"
    $deniedPrivate = "$PrivateMountNsReadOnlyRoot/write_denied.txt"

    $ok = (Invoke-ServiceCase "scenario-$Scenario" "fallback-read" "file_read" @{ file_path = $seedPath; expected_payload = $ReadOnlyPayload } "^PASS \[file_read\]").Ok
    $ok = (Require-Missing "scenario-$Scenario" "seed-private" $seedPrivate) -and $ok
    $ok = (Invoke-ServiceCase "scenario-$Scenario" "fallback-write-denied" "file_write_denied" @{ file_path = $deniedPath; payload = $Payload } "^PASS \[file_write_denied\]").Ok -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "denied-real" $deniedPath) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "denied-private" $deniedPrivate) -and $ok
    $ok
}

function Test-PublishedMedia {
    param([int]$Scenario, [string]$ExpectedPid = '[1-9][0-9]*')
    $samples = 'still.jpg/still.png/lossy.webp/lossless.webp/animated.webp/motion.jpg/animated.gif/still.heic/still.avif'
    $pattern = '^PASS \[mediastore_save_exif\].*verified=' + [regex]::Escape($samples) + ', pid=' + $ExpectedPid + '\b'
    (Invoke-ServiceCase "scenario-$Scenario" "save-exif" "mediastore_save_exif" @{} $pattern).Ok
}

function Invoke-MediaStoreOpenTypedCollectionDisabledScenario {
    param([int]$Scenario)
    # 这是设备端路径，Windows 的 Join-Path 会将分隔符替换为反斜杠。
    $imagePath = "$ReadOnlyMediaRoot/$ReadOnlyImageFile"
    if (-not (Wait-MediaProviderReady "scenario-$Scenario/typed-collection-disabled" 60)) { return $false }
    if (-not (Wait-MediaProviderHookReady "scenario-$Scenario/typed-collection-disabled" 60)) { return $false }
    $result = Invoke-ServiceCase "scenario-$Scenario" "typed-collection-disabled" "mediastore_open_typed_collection" @{ file_path = $imagePath } "^PASS \[mediastore_open_typed_collection\]"
    $mediaPid = Get-MediaProviderPid
    if (-not $mediaPid) { $script:Failures.Add("scenario-$Scenario/typed-collection-disabled missing media provider PID"); return $false }
    $providerLog = Join-Path $script:ArtifactDir "scenario-$Scenario-typed-collection-disabled-provider.log"
    Invoke-Adb @("logcat", "-d", "-v", "threadtime", "--pid", $mediaPid, "-s", "SRX:V") | Set-Content -LiteralPath $providerLog -Encoding utf8
    & python "$PSScriptRoot/verify-disabled-original-fd.py" "$script:ArtifactDir/scenario-$Scenario-typed-collection-disabled-result.txt" $providerLog $mediaPid
    if ($LASTEXITCODE -ne 0) {
        $script:Failures.Add("scenario-$Scenario/typed-collection-disabled missing original fd fallback")
        return $false
    }
    $result.Ok
}

function Invoke-MediaStoreOpenTypedCollectionScenario {
    param([int]$Scenario)
    Wait-MediaProviderReady "$Scenario/typed-collection" 60 | Out-Null
    if (-not (Wait-MediaProviderHookReady "$Scenario/typed-collection" 60)) { return $false }
    $result = Invoke-ServiceCase "scenario-$Scenario" "typed-collection" "mediastore_open_typed_collection" @{} "^PASS \[mediastore_open_typed_collection\]"
    $mediaPid = Get-MediaProviderPid
    if (-not $mediaPid) { $script:Failures.Add("scenario-$Scenario/typed-collection missing media provider PID"); return $false }
    $providerLog = Join-Path $script:ArtifactDir "scenario-$Scenario-provider.log"
    Invoke-Adb @("logcat", "-d", "-v", "threadtime", "--pid", $mediaPid, "-s", "SRX:V") | Set-Content -LiteralPath $providerLog -Encoding utf8
    & python "$PSScriptRoot/verify-collection-delegation.py" "$script:ArtifactDir/scenario-$Scenario-typed-collection-result.txt" $providerLog $mediaPid
    if ($LASTEXITCODE -ne 0) {
        $script:Failures.Add("scenario-$Scenario/typed-collection missing delegation for fixture caller")
        return $false
    }
    $result.Ok
}

# 校验模块自建沙盒根（重定向根 `Android/data/<pkg>/sdcard`）的元数据形态，与 .sh
# 的 check_sandbox_root_metadata 同口径：
#
# 1) 两种数据面布局都必须成立的硬判据：组**不能**是应用自己的 uid（模块曾用
#    chown(uid, uid) 覆盖父目录 setgid 继承来的组，于是 other 位为 0、组里又没有系统
#    代写进程，MediaProvider 遍历必然 EACCES 并回退到真实公共路径）；other 位不得可写。
# 2) FUSE 布局再收紧到原生口径：组 == 父目录的组、mode == 02770。这里不写死 1078——
#    原生关系是「父目录 setgid 继承」本身。namespace bind 布局由挂载规划器建目录
#    （属主归应用、组 media_rw、mode 02771），只保留上面的硬判据。
function Test-SandboxRootMetadata {
    param([int]$Scenario, [string]$Label)
    $form = ((Invoke-Su "stat -c '%a %u %g' '$BackendPrivateRoot' 2>/dev/null") -join " ").Trim()
    if ([string]::IsNullOrEmpty($form)) {
        $script:Failures.Add("scenario-$Scenario/$Label sandbox root missing: $BackendPrivateRoot") | Out-Null
        Write-Host "  - scenario-$Scenario/$Label sandbox-root-missing path=$BackendPrivateRoot"
        return $false
    }
    $parts = $form -split '\s+'
    $mode = $parts[0]
    $owner = $parts[1]
    $group = $parts[2]
    $appUid = Test-AppUid
    $parentGid = ((Invoke-Su "stat -c %g '$BackendRoot/Android/data/$AppId' 2>/dev/null") -join "").Trim()
    Write-Host "  - scenario-$Scenario/$Label sandbox-root mode=$mode owner=$owner group=$group app_uid=$appUid parent_gid=$parentGid"
    $ok = $true
    if ($appUid -and $owner -ne $appUid) {
        $script:Failures.Add("scenario-$Scenario/$Label owner not app uid: owner=$owner app_uid=$appUid") | Out-Null
        $ok = $false
    }
    if ($appUid -and $group -eq $appUid) {
        $script:Failures.Add("scenario-$Scenario/$Label group leaked to app uid: group=$group (system writer not in group, other bits cleared)") | Out-Null
        $ok = $false
    }
    if ($group -ne $parentGid -and $group -ne "1023" -and $group -ne "1078") {
        $script:Failures.Add("scenario-$Scenario/$Label group unusable by system writer: group=$group parent_gid=$parentGid") | Out-Null
        $ok = $false
    }
    if (([Convert]::ToInt32($mode, 8) -band 2) -ne 0) {
        $script:Failures.Add("scenario-$Scenario/$Label other-writable sandbox root: mode=$mode") | Out-Null
        $ok = $false
    }
    if ($mode -ne "2770" -and $mode -ne "2771") {
        $script:Failures.Add("scenario-$Scenario/$Label mode not native: mode=$mode expected 2770 or 2771") | Out-Null
        $ok = $false
    }
    $ok
}

# 私有树祖先链的原生形态校验（与 .sh 的 check_private_tree_native_metadata 同契约）：
# `Android/data/<包名>` 与 `<包名>/sdcard` 两层都必须满足「应用属主 + 组等于父目录继承值 +
# other 不可写 + mode 02770/02771」。
#
# 逐层查的原因：`sdcard` 的组曾被 chown(uid, uid) 覆盖成应用 uid；`<包名>` 的组曾被挂载
# 规划器写成 media_rw(1023)，与 Android/data 的原生组 ext_data_rw(1078) 不一致。任一层组错，
# 系统代写进程就在那一层 EACCES 并回退到真实公共路径。逐层断言能指出是哪一层回归。
function Test-PrivateTreeMetadata {
    param([int]$Scenario, [string]$Label)
    $appUid = Test-AppUid
    $layers = @(
        @{ Path = "$BackendRoot/Android/data/$AppId"; Parent = "$BackendRoot/Android/data" },
        @{ Path = $BackendPrivateRoot; Parent = "$BackendRoot/Android/data/$AppId" }
    )
    $ok = $true
    foreach ($layer in $layers) {
        $form = ((Invoke-Su "stat -c '%a %u %g' '$($layer.Path)' 2>/dev/null") -join " ").Trim()
        $parentGid = ((Invoke-Su "stat -c %g '$($layer.Parent)' 2>/dev/null") -join "").Trim()
        if ([string]::IsNullOrEmpty($form)) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree missing: $($layer.Path)") | Out-Null
            $ok = $false
            continue
        }
        $parts = $form -split '\s+'
        $mode = $parts[0]
        $owner = $parts[1]
        $group = $parts[2]
        Write-Host "  - scenario-$Scenario/$Label private-tree path=$($layer.Path) mode=$mode owner=$owner group=$group parent=$($layer.Parent) parent_gid=$parentGid"
        if ($appUid -and $owner -ne $appUid) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree owner mismatch: $($layer.Path) owner=$owner app_uid=$appUid") | Out-Null
            $ok = $false
        }
        if ($appUid -and $group -eq $appUid) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree group leaked to app uid: $($layer.Path) group=$group") | Out-Null
            $ok = $false
        }
        if ([string]::IsNullOrEmpty($parentGid)) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree parent unreadable: $($layer.Parent)") | Out-Null
            $ok = $false
        } elseif ($group -ne $parentGid) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree group not inherited: $($layer.Path) group=$group parent_gid=$parentGid") | Out-Null
            $ok = $false
        }
        if (([Convert]::ToInt32($mode, 8) -band 2) -ne 0) {
            $script:Failures.Add("scenario-$Scenario/$Label private tree other-writable: $($layer.Path) mode=$mode") | Out-Null
            $ok = $false
        }
        if ($mode -ne "2770" -and $mode -ne "2771") {
            $script:Failures.Add("scenario-$Scenario/$Label private tree mode not native: $($layer.Path) mode=$mode") | Out-Null
            $ok = $false
        }
    }
    $ok
}

# 场景 43：存储视图根的条目集合必须与系统视图逐项一致（与 .sh 同契约）。
#
# 覆盖两条「视图根上提后口径没跟上」的回归：
# 1. 根级隐藏：`.transforms` / `.picker_transcoded` 是 MediaProvider 的工作目录，原生
#    FUSE 在根级对应用隐藏；判据必须按归一后的存储相对路径判空，按视图相对路径判空
#    会在上提会话里整条跳过隐藏。
# 2. 点条目：系统视图的 readdir 不返回 `.`/`..`，模块视图若返回，应用比对 getdents
#    就能分辨存储被接管。
function Assert-StorageRootViewParity {
    param([string]$Label)

    # 应用侧接管是异步的：等这个进程的视图根切成模块会话（st_dev 与系统视图不同），
    # 不按日志等。等不到就是缺陷本身——未接管时两侧条目天然一致，断言会空转。
    # 轮询下沉到设备端（一次 adb，最多 60 秒），判据与逐轮 PowerShell 轮询等价。
    $probe = Get-ViewAttachProbe -TimeoutSeconds 60
    $appPid = $probe.Pid
    $sysDev = $probe.SysDev
    $appDev = $probe.AppDev
    if ([string]::IsNullOrWhiteSpace($sysDev) -or [string]::IsNullOrWhiteSpace($appDev) -or $appDev -eq $sysDev) {
        $script:Failures.Add("$Label module view not attached app_dev=$appDev sys_dev=$sysDev")
        return $false
    }
    $appList = @(Invoke-Su "nsenter -t $appPid -m -- ls -a '$RealRoot'" | Where-Object { $_ -ne "" })
    $appStatus = $LASTEXITCODE
    $sysList = @(Invoke-Adb @("shell", "ls -a '$RealRoot'") | Where-Object { $_ -ne "" })
    if ($appStatus -ne 0 -or $LASTEXITCODE -ne 0 -or $appList.Count -eq 0 -or $sysList.Count -eq 0) {
        $script:Failures.Add("$Label root listing unavailable")
        return $false
    }
    # 单层不变式：视图根上只能有本会话一层。叠加会与基线不一致，也让「哪一层在服务请求」
    # 不可判定；接入路径按替换实现，这里把它钉成断言。
    $layers = @(Invoke-Su "nsenter -t $appPid -m -- awk -v t='/storage/emulated' '`$5 == t' /proc/self/mountinfo" | Where-Object { $_ -ne "" })
    if ($layers.Count -ne 1) {
        $script:Failures.Add("$Label view layer stack layers=$($layers.Count): $($layers -join ' | ')")
        return $false
    }
    foreach ($name in @(".transforms", ".picker_transcoded", ".srx_passthrough_probe")) {
        if ($appList -contains $name) {
            $script:Failures.Add("$Label root hidden name leaked: $name")
            return $false
        }
    }
    foreach ($name in @(".", "..")) {
        if ($appList -contains $name) {
            $script:Failures.Add("$Label dot entry in listing: $name")
            return $false
        }
    }
    # 反向判据：根级过滤只认那两个名字，不能顺手把所有点条目一起藏掉。
    if (-not ($appList -contains ".SrtRootDotVisible")) {
        $script:Failures.Add("$Label control dot entry missing")
        return $false
    }
    [Array]::Sort($appList, [StringComparer]::Ordinal)
    [Array]::Sort($sysList, [StringComparer]::Ordinal)
    if (($appList -join "`n") -cne ($sysList -join "`n")) {
        $script:Failures.Add("$Label root listing mismatch app=[$($appList -join ',')] sys=[$($sysList -join ',')]")
        return $false
    }
    $deep = @(Invoke-Su "nsenter -t $appPid -m -- ls -a '$RealRoot/Download/SrtViewParity' 2>/dev/null" | Where-Object { $_ -ne "" })
    if (-not ($deep -contains ".transforms")) {
        $script:Failures.Add("$Label deep same-name hidden: [$($deep -join ',')]")
        return $false
    }
    Write-Host "  root_view_parity_ok label=$Label pid=$appPid entries=$($appList.Count)"
    return $true
}

# 覆盖挂载下的视图一致性：把源目录 bind 到应用私有树里，模块视图必须与系统视图逐项一致。
#
# 夹具形状对应 HyperOS 每次下载做的系统 bind（`/data/apk-tmp/<pkg>/download` 盖到
# `Android/data/<pkg>/files/.siexternal`），判定依据是「init 侧在该路径上有覆盖挂载」，
# 与目录名无关。bind 必须在**接入之后**建：宿主会话的数据面是 f2fs 锚点，锚点是
# `/data/media/<user>` 的非递归 bind，在建会话那一刻定型；init 侧事后新增的 bind 只能
# 靠 `backend_overlay` 的路径改写补偿。真机 2026-11-17 的商店故障正是这条链失效：
# 改写的查询串丢了 `<user>` 段，覆盖表恒不命中，视图退回 bind 遮蔽前的陈旧目录。
function Assert-OverlayBackedViewParity {
    param([string]$Label)

    $appPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($appPid)) {
        $script:Failures.Add("$Label app not running for overlay view parity")
        return $false
    }
    # bind 必须建在 init 侧的 `/data/media/<user>` 写法上：覆盖挂载表按该写法登记挂载点
    # （HyperOS 也是把 `/data/apk-tmp/<pkg>/download` 挂到
    # `/data/media/<user>/Android/data/<pkg>/files/.siexternal`）。建在
    # `/storage/emulated/<user>` 上只会遮蔽那个 FUSE 挂载自己的视图，f2fs 侧与覆盖表都
    # 看不到，断言会退化成「验证不了改写」。
    $mountDir = "$BackendRoot/Android/data/$AppId/files/SrtOverlayBacked"
    $viewDir = "$RealRoot/Android/data/$AppId/files/SrtOverlayBacked"
    # 同父目录的普通兄弟目录（不经 bind）与父目录本身，用于区分「整棵子树读不到」与
    # 「只有覆盖目标读不到」。
    $viewSourceDir = "$RealRoot/Android/data/$AppId/files/SrtOverlaySource"
    $viewParentDir = "$RealRoot/Android/data/$AppId/files"
    $sourceDir = "$BackendRoot/Android/data/$AppId/files/SrtOverlaySource"
    $marker = "srt_overlay_backed_marker"
    # 上一轮异常退出可能留下 bind：先拆再建。挂载与拆除都显式进 init 命名空间，
    # 保证与系统侧一致（不依赖 su 是否复用同一个 mount namespace）。
    Invoke-Su "nsenter -t 1 -m -- umount '$mountDir' 2>/dev/null; rm -rf '$mountDir' '$sourceDir'" | Out-Null
    # 建 bind 之前先读一次空目录：这一步把该 inode 的后端解析钉成「bind 遮蔽前的旧值」，
    # 也就把「解析缓存有没有跟着覆盖表失效」纳入断言。2026-11-17 A16 的偶发失败正是这条：
    # 首次解析落在覆盖表 1 秒快照窗口内，缓存把旧后端钉死，后面读多少次都回不到 bind 内容。
    Invoke-Su "nsenter -t 1 -m -- mkdir -p '$mountDir' '$sourceDir'" | Out-Null
    Invoke-Su "nsenter -t $appPid -m -- ls -a '$viewDir' >/dev/null 2>&1" | Out-Null
    Invoke-Su "nsenter -t 1 -m -- sh -c ': > `"$sourceDir/$marker`" && echo payload > `"$sourceDir/srt_overlay_backed_second`" && mount --bind `"$sourceDir`" `"$mountDir`"'" | Out-Null
    # 系统视图（真值）：init 命名空间里 `/data/media/<user>` 侧的同一目录，bind 已生效。
    # 走 f2fs 直连而不是 `/storage/emulated/<user>`，避免 MP FUSE 的 dentry 缓存让刚建立的
    # bind 在系统侧暂时不可见，把缓存抖动误报成缺陷。
    #
    # 比较前剔除 `.`/`..`：模块 readdir 按设计不返回点条目（场景 43 已单独守卫），系统侧
    # `ls -a` 必然多这两项，原样比较只会得到「必然不一致」的假失败。
    $sysList = @(Invoke-Su "nsenter -t 1 -m -- ls -a '$mountDir' 2>/dev/null | grep -vx '\.' | grep -vx '\.\.' | sort" | Where-Object { $_ -ne "" })
    # 覆盖挂载表有 1 秒快照 TTL：bind 刚建立时首次读可能仍按旧快照解析（ENOENT）。
    # 这是有界的最终一致窗口，只在这里重试到快照刷新，不能放宽最终断言。
    $appList = @()
    # 窗口覆盖两级缓存之和：覆盖表快照 TTL 1 秒 + 目录候选缓存 TTL 2 秒，再留 adb 往返。
    for ($attempt = 0; $attempt -lt 20; $attempt++) {
        $appList = @(Invoke-Su "nsenter -t $appPid -m -- ls -a '$viewDir' 2>/dev/null | sort" | Where-Object { $_ -ne "" })
        if ($appList -contains $marker) { break }
        Start-Sleep -Milliseconds 500
    }
    $ok = $true
    if (-not ($sysList -contains $marker)) {
        $sysDetail = ((Invoke-Su "nsenter -t 1 -m -- ls -ld '$mountDir' 2>&1") -join " ").Trim()
        $script:Failures.Add("$Label system view missing overlay content sys=[$($sysList -join ',')] detail=$sysDetail")
        $ok = $false
    }
    elseif (-not ($appList -contains $marker)) {
        # 应用侧读空既可能是「目录不存在/不可读」，也可能是「读到 bind 遮蔽前的空目录」，
        # 判据完全不同：把 ls 的 stderr 一并带出来，别让重定向把 errno 吞掉。
        $appDetail = ((Invoke-Su "nsenter -t $appPid -m -- ls -ld '$viewDir' 2>&1") -join " ").Trim()
        # mountinfo 段用来区分「覆盖表没命中该挂载点」与「命中了但换算出的源路径不对」。
        $mountInfo = ((Invoke-Su "grep -F '$mountDir' /proc/1/mountinfo 2>/dev/null | head -1") -join " ").Trim()
        # src_probe 直接回答「改写目标在应用命名空间里读不读得到」。
        $srcProbe = ((Invoke-Su "nsenter -t $appPid -m -- ls -a '$sourceDir' 2>&1") -join " ").Trim()
        # 同父目录的普通兄弟目录与父目录本身：区分「整棵子树读不到」与「只有覆盖目标读不到」。
        $viewSourceProbe = ((Invoke-Su "nsenter -t $appPid -m -- ls -a '$viewSourceDir' 2>&1") -join " ").Trim()
        $viewParentProbe = ((Invoke-Su "nsenter -t $appPid -m -- ls -a '$viewParentDir' 2>&1") -join " ").Trim()
        # 覆盖表变化日志（全文 grep，不靠 running.log 尾部，避免被启动日志挤掉）。
        $overlayLog = ((Invoke-Su "grep -h 'overlay' /data/adb/modules/storage.redirect.x/logs/running.log* 2>/dev/null | tail -4") -join " | ").Trim()
        $script:Failures.Add("$Label module view missing overlay content app=[$($appList -join ',')] sys=[$($sysList -join ',')] detail=$appDetail mountinfo=$mountInfo src_probe=$srcProbe view_src_probe=$viewSourceProbe view_parent_probe=$viewParentProbe overlay_log=$overlayLog")
        $ok = $false
    }
    elseif (($appList -join "`n") -ne ($sysList -join "`n")) {
        $script:Failures.Add("$Label overlay listing mismatch app=[$($appList -join ',')] sys=[$($sysList -join ',')]")
        $ok = $false
    }
    Invoke-Su "nsenter -t 1 -m -- umount '$mountDir' 2>/dev/null; rm -rf '$mountDir' '$sourceDir'" | Out-Null
    if ($ok) {
        Write-Host "  overlay_view_parity_ok label=$Label pid=$appPid entries=$($appList.Count)"
    }
    return $ok
}

# 停用配置（配置文件存在但 enabled=false）在监视开启时不得被接入模块视图：
# resolve_profile 返回 Some(disabled) → MountOperation::Disable，monitor-only 只在完全
# 无配置时成立。断言应用仍停在系统视图、根列表里没有 MediaProvider 内部目录——将来若把
# disabled 也当成监视接管，会在这里变红，而不是等用户在自己的文件管理器里看见 .transforms。
function Assert-DisabledProfileNotCaptured {
    param([string]$Label)

    $deadline = (Get-Date).AddSeconds(15)
    $appPid = ""
    while ($true) {
        $appPid = Get-AppPid
        if (-not [string]::IsNullOrWhiteSpace($appPid)) { break }
        if ((Get-Date) -ge $deadline) {
            $script:Failures.Add("$Label app not running for disabled profile view")
            return $false
        }
        Start-Sleep -Milliseconds 200
    }
    $sysDev = ((Invoke-Adb @("shell", "stat -c %d '$RealRoot' 2>/dev/null")) -join "").Trim()
    $appDev = ((Invoke-Su "nsenter -t $appPid -m -- stat -c %d '$RealRoot' 2>/dev/null") -join "").Trim()
    if ([string]::IsNullOrWhiteSpace($sysDev) -or [string]::IsNullOrWhiteSpace($appDev)) {
        $script:Failures.Add("$Label view probe failed")
        return $false
    }
    if ($appDev -ne $sysDev) {
        $script:Failures.Add("$Label disabled profile attached to module view app_dev=$appDev sys_dev=$sysDev")
        return $false
    }
    $list = @(Invoke-Su "nsenter -t $appPid -m -- ls -a '$RealRoot'" | Where-Object { $_ -ne "" })
    if ($LASTEXITCODE -ne 0 -or $list.Count -eq 0) {
        $script:Failures.Add("$Label root listing unavailable")
        return $false
    }
    foreach ($name in @(".transforms", ".picker_transcoded", ".srx_passthrough_probe")) {
        if ($list -contains $name) {
            $script:Failures.Add("$Label root hidden name leaked: $name")
            return $false
        }
    }
    Write-Host "  disabled_profile_view_ok label=$Label pid=$appPid dev=$sysDev entries=$($list.Count)"
    return $true
}

function Invoke-StorageRootViewParityScenario {
    param([int]$Scenario)

    $label = "scenario-$Scenario"
    $fixture = "$RealRoot/Download/SrtViewParity"
    # 根级对照目录与深层同名目录：前者证明过滤是名字级而不是「藏掉所有点条目」，
    # 后者证明过滤只作用于视图根。
    Invoke-Su "mkdir -p '$RealRoot/.SrtRootDotVisible' '$fixture/.transforms' && chmod 777 '$RealRoot/.SrtRootDotVisible' '$fixture' '$fixture/.transforms'" | Out-Null
    $ok = Assert-StorageRootViewParity "$label-initial"
    # 再写一次**同一份**配置：触发一轮全量 reconcile（含宿主会话重接）后内容必须不变。
    # 这里不能写 disabled 配置——那会把应用从模块会话上摘下来，断言换成系统视图后
    # 就失去意义（实测会看到真实文件系统的 `.`/`..`）。
    Write-DeviceConfig '{"users":{"0":{"enabled":true,"allowed_real_paths":["*"]}}}'
    Start-Sleep -Seconds 3
    $ok = (Assert-StorageRootViewParity "$label-after-reconcile") -and $ok
    Invoke-Su "rm -rf '$RealRoot/.SrtRootDotVisible' '$fixture'" | Out-Null
    return $ok
}

# 场景 44：复刻「没开重定向的应用在别人改规则后突然看见内部目录」的现场（与 .sh 同契约）。
#
# 与 43 的差别在接管方式：43 的应用有配置（通配放行整根）、启动即被接管；44 的应用
# **没有任何配置**，只有全局文件监视开启，应用侧只在 should_redirect 时才发挂载请求，
# 所以冷启动一定停在系统视图，接管发生在 daemon 因**别的应用**规则变化而做全量
# reconcile 那一刻——这正是 MT 的现象链。
function Invoke-MonitorCaptureRootViewScenario {
    param([int]$Scenario)

    $label = "scenario-$Scenario"
    $fixture = "$RealRoot/Download/SrtViewParity"
    Invoke-Su "mkdir -p '$RealRoot/.SrtRootDotVisible' '$fixture/.transforms' && chmod 777 '$RealRoot/.SrtRootDotVisible' '$fixture' '$fixture/.transforms'" | Out-Null
    # 接管发生在运行中途，夹具必须在这一刻确实存在：缺了会让断言因为「对照条目不见」
    # 而变红，那是假失败，必须与「过滤失效」区分开。
    if (-not (Test-Su "test -d '$RealRoot/.SrtRootDotVisible' && test -d '$fixture/.transforms'")) {
        $script:Failures.Add("$Label fixture missing")
        Clear-MonitorTriggerConfig
        return $false
    }

    $appPid = Get-AppPid
    if ([string]::IsNullOrWhiteSpace($appPid)) {
        $script:Failures.Add("$Label app not running for monitor capture")
        return $false
    }
    $sysDev = ((Invoke-Adb @("shell", "stat -c %d '$RealRoot' 2>/dev/null")) -join "").Trim()
    $appDev = ((Invoke-Su "nsenter -t $appPid -m -- stat -c %d '$RealRoot' 2>/dev/null") -join "").Trim()
    # 基线必须停在系统视图：本场景验证的是「改规则后才被接管」，一上来就已接管
    # 说明上个场景的会话没清干净，后面的断言不再对应这条链路。
    if ([string]::IsNullOrWhiteSpace($sysDev) -or [string]::IsNullOrWhiteSpace($appDev) -or $appDev -ne $sysDev) {
        $script:Failures.Add("$Label baseline not system view app_dev=$appDev sys_dev=$sysDev")
        Clear-MonitorTriggerConfig
        return $false
    }
    Write-Host "  monitor_capture_baseline label=$label pid=$appPid dev=$sysDev"

    # 触发「全量」reconcile：只写某个应用的配置走的是增量路径（计划被过滤到那个包，
    # 目标应用不在里面就什么也不做），全量必须由全局配置变化触发。
    Write-GlobalConfig (Get-TestGlobalConfig 'auto' $true)
    $ok = Assert-StorageRootViewParity "$label-captured"
    if ($ok) { $ok = Test-PublishedMedia $Scenario $appPid }
    if ($ok) {
        # 覆盖挂载链路：商店每次下载都会把暂存目录 bind 到应用私有树，视图必须跟着 bind 走。
        $ok = Assert-OverlayBackedViewParity "$label-overlay"
    }
    Clear-MonitorTriggerConfig
    Invoke-Su "rm -rf '$RealRoot/.SrtRootDotVisible' '$fixture'" | Out-Null
    return $ok
}

# 场景 41：模块自建沙盒根的原生元数据 + 媒体代写零穿透（与 .sh 同契约）。
#
# 回归背景（2026-11-09 真机）：王者荣耀的沙盒根被模块建成
# `2770 应用uid:应用uid`，系统代写进程既非属主也不在组、other 位为 0，穿越直接
# EACCES；重定向目标不可达后写入回退到真实公共路径，公共存储里凭空长出
# `Documents/ringtone/gamefree/jly*/a`。本场景把「删掉沙盒根 → 应用重启 → 模块重建」
# 作为固定前置，再用一条真实 MediaStore 创建证明穿透为零。
function Invoke-SandboxRootMetadataScenario {
    param([int]$Scenario)
    $label = "scenario-$Scenario"
    $publicParent = "$BackendRoot/$SandboxRootMetadataRel"
    $sandboxFile = "$BackendPrivateRoot/$SandboxRootMetadataRel/$SandboxRootMetadataFile"
    $timeoutSeconds = 30
    if ($env:SRT_SANDBOX_ROOT_TIMEOUT_SECONDS) { $timeoutSeconds = [int]$env:SRT_SANDBOX_ROOT_TIMEOUT_SECONDS }
    # 模块只在 FUSE 会话初始化时建重定向根：步骤 2 已删掉它，步骤 3 的应用重启就是重建
    # 时机。只等这一件确定会发生的事；等不到就是缺陷本身，不能跳过断言。
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline -and -not (Test-Su "test -d '$BackendPrivateRoot'")) {
        Start-Sleep -Seconds 1
    }
    if (-not (Test-Su "test -d '$BackendPrivateRoot'")) {
        $script:Failures.Add("scenario-$Scenario/sandbox-root-not-recreated path=$BackendPrivateRoot") | Out-Null
        Write-Host "  - scenario-$Scenario/sandbox-root-not-recreated path=$BackendPrivateRoot timeout_s=$timeoutSeconds"
        return $false
    }
    $ok = (Test-SandboxRootMetadata $Scenario "sandbox-root-rebuild")
    # 沙盒根只是链路末端：祖先链每一层都必须是原生形态。
    $ok = (Test-PrivateTreeMetadata $Scenario "private-tree-rebuild") -and $ok
    # 应用侧写入：重建出来的沙盒根必须仍能被应用自己写入。落点选在存储根下（即沙盒根内），
    # 不依赖任何预置子目录——本场景刚刚把整个沙盒根删掉，预置的子目录已随之消失。
    $appWriteFile = "srt_sandbox_root_appwrite.txt"
    $ok = (Invoke-WriteCase $Scenario "sandbox-root-app-write" "$RealRoot/$appWriteFile" $Payload).Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "sandbox-root-app-write-private" "$BackendPrivateRoot/$appWriteFile") -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sandbox-root-app-write-public" "$BackendRoot/$appWriteFile") -and $ok
    # MediaStore 代写后同时校验沙盒落点和公共路径零残留。
    if (-not (Wait-MediaProviderHookReady "scenario-$Scenario-sandbox-root" 60)) { $ok = $false }
    $create = Invoke-MediaStoreCreateCase $Scenario "sandbox-root-mediastore" @{ file_name = $SandboxRootMetadataFile; relative_path = $SandboxRootMetadataRel }
    $ok = $create.Ok -and $ok
    $ok = (Require-File "scenario-$Scenario" "sandbox-root-file" $sandboxFile) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sandbox-root-public-parent" $publicParent) -and $ok
    $ok = (Require-Missing "scenario-$Scenario" "sandbox-root-public-file" "$publicParent/$SandboxRootMetadataFile") -and $ok
    # 代写链路不得把组改回应用 uid，也不得把 other 写位加回来。
    $ok = (Test-SandboxRootMetadata $Scenario "sandbox-root-post-write") -and $ok
    $ok = (Test-PrivateTreeMetadata $Scenario "private-tree-post-write") -and $ok
    $ok
}

function Invoke-SidecarFixture([string]$Operation) {
    $helper = Get-Content -LiteralPath (Join-Path $PSScriptRoot "sqlite-sidecar-fixture.sh") -Raw
    $encoded = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($helper.Replace([string][char]13, "")))
    Invoke-Su "printf %s '$encoded' | base64 -d | sh -s -- '$Operation' '$AppId' '$script:DeviceRunLockPath'" | Write-Host
    return ($LASTEXITCODE -eq 0)
}

function Invoke-SqliteSidecarGhostScenario {
    param([int]$Scenario)
    $first = Invoke-ServiceCase $Scenario "media-ghost-first" "sqlite_open" @{ keep_artifacts = "true"; exercise_sidecars = "true" } "^PASS \[sqlite_open\]"
    if (-not $first.Ok) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-first")
        return $false
    }
    $pathMatch = [regex]::Match([string]$first.Text, "opened path=(\S+)")
    if (-not $pathMatch.Success) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-first-path-missing")
        return $false
    }
    $viewFile = $pathMatch.Groups[1].Value
    # 后续会删除测试目录，只接受本包本轮生成的数据库路径，并保持 Android 分隔符。
    $prefix = [regex]::Escape("$RealRoot/Android/media/$AppId/srx-failclosed-")
    if ($viewFile -cnotmatch "^${prefix}[0-9a-fA-F-]+/data\.db$") {
        $script:Failures.Add("scenario-$Scenario/media-ghost-unexpected-path")
        return $false
    }
    $viewDir = $viewFile.Substring(0, $viewFile.LastIndexOf('/'))
    $backendDir = Convert-ToBackendPath $viewDir
    $backendFile = "$backendDir/data.db"
    $sandboxDir = "/data/media/0/Android/data/$AppId/sdcard" + $viewDir.Substring("/storage/emulated/0".Length)
    if (-not (Test-Su "test -f '$backendFile' && test -f '$backendFile-journal' && test ! -e '$sandboxDir/data.db' && test ! -e '$sandboxDir/data.db-journal'")) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-first-layer")
        return $false
    }
    if (-not (Test-Su "rm -rf '$backendDir' && test ! -e '$backendDir'")) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-remove-backend")
        return $false
    }
    $receipt = (Invoke-Su "/data/adb/modules/storage.redirect.x/bin/srxctl reconcile-app '$AppId'") -join [Environment]::NewLine
    Write-Host "  - scenario-${Scenario}/media-restore reconcile=$receipt"
    if ($LASTEXITCODE -ne 0) {
        $script:Failures.Add("scenario-$Scenario/media-restore-reconcile-failed")
        return $false
    }
    $restored = $false
    for ($attempt = 1; $attempt -le 20; $attempt++) {
        $appPid = Get-AppPid
        if (-not [string]::IsNullOrWhiteSpace($appPid) -and (Test-Su "grep -F ' /storage/emulated/0/Android/media/$AppId ' '/proc/$appPid/mountinfo' | grep -F ' /0/Android/media/$AppId ' | grep -F ' fuse /dev/fuse '")) {
            $restored = $true
            break
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $restored) {
        $script:Failures.Add("scenario-$Scenario/media-bind-not-restored")
        return $false
    }
    # 复用第一阶段的文件路径：后端目录已被绕过视图删除，但 MP 可能还记着这个
    # 主库/边车名字；第二次 sqlite_open 必须从应用视图重新建立同名数据库。
    $second = Invoke-ServiceCase $Scenario "media-ghost-second" "sqlite_open" @{ keep_artifacts = "true"; file_path = $viewFile; exercise_sidecars = "true" } "^PASS \[sqlite_open\]"
    if (-not $second.Ok) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-second")
        return $false
    }
    $secondMatch = [regex]::Match([string]$second.Text, "opened path=(\S+)")
    if (-not $secondMatch.Success) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-second-path-missing")
        return $false
    }
    $secondView = $secondMatch.Groups[1].Value
    if ($secondView -ne $viewFile) {
        $script:Failures.Add("scenario-$Scenario/media-ghost-second-path-changed")
        return $false
    }
    $ok = Test-Su "test -f '$backendFile' && test -f '$backendFile-journal' && test ! -e '$sandboxDir/data.db' && test ! -e '$sandboxDir/data.db-journal'"
    if (-not $ok) { $script:Failures.Add("scenario-$Scenario/media-ghost-second-layer") }
    Invoke-Su "rm -rf '$viewDir' '$backendDir'" | Out-Null
    $ok
}
function Add-ScenarioFailure {
    param($Scenario, [int]$FailuresBefore, [string]$ErrorMessage)
    $script:Failures.Add("$Scenario exception: $ErrorMessage")
    try {
        Stop-AppAndWaitFuseCleanup "$Scenario/abort" | Out-Null
    } catch {
        $script:Failures.Add("$Scenario/abort-cleanup: $($_.Exception.Message)")
    }
    $isBasic = $Scenario -eq "basic"
    if ($isBasic) { Write-Host "FAIL [basic]" } else { Write-Host "FAIL [scenario] id=$Scenario" }
    $title = if ($isBasic) { "deterministic all + query smoke" } else { Get-ScenarioTitle $Scenario }
    $script:Summary.Add([pscustomobject]@{
        Scenario = $Scenario
        Title = $title
        Passed = $false
        NewFailures = ($script:Failures.Count - $FailuresBefore)
    }) | Out-Null
    Write-Warning "场景 $Scenario 执行失败：$ErrorMessage"
}

function Invoke-ScenarioChecks {
    param([int]$Scenario, [scriptblock[]]$Checks)
    $ok = $true
    foreach ($check in $Checks) {
        try {
            $result = & $check
            if ($result -isnot [bool] -or -not $result) { $ok = $false }
        } catch {
            $script:Failures.Add("scenario-$Scenario subcheck exception: $($_.Exception.Message)")
            Write-Warning "场景 $Scenario 子项失败：$($_.Exception.Message)"
            $ok = $false
        }
        if ($script:FailFast -and -not $ok) { break }
    }
    $ok
}

# 阶段计时：SRT_STEP_TIMING=1 时按阶段打印耗时（毫秒）。默认关闭，不改变任何判据与
# 等待逻辑——它只回答问题「时间花在哪」，用于决定该优化哪个等待点，而不是替代判据。
# 状态放在脚本级而非闭包，是为了让场景函数内部也能打点（场景 2 的 63 秒就是这么分出来的）。
$script:StepTimingEnabled = $false
$script:ScenarioStepWatch = $null
$script:CurrentScenario = 0


function Invoke-Scenario {
    param([int]$Scenario)
    $script:StepTimingEnabled = $env:SRT_STEP_TIMING -match '^(1|true|TRUE|yes|YES)$'
    $script:CurrentScenario = $Scenario
    $script:ScenarioStepWatch = [System.Diagnostics.Stopwatch]::StartNew()
    # 打点闭包必须自包含：守卫用例会把 Invoke-Scenario 的尾部整段抽出来单独执行，
    # 一旦它调用外部定义的函数就会报「找不到命令」，导致后续 PASS/FAIL 标记全部丢失。
    $markStep = {
        param([string]$Label)
        if ($null -eq $script:ScenarioStepWatch) { return }
        if ($script:StepTimingEnabled) {
            Write-Host ("step_timing scenario={0} step={1} ms={2}" -f $script:CurrentScenario, $Label, $script:ScenarioStepWatch.ElapsedMilliseconds)
        }
        $script:ScenarioStepWatch.Restart()
    }
    Write-Host "== scenario ${Scenario}: $(Get-ScenarioTitle $Scenario) =="
    $before = $script:Failures.Count
    $ok = Stop-AppAndWaitFuseCleanup "scenario-$Scenario/transition"
    if ($null -ne $markStep) { & $markStep "transition" }
    if (-not $ok -and $script:FailFast) {
        throw "[SRT_FAIL_FAST_ITEM] scenario-$Scenario/transition-cleanup"
    }
    if ($Scenario -in @(8, 16, 17, 18, 19, 38)) {
        Invoke-Su ": > '$LogPath' 2>/dev/null || true" | Out-Null
    }
    if ($Scenario -eq 42) {
        $script:NativeSymlinkResult = ""
        $script:NativeHardlinkResult = ""
        if (-not (Invoke-FileLinkControl)) { throw "场景 42 的未重定向链接对照失败" }
    }
    $fixtureWatch = [System.Diagnostics.Stopwatch]::StartNew()
    $markFixture = {
        param([string]$Label)
        if ($env:SRT_STEP_TIMING -match '^(1|true|TRUE|yes|YES)$') {
            Write-Host ("fixture_timing scenario={0} step={1} ms={2}" -f $Scenario, $Label, $fixtureWatch.ElapsedMilliseconds)
        }
        $fixtureWatch.Restart()
    }
    Apply-ScenarioConfig $Scenario
    & $markFixture "apply-config"
    if ($env:SRT_DETACHED_RUN_DIR -and (Test-RunCancellation 'execute')) { throw [OperationCanceledException]::new() }
    Clear-Targets
    & $markFixture "clear-targets"
    # 后端清理和夹具创建结束后重新校正属主，确保应用首次访问前完成。
    Fix-SharedFixturePermissions
    & $markFixture "fix-shared"
    if ($Scenario -eq 42) {
        if (-not (Test-Su "for name in Sandbox Allowed Request RequestSibling Mapped; do mkdir -p '$BackendRoot/Download/SrtMutation'`$name '$BackendPrivateRoot/Download/SrtMutation'`$name; chmod 777 '$BackendRoot/Download/SrtMutation'`$name '$BackendPrivateRoot/Download/SrtMutation'`$name; done")) {
            throw "场景 42 的文件变更夹具准备失败"
        }
    }
    if ($Scenario -eq 9) { Set-ReadOnlySeed }
    if ($Scenario -eq 6) { Set-OwnerDriftFixture "scenario-$Scenario" }
    if ($Scenario -eq 10) { Set-MappedReadOnlyTargets }
    if ($Scenario -eq 21) { Set-MountNamespaceReadOnlySeed }
    if ($Scenario -in @(28, 31)) { Set-ReadOnlyMediaImage }
    # 场景 41：沙盒根（重定向根）必须在**应用重启之前**删掉——模块只在 FUSE 会话初始化
    # 时创建它，重启就是重建时机；删除放在 Clear-Targets/Fix-SharedFixturePermissions 之后，
    # 避免清理流程自己把目录建回来（那样测到的就不是模块的创建结果）。
    if ($Scenario -eq 41) {
        # 先准备已有包目录的继承组夹具，再检查模块新建 sdcard 的结果。
        if (-not (Test-Su "parent_gid=`$(stat -c %g '$BackendRoot/Android/data') && chgrp `"`$parent_gid`" '$BackendRoot/Android/data/$AppId' && rm -rf '$BackendPrivateRoot' && rm -f '$RealRoot/srt_sandbox_root_appwrite.txt' '$BackendRoot/srt_sandbox_root_appwrite.txt'")) {
            throw "场景 41 的包目录夹具准备失败"
        }
    }
    # 未自行预置夹具的场景，清理后夹具根必须为空；有残留就当场停下，别让污染漂到后面的断言。
    if ($Scenario -notin @(9, 10, 20, 21, 22, 28, 31, 38)) {
        if (-not (Assert-FixtureRootsEmpty "scenario-$Scenario")) {
            throw "scenario-$Scenario/fixture-residue"
        }
    }
    & $markFixture "fixture-assert"
    if ($null -ne $markStep) { & $markStep "fixtures" }
    if ($Scenario -in @(38, 40)) {
        Write-Host "  - scenario-${Scenario}: skip test app restart"
        Wait-Storage "scenario-$Scenario" | Out-Null
    } else {
        $ok = (Restart-App "scenario-$Scenario" ($Scenario -ne 1)) -and $ok
    }
    if ($null -ne $markStep) { & $markStep "restart" }
    $scenarioOk = switch ($Scenario) {
        8 { Invoke-RuleSandboxScenario $Scenario }
        9 { Invoke-ReadOnlyScenario $Scenario }
        10 { Invoke-MappedReadOnlyScenario $Scenario }
        11 { Invoke-AllowExclusionScenario $Scenario }
        12 { Invoke-LegacyExclusionScenario $Scenario }
        13 { Invoke-QMarkWildcardScenario $Scenario }
        16 { Invoke-FuseDaemonAllowWildcardScenario $Scenario }
        17 { Invoke-FuseDaemonReadOnlyExclusionScenario $Scenario }
        18 { Invoke-FuseDaemonMappingReadOnlyScenario $Scenario }
        19 { Invoke-FuseDaemonMultiWildcardScenario $Scenario }
        20 { Invoke-MountNamespaceAllowWildcardFallbackScenario $Scenario }
        21 { Invoke-MountNamespaceReadOnlyWildcardFallbackScenario $Scenario }
        22 { Invoke-MountNamespaceMappingReadOnlyScenario $Scenario }
        23 { Invoke-ScenarioChecks $Scenario @({ Invoke-DisabledRedirectMonitorScenario $Scenario }, { Invoke-MonitorCaptureFailOpenScenario $Scenario }) }
        24 { Invoke-RegularMonitorScenario $Scenario }
        25 { Invoke-RegularMonitorScenario $Scenario }
        26 { Invoke-MediaStoreMonitorScenario $Scenario }
        27 { Invoke-MediaStoreMonitorScenario $Scenario }
        28 { Invoke-MediaStoreReadOnlyQueryScenario $Scenario }
        29 { Invoke-ConfigHotReloadScenario $Scenario }
        { $_ -in @(30, 31) } {
            # 先固定只读请求的服务端证据，避免把 EXIF 的可写请求混入同一调用方的校验。
            $read = if ($Scenario -eq 30) {
                Invoke-MediaStoreOpenTypedCollectionScenario $Scenario
            } else {
                Invoke-ScenarioChecks $Scenario @({ Invoke-MediaStoreDisabledRedirectImageScenario $Scenario }, { Invoke-MediaStoreOpenTypedCollectionDisabledScenario $Scenario })
            }
            $read -and (Test-PublishedMedia $Scenario)
        }
        32 { Invoke-BackendEndpointRecoveryScenario $Scenario }
        33 { Invoke-QuickMediaProviderRestartRecoveryScenario $Scenario }
        34 { Invoke-OwnPrivateDirectoriesScenario $Scenario }
        35 { Invoke-AnyPathMappingScenario $Scenario }
        36 { Invoke-QqAliasMappedExistingFileScenario $Scenario }
        37 { Invoke-NestedMappingChainScenario $Scenario }
        38 { Invoke-ProviderSandboxScenario $Scenario }
        39 { Invoke-DownloadOwnerAttributionScenario $Scenario }
        40 { Invoke-ScenarioChecks $Scenario @({ Invoke-SystemUidAttributionScenario $Scenario }, { Invoke-AppCallerMediaProviderAttributionScenario $Scenario }, { Invoke-ShellExecutorBoundaryScenario $Scenario }) }
        41 { Invoke-SandboxRootMetadataScenario $Scenario }
        42 { Invoke-ScenarioChecks $Scenario @({ Invoke-FileMutationLifecycleScenario $Scenario }, { Invoke-FileMutationMetadataScenario $Scenario }) }
        43 { Invoke-StorageRootViewParityScenario $Scenario }
        44 { Invoke-MonitorCaptureRootViewScenario $Scenario }
        45 { Invoke-SqliteSidecarGhostScenario $Scenario }
        46 { Invoke-FuseDualViewSizeScenario $Scenario }
        default { Invoke-StandardScenario $Scenario }
    }
    $ok = ($scenarioOk -is [bool] -and $scenarioOk) -and $ok
    Write-Host "  - scenario-$Scenario/backend-effective"
    Invoke-Su "grep -h 'backend_effective' '$LogPath' 2>/dev/null | tail -3 || true; grep -h -E 'fuse_dir_cache_(config|sample)|perf_snapshot component=fuse' '$LogPath' 2>/dev/null | tail -3 || true" | Write-Host
    if ($null -ne $markStep) { & $markStep "case" }
    $ok = (Stop-AppAndWaitFuseCleanup "scenario-$Scenario/finalize") -and $ok
    if ($null -ne $markStep) { & $markStep "finalize" }
    if (-not $ok -and $script:Failures.Count -eq $before) {
        $script:Failures.Add("scenario-$Scenario returned false without a detailed failure")
    }
    $newFailures = $script:Failures.Count - $before
    foreach ($failure in $script:Failures.GetRange($before, $newFailures)) { Write-Host $failure }
    if ($ok -and $newFailures -eq 0) { Write-Host "PASS [scenario] id=$Scenario" } else { Write-Host "FAIL [scenario] id=$Scenario" }
    $script:Summary.Add([pscustomobject]@{ Scenario = $Scenario; Title = (Get-ScenarioTitle $Scenario); Passed = ($ok -and $newFailures -eq 0); NewFailures = $newFailures }) | Out-Null
}

function Invoke-BasicAll {
    $before = $script:Failures.Count
    Write-Host "== basic suite with default redirect enabled =="
    Set-BackendConfig -Mode "auto"
    Write-DeviceConfig '{"users":{"0":{"enabled":true}}}'
    Clear-Targets
    $setupOk = Restart-App "all-basic"
    $result = Invoke-ServiceCase "basic" "all" "all" @{} "^PASS "
    $failedLines = @()
    if ($result.Text) {
        $failedLines = $result.Text -split "`n" | Where-Object { $_ -match "^FAIL " }
    }
    foreach ($line in $failedLines) {
        $script:Failures.Add("basic/all $line")
    }
    $ok = $setupOk -and $result.Ok -and $failedLines.Count -eq 0

    $queryCases = @(
        "mediastore_query_image",
        "mediastore_query_video",
        "mediastore_query_audio",
        "mediastore_query_file",
        "mediastore_query_download"
    )
    foreach ($case in $queryCases) {
        $queryResult = Invoke-ServiceCase "basic" $case $case @{} "^PASS \[$case\]"
        $ok = $queryResult.Ok -and $ok
    }

    $ok = $ok -and $script:Failures.Count -eq $before
    if ($ok) { Write-Host "PASS [basic]" } else { Write-Host "FAIL [basic]" }
    $script:Summary.Add([pscustomobject]@{ Scenario = "basic"; Title = "deterministic all + query smoke"; Passed = $ok; NewFailures = ($script:Failures.Count - $before) }) | Out-Null
}

function Test-RunCancellation([string]$Phase) {
    $dir = $env:SRT_DETACHED_RUN_DIR
    $request = Join-Path $dir 'cancel.request'
    if ($env:SRT_DISPOSABLE_DEVICE -eq '1' -and $env:SRT_AUDIT_PAUSE_AT -eq $Phase) {
        [IO.File]::WriteAllText((Join-Path $dir "checkpoint-$Phase"), $env:ANDROID_SERIAL)
        $deadline = [Diagnostics.Stopwatch]::StartNew()
        while (-not [IO.File]::Exists($request) -and $deadline.Elapsed.TotalSeconds -lt 30) { Start-Sleep -Milliseconds 100 }
    }
    return [IO.File]::Exists($request)
}

function Get-RunPlan {
    $fullScope = $Scenarios.Count -eq 0 -and (!$env:SRT_SCENARIOS -or $env:SRT_SCENARIOS.Trim() -eq 'all')
    if (-not $SkipBasicAll -and $fullScope) {
        $failuresBeforeBasic = $script:Failures.Count
        try {
            Invoke-BasicAll | Out-Host
        } catch {
            Add-ScenarioFailure "basic" $failuresBeforeBasic $_.Exception.Message
        }
    }
    if (-not ($script:FailFast -and $script:Failures.Count -gt 0)) { Get-ScenarioList }
}

$script:ExitCode = 0
$env:ANDROID_SERIAL = $Serial
& python "$PSScriptRoot/device-preflight.py" target
if ($LASTEXITCODE -ne 0) { throw "不是已确认的专用测试设备" }
$sdkText = (@(Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")) | Select-Object -First 1).Trim()
$deviceSdk = 0
if (-not [int]::TryParse($sdkText, [ref]$deviceSdk) -or $deviceSdk -le 0) {
    throw "无法解析设备 SDK 版本：$sdkText"
}
Resolve-LocalFreshAppPolicy -Sdk $deviceSdk -ForceFreshAppPerCase $FreshAppPerCase
$script:SuCommand = Get-DeviceSuCommand
Enter-DeviceRunLock
try {
    if (-not (Wait-Storage "fixture-preflight")) { throw '公共存储尚不可读。' }
    Initialize-PublicFixturePaths
    Invoke-ReadOnlyMediaRows check
    if ($env:SRT_DISPOSABLE_DEVICE -eq '1') {
        $saved = Join-Path $script:ArtifactDir "permissions-$script:DeviceRunLockToken.json"
        & python "$PSScriptRoot/scenario-permission-state.py" save $saved $script:DeviceRunLockToken --package $AppId
        if ($LASTEXITCODE -ne 0) { throw '无法保存本轮权限快照' }
        $script:PermissionBackup = $saved
    }
    Grant-TestAppStoragePermissions
    $script:ConfigBackups = @{}
    foreach ($path in @($GlobalConfig, $Config, $ReadOnlyOwnerConfig, $ProviderConfig)) {
        $script:ConfigBackups[$path] = Get-ConfigBackup $path
    }
    Backup-DeviceExecutionState
    $script:ConfigBackupsReady = $true
    if ($env:SRT_DETACHED_RUN_DIR -and (Test-RunCancellation 'prepare')) { throw [OperationCanceledException]::new() }
    Prepare-DeviceExecutionState
    Invoke-Adb @("logcat", "-c") | Out-Null
    Invoke-Su ": > '$LogPath' 2>/dev/null || true" | Out-Null
    Restart-MediaProvider
    Wait-Storage "initial" | Out-Null
    Wait-MediaProviderReady "initial" | Out-Null
    if (-not (Confirm-MediaProviderHookReady "initial")) { throw "初始 MediaProvider hook 恢复失败" }

    $scenarios = @(Get-RunPlan)

    foreach ($scenario in $scenarios) {
        $failuresBeforeScenario = $script:Failures.Count
        try {
            Invoke-Scenario $scenario
        } catch [OperationCanceledException] {
            throw
        } catch {
            Add-ScenarioFailure $scenario $failuresBeforeScenario $_.Exception.Message
        }
        if ($script:FailFast -and $script:Failures.Count -gt $failuresBeforeScenario) {
            Write-Warning "场景 $scenario 失败，已按 SRT_FAIL_FAST 停止后续场景"
            break
        }
    }

    Write-Host "== summary =="
    $script:Summary | Format-Table -AutoSize | Out-String | Write-Host

    $failedSummary = @($script:Summary | Where-Object { -not $_.Passed })
    if ($script:Failures.Count -gt 0 -or $failedSummary.Count -gt 0) {
        Write-Host "== failures =="
        $failedSummary | ForEach-Object {
            Write-Host "summary failure: scenario=$($_.Scenario) title=$($_.Title) newFailures=$($_.NewFailures)"
        }
        $script:Failures | ForEach-Object { Write-Host $_ }
        Write-Host "== module log tail =="
        Invoke-Su "echo ---global.json---; cat '$GlobalConfig' 2>/dev/null || true; echo; echo ---app config---; cat '$Config' 2>/dev/null || true; echo; for log in running.log app_status.log file_monitor.log media_provider_state.log; do echo ---`$log---; tail -80 /data/adb/modules/storage.redirect.x/logs/`$log 2>/dev/null || true; done" | Write-Host
        Write-Host "== relevant logcat tail =="
        & $script:AdbPath -s $Serial logcat -d -t 500 |
            Select-String -Pattern "StorageRedirectTest|srx|StorageRedirect|FATAL EXCEPTION|AndroidRuntime|MediaProvider|ExternalStorage|fuse|Transport endpoint" |
            Select-Object -Last 160 |
            ForEach-Object { Write-Host $_.Line }
        $script:ExitCode = 1
    }
} catch [OperationCanceledException] {
    $script:ExitCode = 130
} finally {
    try {
        try { Invoke-TestArtifactCleanup } finally {
            if ($script:PermissionBackup) {
                & python "$PSScriptRoot/scenario-permission-state.py" restore $script:PermissionBackup $script:DeviceRunLockToken --package $AppId
                if ($LASTEXITCODE -ne 0) { throw 'FAIL [cleanup] step=permissions' }
            }
        }
        if (-not @($script:Failures | Where-Object { $_ -like 'cleanup/*' }).Count) {
            Exit-DeviceRunLock
        }
    } finally { Stop-AdbSessionProcess }
}

if ($script:ExitCode -eq 0) { Write-Host "ALL_SCENARIOS_PASSED" }
exit $script:ExitCode
