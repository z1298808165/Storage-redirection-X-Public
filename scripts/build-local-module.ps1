param(
    [string]$Version = "",
    [int]$VersionCode = 0,
    [string]$OutputDir = "build",

    # 目标 ABI：模拟器跑 x86_64（CI 的 test-flow 就是这套），真机跑 arm64。
    [ValidateSet("arm64", "x86_64")]
    [string]$Abi = "arm64",

    [switch]$SkipBuild,
    [switch]$NoAdb
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
# ABI 相关常量集中一处：构建目标、zygisk 条目名、NDK 交叉编译器前缀都从这里取，
# 避免 arm64 与 x86_64 两条链路各自散落字符串。
switch ($Abi) {
    "x86_64" {
        $TargetTriple = "x86_64-linux-android"
        $ZygiskEntry = "x86_64.so"
        $ClangPrefix = "x86_64-linux-android29-clang"
        $LinkerEnv = "CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
    }
    default {
        $TargetTriple = "aarch64-linux-android"
        $ZygiskEntry = "arm64-v8a.so"
        $ClangPrefix = "aarch64-linux-android29-clang"
        $LinkerEnv = "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
    }
}
$BuildVersionBaselinePath = Join-Path $RepoRoot ".github\build-version-baseline.json"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
function Get-GradleProperty {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [string]$Fallback
    )

    $propertiesPath = Join-Path $RepoRoot "gradle.properties"
    if (Test-Path -LiteralPath $propertiesPath -PathType Leaf) {
        foreach ($line in Get-Content -LiteralPath $propertiesPath) {
            $trimmed = $line.Trim()
            if ($trimmed.StartsWith("#") -or -not $trimmed.Contains("=")) { continue }
            $parts = $trimmed.Split("=", 2)
            if ($parts[0].Trim() -eq $Name) { return $parts[1].Trim() }
        }
    }
    return $Fallback
}

$PreferredNdkVersion = Get-GradleProperty -Name "srx.ndkVersion" -Fallback "30.0.16248370"

