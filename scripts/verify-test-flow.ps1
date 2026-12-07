param()

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$OutputEncoding = [Console]::OutputEncoding

$RepoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..")).Path
$RunDeviceScenarios = if ([string]::IsNullOrWhiteSpace($env:RUN_DEVICE_SCENARIOS)) { "1" } else { $env:RUN_DEVICE_SCENARIOS }
$InstallModule = if ([string]::IsNullOrWhiteSpace($env:SRX_TEST_INSTALL_MODULE)) { "1" } else { $env:SRX_TEST_INSTALL_MODULE }
$TargetTriple = if ([string]::IsNullOrWhiteSpace($env:SRX_TEST_TARGET_TRIPLE)) { "aarch64-linux-android" } else { $env:SRX_TEST_TARGET_TRIPLE }
$ModuleAbi = if ([string]::IsNullOrWhiteSpace($env:SRX_TEST_MODULE_ABI)) { "arm64-v8a" } else { $env:SRX_TEST_MODULE_ABI }
$BuildDir = if ([string]::IsNullOrWhiteSpace($env:SRX_TEST_BUILD_DIR)) { "build/test-flow" } else { $env:SRX_TEST_BUILD_DIR }
$TestAppApkDir = Join-Path $RepoRoot "tests/storage-redirect-test/app/build/outputs/apk/debug"
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$script:AdbSuMode = $null

if ($TargetTriple -notin @("aarch64-linux-android", "x86_64-linux-android")) {
    throw "不支持的 Android target：$TargetTriple"
}
if ($ModuleAbi -notin @("arm64-v8a", "x86_64")) {
    throw "不支持的模块 ABI：$ModuleAbi"
}

function Write-Step {
    param([string]$Message)
    Write-Host "==> $Message"
}

function Fail {
    param([string]$Message)
    throw $Message
}

function Invoke-Checked {
    param(
        [Parameter(Mandatory = $true)] [string]$FilePath,
        [string[]]$Arguments = @()
    )

    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) {
        Fail "命令执行失败，退出码 ${LASTEXITCODE}：$FilePath $($Arguments -join ' ')"
    }
}

function Resolve-BuildPath {
    param([string]$Path)
    if ([System.IO.Path]::IsPathRooted($Path)) {
        return [System.IO.Path]::GetFullPath($Path)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $RepoRoot $Path))
}

function Write-Utf8LfFile {
    param([string]$Path, [string]$Content)
    $lf = $Content.Replace("`r`n", "`n").Replace("`r", "`n")
    [System.IO.File]::WriteAllText($Path, $lf, $Utf8NoBom)
}

function Get-PythonCommand {
    if (-not [string]::IsNullOrWhiteSpace($env:PYTHON)) {
        return [pscustomobject]@{ FilePath = $env:PYTHON; Arguments = @() }
    }
    $candidates = @(
        [pscustomobject]@{ FilePath = "python"; Arguments = @() },
        [pscustomobject]@{ FilePath = "py"; Arguments = @("-3") },
        [pscustomobject]@{ FilePath = "python3"; Arguments = @() }
    )
    foreach ($candidate in $candidates) {
        try {
            & $candidate.FilePath @($candidate.Arguments) -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 8) else 1)" | Out-Null
            if ($LASTEXITCODE -eq 0) { return $candidate }
        } catch {
        }
    }
    Fail "找不到可用于测试流验证的 Python 3 解释器。"
}

function Get-ResolvedVersionData {
    $python = Get-PythonCommand
    $output = & $python.FilePath @($python.Arguments) ".github/scripts/resolve_build_version.py" "--include-dirty" "--format" "github"
    if ($LASTEXITCODE -ne 0) { Fail "无法解析测试流版本。" }
    $data = @{}
    foreach ($line in $output) {
        if ($line -match '^([^=]+)=(.*)$') { $data[$Matches[1]] = $Matches[2] }
    }
    if ([string]::IsNullOrWhiteSpace($data.version) -or [string]::IsNullOrWhiteSpace($data.version_code)) {
        Fail "无法解析测试流版本。"
    }
    return $data
}

