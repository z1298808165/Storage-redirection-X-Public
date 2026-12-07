[CmdletBinding(DefaultParameterSetName='Start')]
param(
    [Parameter(Mandatory,ParameterSetName='Start')][string]$RunRoot,
    [Parameter(Mandatory,ParameterSetName='Start')][string]$Serial,
    [Parameter(Mandatory,ParameterSetName='Worker')][string]$Request
)
$ErrorActionPreference = 'Stop'
$shell = (Get-Command pwsh -ErrorAction Stop).Source
if ($PSCmdlet.ParameterSetName -eq 'Worker') {
    $dir = Split-Path -Parent $Request
    $code = 1
    try {
        $settings = Get-Content -LiteralPath $Request -Raw | ConvertFrom-Json -AsHashtable
        foreach ($key in $settings.Keys) {
            if ($null -eq $settings[$key]) { Remove-Item -LiteralPath "Env:$key" -ErrorAction SilentlyContinue }
            else { [Environment]::SetEnvironmentVariable($key, $settings[$key], 'Process') }
        }
        Set-Location -LiteralPath (Join-Path $PSScriptRoot '../..')
        $env:SRX_DETACHED_ENTRY = Join-Path $PSScriptRoot 'run-storage-redirect-scenarios.ps1'
        $OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
        & $shell -NoProfile -NonInteractive -Command '$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); & $env:SRX_DETACHED_ENTRY -Serial $env:ANDROID_SERIAL; exit $LASTEXITCODE' > (Join-Path $dir 'stdout.log') 2> (Join-Path $dir 'stderr.log')
        $code = $LASTEXITCODE
    } finally {
        [IO.File]::WriteAllText((Join-Path $dir 'exit.tmp'), [string]$code)
        [IO.File]::Move((Join-Path $dir 'exit.tmp'), (Join-Path $dir 'exit.txt'))
    }
    exit $code
}
$dir = [IO.Directory]::CreateDirectory((Join-Path $RunRoot ([guid]::NewGuid().ToString('N')))).FullName
$requestPath = Join-Path $dir 'request.json'
$settings = @{ ANDROID_SERIAL=$Serial; Path=$env:Path; SRT_FAIL_FAST='0'; SRT_ARTIFACT_DIR=$dir; SRT_DETACHED_RUN_DIR=$dir }
foreach ($key in 'SRT_DISPOSABLE_DEVICE','SRT_DEDICATED_DEVICE','SRT_SCENARIOS','SRT_VERSION_SCENARIO_EXCLUDE','SRT_AUDIT_PAUSE_AT','ADB_SERVER_SOCKET','ANDROID_ADB_SERVER_PORT','ADB_VENDOR_KEYS','MODULE_ZIP','APP_APK') {
    $settings[$key] = [Environment]::GetEnvironmentVariable($key)
}
[IO.File]::WriteAllText($requestPath, ($settings | ConvertTo-Json -Compress))
$startup = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow=[uint16]0 }
$command = '"{0}" -NoProfile -NonInteractive -File "{1}" -Request "{2}"' -f $shell,$PSCommandPath,$requestPath
$child = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine=$command; ProcessStartupInformation=$startup }
if ($child.ReturnValue -ne 0) { throw "Cannot dispatch detached runner: $($child.ReturnValue)" }
[pscustomobject]@{ ProcessId=$child.ProcessId; ExitFile=(Join-Path $dir 'exit.txt'); Stdout=(Join-Path $dir 'stdout.log'); Stderr=(Join-Path $dir 'stderr.log') }