function Write-Step {
    param([string]$Message)
    Write-Host ""
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Fail {
    param([string]$Message)
    throw $Message
}

function Invoke-Checked {
    param(
        [Parameter(Mandatory = $true)]
        [string]$FilePath,
        [string[]]$Arguments = @()
    )

    $displayCommand = "$FilePath $($Arguments -join ' ')".Trim()
    $startedAt = Get-Date
    Write-Host "开始执行：$displayCommand"
    & $FilePath @Arguments
    $exitCode = $LASTEXITCODE
    $elapsed = (Get-Date) - $startedAt
    Write-Host ("命令完成：耗时 {0:N1} 秒，退出代码 {1}" -f $elapsed.TotalSeconds, $exitCode)
    if ($exitCode -ne 0) {
        Fail "命令执行失败，退出代码 ${exitCode}: $displayCommand"
    }
}

function Get-FirstExistingPath {
    param([string[]]$Paths)

    foreach ($path in $Paths) {
        if ([string]::IsNullOrWhiteSpace($path)) {
            continue
        }
        if (Test-Path -LiteralPath $path) {
            return (Resolve-Path -LiteralPath $path).Path
        }
    }

    return $null
}

function Add-PathPrefix {
    param([string]$Path)

    if ([string]::IsNullOrWhiteSpace($Path) -or -not (Test-Path -LiteralPath $Path)) {
        return
    }

    $resolved = (Resolve-Path -LiteralPath $Path).Path
    $parts = $env:Path -split [System.IO.Path]::PathSeparator
    if ($parts -notcontains $resolved) {
        $env:Path = "$resolved$([System.IO.Path]::PathSeparator)$env:Path"
    }
}

function Initialize-AdbEnvironment {
    if (Get-Command adb -ErrorAction SilentlyContinue) { return }
    $sdk = Get-FirstExistingPath @(
        $env:ANDROID_HOME,
        $env:ANDROID_SDK_ROOT,
        (Join-Path $env:LOCALAPPDATA "Android\Sdk")
    )

    if ($sdk) { Add-PathPrefix (Join-Path $sdk "platform-tools") }
}

function Invoke-WslCargoBuild {
    $wsl = Get-Command wsl.exe -ErrorAction Stop
    # 构建命令放进独立 shell 脚本：长内联命令经 wsl.exe/PowerShell 多层传参会丢引号，
    # 表现为 `if` 语法被截断。脚本内部再处理 Linux SDK/NDK 探测。
    Invoke-Checked -FilePath $wsl.Source -Arguments @(
        "--cd", $RepoRoot, "--exec", "bash", "scripts/build-wsl-module.sh",
        $PreferredNdkVersion, $ClangPrefix, $LinkerEnv, "cargo", "build", "--locked", "--target-dir", "target", "--target", $TargetTriple, "--release"
    )
}

function Get-CargoPackageVersion {
    $cargoToml = Join-Path $RepoRoot "Cargo.toml"
    $line = Get-Content -LiteralPath $cargoToml | Where-Object { $_ -match '^\s*version\s*=\s*"([^"]+)"' } | Select-Object -First 1
    if (-not $line -or $line -notmatch '^\s*version\s*=\s*"([^"]+)"') {
        Fail "无法从 Cargo.toml 读取包版本"
    }

    return $Matches[1]
}

function Invoke-GitText {
    param(
        [string[]]$Arguments,
        [switch]$AllowFailure
    )

    $output = & git @Arguments 2>$null
    if ($LASTEXITCODE -ne 0) {
        if ($AllowFailure) {
            return $null
        }
        Fail "git 命令执行失败: git $($Arguments -join ' ')"
    }

    return ($output -join "`n").Trim()
}

function Test-WorktreeDirty {
    $status = Invoke-GitText -Arguments @("status", "--porcelain") -AllowFailure
    return -not [string]::IsNullOrWhiteSpace($status)
}

function Get-PublishedManifestBuildCount {
    param([string]$BaseVersion)

    $manifestPath = Join-Path $RepoRoot "update.json"
    if (-not (Test-Path -LiteralPath $manifestPath)) {
        return $null
    }

    try {
        $manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        return $null
    }

    $version = $manifest.beta.version
    if ([string]::IsNullOrWhiteSpace($version)) {
        return $null
    }
    $pattern = "^" + [regex]::Escape($BaseVersion) + "-ci\.(\d+)$"
    if ($version -match $pattern) {
        return [int]$Matches[1]
    }

    return $null
}

function Get-BuildCountBaseline {
    param([string]$BaseVersion)

    if (-not (Test-Path -LiteralPath $BuildVersionBaselinePath)) {
        return $null
    }

    try {
        $baseline = Get-Content -LiteralPath $BuildVersionBaselinePath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($null -eq $baseline.buildCounts) {
            return $null
        }
        $property = $baseline.buildCounts.PSObject.Properties[$BaseVersion]
        if ($null -eq $property) {
            return $null
        }
        return [int]$property.Value
    } catch {
        return $null
    }
}

function Resolve-LocalVersion {
    param([string]$BaseVersion)

    $parts = $BaseVersion.Split(".")
    if ($parts.Count -ne 3) {
        Fail "Cargo.toml 的版本格式必须为 MAJOR.MINOR.PATCH，当前为: $BaseVersion"
    }

    $major = [int]$parts[0]
    $minor = [int]$parts[1]
    $patch = [int]$parts[2]
    $baseCode = ($major * 1000000) + ($minor * 10000) + ($patch * 100)

    # 序号按构建次数递增，与提交数量无关：以基线与已发布清单中记录的最高 N 为准加 1。
    # 工作区干净说明当前提交对应的构建已经产出，直接复用记录中的最高序号，
    # 避免仅重新打包就推进版本；有未提交改动时才算作新构建。
    $highest = 0
    foreach ($recorded in @(
        (Get-BuildCountBaseline -BaseVersion $BaseVersion),
        (Get-PublishedManifestBuildCount -BaseVersion $BaseVersion)
    )) {
        if ($null -ne $recorded -and $recorded -gt $highest) {
            $highest = $recorded
        }
    }

    if (-not (Test-WorktreeDirty) -and $highest -gt 0) {
        $buildCount = $highest
    } else {
        $buildCount = $highest + 1
    }
    $resolvedVersionCode = $baseCode - 100 + [Math]::Min($buildCount, 99)
    return @{
        Version = "$BaseVersion-ci.$buildCount"
        VersionCode = $resolvedVersionCode
    }
}

function Assert-UnderPath {
    param(
        [string]$Path,
        [string]$Parent
    )

    $parentFull = [System.IO.Path]::GetFullPath($Parent).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)
    $pathFull = [System.IO.Path]::GetFullPath($Path).TrimEnd([System.IO.Path]::DirectorySeparatorChar, [System.IO.Path]::AltDirectorySeparatorChar)

    if (-not $pathFull.StartsWith($parentFull + [System.IO.Path]::DirectorySeparatorChar, [System.StringComparison]::OrdinalIgnoreCase)) {
        Fail "拒绝删除预期父目录之外的路径: $pathFull"
    }
}

