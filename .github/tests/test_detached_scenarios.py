import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest


@unittest.skipUnless(os.name == 'nt' and shutil.which('pwsh'), 'requires Windows CIM and PowerShell')
class DetachedScenarios(unittest.TestCase):
    def test_cancellation_at_each_checkpoint_keeps_cleanup_and_exit_receipt(self):
        import importlib.util
        here = Path(__file__).resolve().parent
        spec = importlib.util.spec_from_file_location('audit', here/'run-disposable-audit.py')
        audit = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(audit)
        source = (here/'run-storage-redirect-scenarios.ps1').read_text(encoding='utf8')
        checkpoint = source[source.index('function Test-RunCancellation('):source.index('function Get-RunPlan {')]
        with tempfile.TemporaryDirectory(prefix='srx-cancel-') as directory:
            base = Path(directory); scripts = base/'.github/tests'; scripts.mkdir(parents=True)
            shutil.copyfile(here/'start-detached-scenarios.ps1', scripts/'start-detached-scenarios.ps1')
            (scripts/'run-storage-redirect-scenarios.ps1').write_text('param([string]$Serial)\n'+checkpoint+'''
$code = 0
try {
    foreach ($phase in 'prepare','execute') { if (Test-RunCancellation $phase) { throw [OperationCanceledException]::new() } }
    Write-Host 'PASS [scenario] id=1'
} catch [OperationCanceledException] { $code = 130 } finally {
    Write-Host '== 清理测试产物 =='
    if (Test-RunCancellation cleanup) { $code = 130 }
    [IO.File]::WriteAllText((Join-Path $env:SRT_ARTIFACT_DIR 'restored'), $Serial)
}
if ($code -eq 0) { Write-Host 'ALL_SCENARIOS_PASSED' }; exit $code
''', encoding='utf8')
            audit.HERE = scripts
            for phase in (None, 'prepare', 'execute', 'cleanup'):
                with self.subTest(phase=phase):
                    run = base/(phase or 'normal'); run.mkdir()
                    audit.detached_trial(run, {'ANDROID_SERIAL':'test-device','SRT_DISPOSABLE_DEVICE':'1'}, phase)
                    marker, = run.glob('*/restored')
                    self.assertEqual('test-device', marker.read_text())

    def test_detached_children_keep_their_own_serial_and_status(self):
        with tempfile.TemporaryDirectory(prefix="srx detached '") as directory:
            root = Path(directory)
            scripts = root/'.github/tests'
            scripts.mkdir(parents=True)
            launcher = scripts/'start-detached-scenarios.ps1'
            shutil.copyfile(Path(__file__).with_name(launcher.name), launcher)
            (scripts/'run-storage-redirect-scenarios.ps1').write_text('''param([string]$Serial)
if ($Serial -ne $env:ANDROID_SERIAL -or $env:SRT_FAIL_FAST -ne '0') {exit 98}
if (($Serial -eq 'target-a' -and (Test-Path Env:ADB_SERVER_SOCKET)) -or ($Serial -eq 'target-b' -and $env:ADB_SERVER_SOCKET -ne 'tcp:6064')) {exit 97}
try { Write-Output "target=$Serial"; if ($Serial -eq 'target-b') { exit 23 }; exit 0 }
finally { [IO.File]::WriteAllText((Join-Path $env:SRT_ARTIFACT_DIR 'cleanup'), $Serial) }
''', encoding='utf8')
            receipts = []
            for serial in ('target-a', 'target-b'):
                child_env = os.environ.copy()
                child_env.pop('ADB_SERVER_SOCKET', None)
                if serial == 'target-b': child_env['ADB_SERVER_SOCKET'] = 'tcp:6064'
                run = subprocess.run(['pwsh','-NoProfile','-NonInteractive','-Command',
                    '& $env:SRX_LAUNCH -RunRoot $env:SRX_OUT -Serial $env:SRX_TARGET | ConvertTo-Json -Compress'],
                    env=child_env | {'SRX_LAUNCH':str(launcher), 'SRX_OUT':str(root/'runs'), 'SRX_TARGET':serial},
                    check=True, capture_output=True, text=True, timeout=45)
                receipts.append(json.loads(run.stdout))
            self.assertNotEqual(receipts[0]['ExitFile'], receipts[1]['ExitFile'])
            for receipt, serial, code in zip(receipts, ('target-a','target-b'), (0,23)):
                marker = Path(receipt['ExitFile'])
                end = time.monotonic()+45
                while not marker.is_file() and time.monotonic()<end: time.sleep(.1)
                self.assertEqual(code, int(marker.read_text()))
                self.assertEqual(serial, (marker.parent/'cleanup').read_text())
                self.assertEqual('target='+serial, Path(receipt['Stdout']).read_text().strip())
