"""verify-disabled-original-fd.py 的行为测试。"""

import importlib.util
from pathlib import Path
import sys
import unittest

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
script = HERE / "verify-disabled-original-fd.py"
spec = importlib.util.spec_from_file_location("verify_disabled_original_fd", script)
module = importlib.util.module_from_spec(spec)
assert spec.loader is not None
sys.modules[spec.name] = module
spec.loader.exec_module(module)


class DisabledOriginalFdVerifierTest(unittest.TestCase):
    def test_accepts_fallback_without_backup_failure(self):
        result = "PASS [mediastore_open_typed_collection] x caller_uid=10171 caller_pid=42\n"
        log = "\n".join([
            "12-17 20:00:00.000  43  400 I SRX: java open target=MediaProvider#openTypedAssetFile(android.net.Uri,java.lang.String,android.os.Bundle,android.os.CancellationSignal) caller_uid=10171 caller_pid=42 redirect_enabled=false args=[uri=content://media/external/file, String=*/*, Bundle{file_descriptor={ParcelFileDescriptor: X}}, null]",
            "12-17 20:00:00.001  43  400 I SRX: java open fallback reason=original_fd_fallback caller_uid=10171",
            "12-17 20:00:00.002  43  400 I SRX: java open result source=original_fd_fallback class=android.content.res.AssetFileDescriptor fd=7 len=10 start=0",
        ])
        self.assertTrue(module.verified(result, log, "43"))

    def test_rejects_backup_failure(self):
        result = "PASS [mediastore_open_typed_collection] x caller_uid=10171 caller_pid=42\n"
        log = "\n".join([
            "12-17 20:00:00.000  43  400 I SRX: java open target=MediaProvider#openTypedAssetFile(android.net.Uri,java.lang.String,android.os.Bundle,android.os.CancellationSignal) caller_uid=10171 caller_pid=42 redirect_enabled=false args=[uri=content://media/external/file, String=*/*, Bundle{file_descriptor={ParcelFileDescriptor: X}}, null]",
            "12-17 20:00:00.001  43  400 I SRX: java open fallback reason=original_fd_fallback caller_uid=10171",
            "12-17 20:00:00.002  43  400 W SRX: java open backup failure caller_uid=10171 kind=java.io.FileNotFoundException: Failed to fetch original file descriptor",
        ])
        self.assertFalse(module.verified(result, log, "43"))

    def test_rejects_redirect_enabled_true(self):
        result = "PASS [mediastore_open_typed_collection] x caller_uid=10171 caller_pid=42\n"
        log = "\n".join([
            "12-17 20:00:00.000  43  400 I SRX: java open target=MediaProvider#openTypedAssetFile(android.net.Uri,java.lang.String,android.os.Bundle,android.os.CancellationSignal) caller_uid=10171 caller_pid=42 redirect_enabled=true args=[uri=content://media/external/file, String=*/*, Bundle{file_descriptor={ParcelFileDescriptor: X}}, null]",
            "12-17 20:00:00.001  43  400 I SRX: java open fallback reason=original_fd_fallback caller_uid=10171",
        ])
        self.assertFalse(module.verified(result, log, "43"))


if __name__ == "__main__":
    unittest.main()