function Remove-LocalPath {
    param(
        [string]$Path,
        [string]$ExpectedParent
    )

    if (-not (Test-Path -LiteralPath $Path)) {
        return
    }

    Assert-UnderPath -Path $Path -Parent $ExpectedParent
    Remove-Item -LiteralPath $Path -Recurse -Force
}

function Write-Utf8LfFile {
    param(
        [string]$Path,
        [string]$Content
    )

    $lf = $Content.Replace("`r`n", "`n").Replace("`r", "`n")
    [System.IO.File]::WriteAllText($Path, $lf, $Utf8NoBom)
}

function Normalize-TextFile {
    param([string]$Path)

    [byte[]]$bytes = [System.IO.File]::ReadAllBytes($Path)
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
        if ($bytes.Length -eq 3) {
            $bytes = [byte[]]::new(0)
        } else {
            $bytes = $bytes[3..($bytes.Length - 1)]
        }
    }

    $content = [System.Text.Encoding]::UTF8.GetString($bytes).Replace("`r`n", "`n").Replace("`r", "`n")
    [System.IO.File]::WriteAllText($Path, $content, $Utf8NoBom)
}

function Build-ModuleZip {
    param(
        [string]$PackageDir,
        [string]$ZipPath,
        [string]$ModuleVersion,
        [int]$ModuleVersionCode
    )

    $templateDir = Join-Path $RepoRoot "assets\zygisk_module"
    $releaseDir = Join-Path (Join-Path $RepoRoot "target\$TargetTriple") "release"
    $soFile = Join-Path $releaseDir "libsrx_core.so"
    $daemonFile = Join-Path $releaseDir "srx_daemon"

    if (-not (Test-Path -LiteralPath $soFile)) {
        Fail "缺失构建输出文件: $soFile"
    }
    if (-not (Test-Path -LiteralPath $daemonFile)) {
        Fail "缺失构建输出文件: $daemonFile"
    }

    $outputRoot = Split-Path -Parent $PackageDir
    Remove-LocalPath -Path $PackageDir -ExpectedParent $outputRoot
    Remove-LocalPath -Path $ZipPath -ExpectedParent $outputRoot
    New-Item -ItemType Directory -Path $PackageDir -Force | Out-Null

    Copy-Item -Path (Join-Path $templateDir "*") -Destination $PackageDir -Recurse -Force
    Remove-Item -LiteralPath (Join-Path $PackageDir "action.sh") -Force -ErrorAction SilentlyContinue
    Copy-Item -LiteralPath (Join-Path $RepoRoot "LICENSE") -Destination (Join-Path $PackageDir "LICENSE") -Force
    Copy-Item -LiteralPath (Join-Path $RepoRoot "COPYING") -Destination (Join-Path $PackageDir "COPYING") -Force

    New-Item -ItemType Directory -Path (Join-Path $PackageDir "zygisk") -Force | Out-Null
    Copy-Item -LiteralPath $soFile -Destination (Join-Path $PackageDir "zygisk\$ZygiskEntry") -Force

    # 模板里的 companion 条目固定写 arm64；本地包也支持 x86_64，必须按本次 ABI 改写，
    # 否则 zygisk 会去加载不存在的 arm64-v8a.so，模块与 MP hook 全部不生效。
    $znModulesPath = Join-Path $PackageDir "zn_modules.txt"
    $znModules = (Get-Content -LiteralPath $znModulesPath -Raw).Replace(
        "zygisk/arm64-v8a.so", "zygisk/$ZygiskEntry")
    Write-Utf8LfFile -Path $znModulesPath -Content $znModules

    New-Item -ItemType Directory -Path (Join-Path $PackageDir "bin") -Force | Out-Null
    Copy-Item -LiteralPath $daemonFile -Destination (Join-Path $PackageDir "bin\srx_daemon") -Force

    $moduleProp = @(
        "id=storage.redirect.x",
        "name=Storage Redirect X",
        "version=v$ModuleVersion",
        "versionCode=$ModuleVersionCode",
        "author=Kindness-Kismet",
        "description=Storage Redirect X Core Module"
    ) -join "`n"
    Write-Utf8LfFile -Path (Join-Path $PackageDir "module.prop") -Content ($moduleProp + "`n")

    $srxctlPath = Join-Path $PackageDir "bin\srxctl"
    Get-ChildItem -LiteralPath $PackageDir -Recurse -File | Where-Object {
        $_.Extension -in ".sh", ".prop", ".rule" -or
        $_.Name -eq "zn_modules.txt" -or
        $_.FullName.Contains("\META-INF\") -or
        $_.FullName -eq $srxctlPath
    } | ForEach-Object {
        Normalize-TextFile -Path $_.FullName
    }

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $zip = [System.IO.Compression.ZipFile]::Open($ZipPath, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        $pkgRoot = (Resolve-Path -LiteralPath $PackageDir).Path
        Get-ChildItem -LiteralPath $PackageDir -Recurse -File | ForEach-Object {
            $relativePath = $_.FullName.Substring($pkgRoot.Length).TrimStart([char]92, [char]47).Replace([char]92, [char]47)
            $keepUncompressed =
                $_.Extension -in @(".sh", ".prop", ".rule") -or
                $relativePath -eq "zn_modules.txt" -or
                $relativePath.StartsWith("META-INF/", [System.StringComparison]::Ordinal) -or
                $relativePath -eq "bin/srxctl"
            $compression = if ($keepUncompressed) {
                [System.IO.Compression.CompressionLevel]::NoCompression
            } else {
                [System.IO.Compression.CompressionLevel]::Optimal
            }
            $entry = $zip.CreateEntry($relativePath, $compression)
            # 必须显式写 Unix 权限位：.NET 建条目不写 external attributes，解压后一律 0644，
            # 于是刷进设备后 `bin/srxctl: can't execute: Permission denied`（场景 27 就是这么挂的）。
            # CI 用 `zip -0` 打包会保留文件系统上的执行位，这里按同一口径补齐：
            # 可执行入口与脚本 0755，其余（含 .so、module.prop、META-INF）0644。
            $isExecutable =
                $relativePath -match '^bin/(srxctl|srx_daemon)$' -or
                $_.Extension -eq ".sh"
            $unixMode = if ($isExecutable) { 0x81ED } else { 0x81A4 }
            $entry.ExternalAttributes = $unixMode -shl 16
            $entryStream = $entry.Open()
            $fileStream = [System.IO.File]::OpenRead($_.FullName)
            try {
                $fileStream.CopyTo($entryStream)
            } finally {
                $fileStream.Dispose()
                $entryStream.Dispose()
            }
        }
    } finally {
        $zip.Dispose()
    }
}

function Test-ModuleZip {
    param([string]$ZipPath)

    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem

    $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        $names = @($zip.Entries | ForEach-Object { $_.FullName })
        foreach ($required in @("LICENSE", "COPYING", "module.prop", "customize.sh", "zn_modules.txt", "zygisk/$ZygiskEntry", "bin/srx_daemon")) {
            if ($names -notcontains $required) {
                Fail "Zip 文件缺失必需的条目: $required"
            }
        }
        # 权限位守卫：脚本与可执行入口必须是 0755，否则刷进设备后无法执行
        # （`bin/srxctl: can't execute: Permission denied`，本地场景 27 曾因此失败）。
        foreach ($entry in $zip.Entries) {
            $needsExec =
                $entry.FullName -match '^bin/(srxctl|srx_daemon)$' -or
                $entry.FullName.EndsWith(".sh", [System.StringComparison]::OrdinalIgnoreCase)
            if (-not $needsExec) { continue }
            $mode = ($entry.ExternalAttributes -shr 16) -band 0x1FF
            if (($mode -band 0x49) -ne 0x49) {
                Fail ("Zip 条目 {0} 缺少执行位（mode=0{1}），设备上会 Permission denied" -f $entry.FullName, [Convert]::ToString($mode, 8))
            }
        }
        foreach ($entryName in $names) {
            if ($entryName -match '^webroot(?:/|$)') {
                Fail "Zip 包含已移除的 webroot 目录"
            }
            if ($entryName.IndexOf([char]92) -ge 0) {
                Fail "Zip 包含带反斜杠的条目名称"
            }
        }
        if ($names -contains "CHANGELOG.md") {
            Fail "Zip 文件不能包含 CHANGELOG.md"
        }
        $licenseEntry = $zip.GetEntry("LICENSE")
        $licenseStream = $licenseEntry.Open()
        $licenseReader = New-Object -TypeName System.IO.StreamReader -ArgumentList @($licenseStream, [System.Text.Encoding]::UTF8)
        try {
            $licenseText = $licenseReader.ReadToEnd()
        } finally {
            $licenseReader.Dispose()
            $licenseStream.Dispose()
        }
        if ($licenseText -notmatch "GPL-3\.0-or-later") {
            Fail "LICENSE 未声明 GPL-3.0-or-later"
        }
        $copyingEntry = $zip.GetEntry("COPYING")
        $copyingStream = $copyingEntry.Open()
        $copyingReader = New-Object -TypeName System.IO.StreamReader -ArgumentList @($copyingStream, [System.Text.Encoding]::UTF8)
        try {
            $copyingText = $copyingReader.ReadToEnd()
        } finally {
            $copyingReader.Dispose()
            $copyingStream.Dispose()
        }
        if ($copyingText -notmatch "GNU GENERAL PUBLIC LICENSE") {
            Fail "COPYING 未包含 GPL 正文"
        }
        foreach ($diagnosticEntry in @("service.d/debug_collectors.sh", "service.d/media_state.sh", "service.d/app_status.sh", "service.d/diagnostic_archive.sh")) {
            if ($names -notcontains $diagnosticEntry) {
                Fail "Zip 缺失详细日志采集条目: $diagnosticEntry"
            }
        }

        foreach ($entryName in $names) {
            $isShellEntry = (
                $entryName -like "*.sh" -or
                $entryName -like "*.prop" -or
                $entryName -like "*.rule" -or
                $entryName -eq "bin/srxctl" -or
                $entryName -like "META-INF/*"
            )

            if (-not $isShellEntry) {
                continue
            }

            $entry = $zip.GetEntry($entryName)
            $entryStream = $entry.Open()
            $reader = New-Object -TypeName System.IO.StreamReader -ArgumentList @($entryStream, [System.Text.Encoding]::UTF8)
            try {
                $text = $reader.ReadToEnd()
            } finally {
                $reader.Dispose()
                $entryStream.Dispose()
            }

            if ($text.IndexOf([char]13) -ge 0) {
                Fail "Zip 条目包含 CR 换行符: $entryName"
            }
            if ($entryName -eq "module.prop" -and $text -match '(?m)^webui=') {
                Fail "module.prop 包含已移除的 webui 属性"
            }
        }
    } finally {
        $zip.Dispose()
    }
}