function Get-TestAppApk {
    if (-not (Test-Path -LiteralPath $TestAppApkDir)) { return $null }
    Get-ChildItem -LiteralPath $TestAppApkDir -Filter "*-debug.apk" | Select-Object -First 1 -ExpandProperty FullName
}

function Resolve-AdbSuMode {
    if ($script:AdbSuMode) { return $script:AdbSuMode }

    foreach ($mode in @("su0", "su")) {
        $probe = if ($mode -eq "su0") { "su 0 sh -c 'id -u'" } else { "su -c 'id -u'" }
        $output = & adb shell $probe 2>$null
        $exitCode = $LASTEXITCODE
        if ($exitCode -eq 0 -and (($output -join "`n").Trim() -eq "0")) {
            $script:AdbSuMode = $mode
            return $mode
        }
    }
    Fail "设备没有可用的 adb su shell。"
}

function Invoke-AdbSu {
    param([string]$Command)
    $escaped = $Command.Replace("'", "'\''")
    $mode = Resolve-AdbSuMode
    $remoteCommand = if ($mode -eq "su0") { "su 0 sh -c '$escaped'" } else { "su -c '$escaped'" }
    $output = & adb shell $remoteCommand
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) { Fail "adb su 命令执行失败：$Command" }
    $output
}

function Invoke-DevicePreflight([string[]]$Options) {
    $python = Get-PythonCommand
    Invoke-Checked -FilePath $python.FilePath -Arguments (@($python.Arguments) + @(".github/tests/device-preflight.py") + $Options)
}

function Wait-DeviceBootCompleted([string]$Previous = "") {
    $options = @("boot")
    if ($Previous) { $options += @("--previous", $Previous) }
    Invoke-DevicePreflight $options
}

function Assert-ModuleRuntimeState {
    $options = @("module", "--abi", $ModuleAbi)
    if ($InstallModule -ne "0") { $options += @("--artifact", $moduleZip) }
    Invoke-DevicePreflight $options
}