function Get-AdbDevices {
    param([string]$AdbPath)

    $output = & $AdbPath devices
    if ($LASTEXITCODE -ne 0) {
        return @()
    }

    $devices = @()
    foreach ($line in $output | Select-Object -Skip 1) {
        if ([string]::IsNullOrWhiteSpace($line)) {
            continue
        }
        $parts = $line.Trim() -split "\s+"
        if ($parts.Count -ge 2) {
            $devices += [pscustomobject]@{
                Serial = $parts[0]
                State = $parts[1]
            }
        }
    }

    return $devices
}

function Confirm-YesNo {
    param([string]$Prompt)

    # 限时确认：15 秒内无输入按确认处理，回车等同确认，仅显式 n/no 拒绝。
    # 无人值守场景（CI、计划任务、AI Agent 代跑）不能永久卡在交互确认上。
    $timeoutMs = 15000
    Write-Host "$Prompt [y/N]（15 秒内无输入自动确认）"
    $readTask = [System.Threading.Tasks.Task]::Factory.StartNew({
        try {
            [Console]::In.ReadLine()
        } catch {
            $null
        }
    })
    try {
        if (-not $readTask.Wait($timeoutMs)) {
            Write-Host "等待输入超时，按确认继续。"
            return $true
        }
    } catch {
        # stdin 已关闭导致读取任务出错（非交互管道/无人值守环境）：按确认继续。
        Write-Host "无交互输入可用，按确认继续。"
        return $true
    }
    if ($readTask.IsFaulted -or $readTask.IsCanceled) {
        # stdin 已关闭（非交互管道/无人值守环境）：按确认继续。
        Write-Host "无交互输入可用，按确认继续。"
        return $true
    }
    $answer = $readTask.Result
    if ([string]::IsNullOrWhiteSpace($answer)) {
        return $true
    }
    return -not ($answer -match '^(n|no)$')
}

function Invoke-AdbChecked {
    param(
        [string]$AdbPath,
        [string]$Serial,
        [string[]]$Arguments
    )

    & $AdbPath -s $Serial @Arguments
    if ($LASTEXITCODE -ne 0) {
        Fail "adb 命令执行失败，退出代码 ${LASTEXITCODE}: adb -s $Serial $($Arguments -join ' ')"
    }
}

function Get-DeviceKsudPath {
    param(
        [string]$AdbPath,
        [string]$Serial
    )

    $probe = "if [ -x /data/adb/ksu/bin/ksud ]; then echo /data/adb/ksu/bin/ksud; elif command -v ksud >/dev/null 2>&1; then command -v ksud; else echo missing; fi"
    $output = & $AdbPath -s $Serial shell "su -c '$probe'"
    if ($LASTEXITCODE -ne 0) {
        Fail "无法在设备上运行 su。请先授予 adb shell root 权限。"
    }

    $path = ($output | Where-Object { $_ } | Select-Object -Last 1).Trim()
    if ($path -eq "missing" -or [string]::IsNullOrWhiteSpace($path)) {
        Fail "未在设备上找到 ksud。"
    }

    return $path
}

Push-Location $RepoRoot
try {
    if (-not $NoAdb) { Initialize-AdbEnvironment }

    $baseVersion = Get-CargoPackageVersion
    $resolved = Resolve-LocalVersion -BaseVersion $baseVersion
    if ([string]::IsNullOrWhiteSpace($Version)) {
        $Version = $resolved.Version
    }
    if ($VersionCode -le 0) {
        $VersionCode = $resolved.VersionCode
    }

    $outputRoot = [System.IO.Path]::GetFullPath((Join-Path $RepoRoot $OutputDir))
    New-Item -ItemType Directory -Path $outputRoot -Force | Out-Null

    Write-Step "构建设置"
    Write-Host "版本:        v$Version"
    Write-Host "版本号:      $VersionCode"
    Write-Host "输出目录:    $outputRoot"

    if (-not $SkipBuild) {
        Write-Step "编译 Android 模块二进制文件"
        Invoke-WslCargoBuild
    } else {
        Write-Step "跳过构建，使用现有的目标输出"
    }

    $packageDir = Join-Path $outputRoot "local-module"
    $zipPath = Join-Path $outputRoot "storage.redirect.x-v$Version.zip"

    Write-Step "打包可刷入的模块 zip"
    Build-ModuleZip -PackageDir $packageDir -ZipPath $zipPath -ModuleVersion $Version -ModuleVersionCode $VersionCode

    Write-Step "验证模块 zip"
    Test-ModuleZip -ZipPath $zipPath
    Write-Host "模块 zip 已就绪: $zipPath" -ForegroundColor Green

    if ($NoAdb) {
        Write-Host "已通过 -NoAdb 跳过 ADB 步骤。"
        exit 0
    }

    $adbCommand = Get-Command adb -ErrorAction SilentlyContinue
    if (-not $adbCommand) {
        Write-Host "在 PATH 中未找到 adb。跳过设备刷机提示。" -ForegroundColor Yellow
        exit 0
    }

    Write-Step "检查已连接的 ADB 设备"
    $devices = @(Get-AdbDevices -AdbPath $adbCommand.Source)
    $onlineDevices = @($devices | Where-Object { $_.State -eq "device" })
    if ($onlineDevices.Count -eq 0) {
        Write-Host "未找到在线的 adb 设备。仅完成了 Zip 构建。" -ForegroundColor Yellow
        if ($devices.Count -gt 0) {
            Write-Host "检测到非在线设备:"
            $devices | ForEach-Object { Write-Host "  $($_.Serial)  $($_.State)" }
        }
        exit 0
    }

    $serial = $onlineDevices[0].Serial
    if ($onlineDevices.Count -gt 1) {
        Write-Host "在线设备:"
        for ($i = 0; $i -lt $onlineDevices.Count; $i++) {
            Write-Host "  [$($i + 1)] $($onlineDevices[$i].Serial)"
        }
        $choice = Read-Host "选择设备编号，或按回车键默认选择 1"
        if ($choice -match '^\d+$') {
            $index = [int]$choice - 1
            if ($index -ge 0 -and $index -lt $onlineDevices.Count) {
                $serial = $onlineDevices[$index].Serial
            }
        }
    }

    if (-not (Confirm-YesNo "查找到已连接设备 $serial. 是否用ksud刷新此模块？")) {
        Write-Host "跳过刷入。Zip 文件保留在: $zipPath"
        exit 0
    }

    Write-Step "通过 ksud 刷入模块"
    $remoteZip = "/data/local/tmp/$([System.IO.Path]::GetFileName($zipPath))"
    Invoke-AdbChecked -AdbPath $adbCommand.Source -Serial $serial -Arguments @("push", $zipPath, $remoteZip)
    $ksudPath = Get-DeviceKsudPath -AdbPath $adbCommand.Source -Serial $serial
    Invoke-AdbChecked -AdbPath $adbCommand.Source -Serial $serial -Arguments @("shell", "su -c 'rm -rf /data/adb/modules_update/storage.redirect.x'")
    try {
        Invoke-AdbChecked -AdbPath $adbCommand.Source -Serial $serial -Arguments @("shell", "su -c '$ksudPath module install $remoteZip'")
    } catch {
        # 安装失败时 customize.sh 可能已执行到中段（config 备份等）并留下残缺的
        # modules_update：不清掉的话，下次重启 KSU 会把残缺模块 swap 进活动模块，
        # 覆盖用户配置（实测：config/apps、global.json 全丢，仅剩 .backup_config）。
        Write-Warning "模块刷入失败，清理残缺的 modules_update"
        Invoke-AdbChecked -AdbPath $adbCommand.Source -Serial $serial -Arguments @("shell", "su -c 'rm -rf /data/adb/modules_update/storage.redirect.x'") | Out-Null
        throw
    }
    Write-Host "模块刷入命令已完成。" -ForegroundColor Green

    if (Confirm-YesNo "现在重启设备吗？") {
        Write-Step "正在重启设备"
        Invoke-AdbChecked -AdbPath $adbCommand.Source -Serial $serial -Arguments @("reboot")
    } else {
        Write-Host "已跳过重启。请稍后重启以使模块更新生效。" -ForegroundColor Yellow
    }
} finally {
    Pop-Location
}