Push-Location $RepoRoot
try {
    Write-Step "在 WSL 中构建并测试 Rust/Android 产物"
    $wsl = Get-Command wsl.exe -ErrorAction Stop
    Invoke-Checked -FilePath $wsl.Source -Arguments @(
        "--cd", $RepoRoot, "--exec", "bash", "-lc",
        'build_dir=$(wslpath -a "$1") || exit; shift; exec env SRX_TEST_BUILD_DIR="$build_dir" "$@"',
        "_", (Resolve-BuildPath $BuildDir),
        "RUN_DEVICE_SCENARIOS=0",
        "SRX_TEST_TARGET_TRIPLE=$TargetTriple",
        "SRX_TEST_MODULE_ABI=$ModuleAbi",
        "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=aarch64-linux-android29-clang",
        "CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=x86_64-linux-android29-clang",
        "bash", "scripts/verify-test-flow.sh"
    )

    $versionData = Get-ResolvedVersionData
    $version = [string]$versionData.version
    $buildRoot = Resolve-BuildPath $BuildDir
    $moduleZip = Join-Path $buildRoot "assets/storage.redirect.x-v$version-$ModuleAbi.zip"
    if (-not (Test-Path -LiteralPath $moduleZip -PathType Leaf)) {
        Fail "WSL 未生成测试模块 zip：$moduleZip"
    }
    $testAppApk = Get-TestAppApk
    if ([string]::IsNullOrWhiteSpace($testAppApk)) { Fail "在 $TestAppApkDir 下找不到测试应用 debug APK。" }

    if ($RunDeviceScenarios -eq "0") {
        Write-Host "RUN_DEVICE_SCENARIOS=0：已跳过设备场景套件。"
        exit 0
    }

    Write-Step "验证已连接设备和已安装模块状态"
    if (-not $env:ANDROID_SERIAL) {
        $serial = (& adb get-serialno | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or !$serial -or $serial -eq "unknown") { Fail "请显式指定测试设备 ANDROID_SERIAL" }
        $env:ANDROID_SERIAL = $serial
    }
    Invoke-DevicePreflight @("target")
    $beforeBoot = (Wait-DeviceBootCompleted | Out-String).Trim()

    if ($InstallModule -ne "0") {
        Write-Step "安装刚构建的模块 zip 并重启测试设备"
        $remoteZip = "/data/local/tmp/storage.redirect.x-test-flow.zip"
        Invoke-Checked -FilePath "adb" -Arguments @("push", $moduleZip, $remoteZip)
        Invoke-AdbSu "rm -rf /data/adb/modules_update/storage.redirect.x"
        $installCommand = "if [ -x /data/adb/ksu/bin/ksud ]; then /data/adb/ksu/bin/ksud module install '$remoteZip'; elif command -v ksud >/dev/null 2>&1; then ksud module install '$remoteZip'; else magisk --install-module '$remoteZip'; fi"
        Invoke-AdbSu $installCommand
        try { Invoke-AdbSu "rm -f '$remoteZip'" } catch { Write-Warning $_ }
        Invoke-AdbSu "sync"
        Invoke-Checked -FilePath "adb" -Arguments @("reboot")
        Wait-DeviceBootCompleted $beforeBoot
    }

    Assert-ModuleRuntimeState

    Invoke-DevicePreflight @("provider", "--seconds", "180")

    Write-Step "安装测试 APK"
    Invoke-Checked -FilePath "adb" -Arguments @("install", "-r", $testAppApk)
    Invoke-DevicePreflight @("apk", "--artifact", $testAppApk)

    Write-Step "运行 native 单元与 ZN 回调测试"
    $nativeResults = Join-Path $buildRoot "zn-results"
    $stageBoot = (Wait-DeviceBootCompleted | Out-String).Trim()
    $env:SRT_STAGE_ID = "$($env:ANDROID_SERIAL)/$stageBoot/$([guid]::NewGuid())"
    & python ".github/tests/run-zn-stage.py" (Join-Path $buildRoot "native") $ModuleAbi --output $nativeResults
    $nativeExit = $LASTEXITCODE
    if ($nativeExit -ne 0) {
        $resultPath = Join-Path $nativeResults "native-status.json"
        $receiptPath = Join-Path $nativeResults "native-cleanup.txt"
        if ($env:SRT_FAIL_FAST -ne "0" -or !(Test-Path $resultPath) -or !(Test-Path $receiptPath) -or
            (Get-Content $receiptPath -Raw).Trim() -ne $env:SRT_STAGE_ID -or
            (Get-Content $resultPath -Raw | ConvertFrom-Json).stage -ne $env:SRT_STAGE_ID) {
            exit $nativeExit
        }
    }

    Write-Step "运行设备场景套件"
    $env:MODULE_ZIP = $moduleZip
    $env:APP_APK = $testAppApk
    if ($env:SRX_DETACHED_SCENARIOS -match '^(1|true|TRUE|yes|YES)$') {
        $receipt = & "$RepoRoot/.github/tests/start-detached-scenarios.ps1" -RunRoot (Join-Path $buildRoot 'scenario-run') -Serial $env:ANDROID_SERIAL
        Write-Host "场景子进程已脱离启动 pid=$($receipt.ProcessId)"
        Write-Host "stdout=$($receipt.Stdout)"
        Write-Host "stderr=$($receipt.Stderr)"
        Write-Host "exit_marker=$($receipt.ExitFile)"
        exit $nativeExit
    }
    & pwsh -NoProfile -ExecutionPolicy Bypass -File ".github/tests/run-storage-redirect-scenarios.ps1"
    if ($LASTEXITCODE -ne 0) { Fail "设备场景套件执行失败。" }
    exit $nativeExit
} finally {
    Pop-Location
}
