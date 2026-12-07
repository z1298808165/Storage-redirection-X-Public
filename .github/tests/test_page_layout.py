from pathlib import Path
import runpy
import struct
import tempfile
import unittest
from unittest import mock
import zipfile


layout = runpy.run_path(str(Path(__file__).resolve().parents[1] / "scripts/check_page_layout.py"))


def elf(machine, relro_start=0x4000, relro_size=0x2000, load_start=0, load_size=0x6000, align=16384):
    header = bytearray(64)
    header[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", header, 18, machine)
    struct.pack_into("<Q", header, 32, 64)
    struct.pack_into("<HH", header, 54, 56, 2)
    return (header + struct.pack("<IIQQQQQQ", 1, 6, 0, load_start, 0, 176, load_size, align)
            + struct.pack("<IIQQQQQQ", 0x6474e552, 4, 0, relro_start, 0, 0, relro_size, 1))


class PageLayoutTests(unittest.TestCase):
    def test_load_and_relro_are_independent(self):
        check = layout["check_elf"]
        check(elf(62), "x86_64")
        check(elf(62, 0xB000, 0x2000, 0x8000, 0x5000), "x86_64")
        for bad in (elf(62, 0x5000), elf(62, 0xA000, 0x1000, 0x8000, 0x5000),
                    elf(62, align=4096), elf(183), elf(62)[:90]):
            with self.assertRaises(ValueError):
                check(bad, "x86_64")
        elf32 = bytearray(84)
        elf32[:6] = b"\x7fELF\x01\x01"
        struct.pack_into("<H", elf32, 18, 40)
        struct.pack_into("<I", elf32, 28, 52)
        struct.pack_into("<HH", elf32, 42, 32, 1)
        struct.pack_into("<IIIIIIII", elf32, 52, 1, 0, 0, 0, 52, 52, 5, 4096)
        with self.assertRaisesRegex(ValueError, "PT_LOAD"):
            check(elf32, "armeabi-v7a")

    def test_only_stored_apk_entries_need_zip_padding(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "manager.apk"
            for method in (zipfile.ZIP_DEFLATED, zipfile.ZIP_STORED):
                with zipfile.ZipFile(path, "w", compression=method) as archive:
                    for abi, machine in (("x86_64", 62), ("arm64-v8a", 183)):
                        archive.writestr(f"lib/{abi}/library.so", elf(machine))
                if method == zipfile.ZIP_STORED:
                    with self.assertRaisesRegex(ValueError, "unaligned stored"):
                        layout["check_archive"](path)
                else:
                    layout["check_archive"](path)

    def test_manager_receipt_requires_cold_native_launch_of_exact_package(self):
        gate = runpy.run_path(str(Path(__file__).with_name("check-manager-pages.py")))["cold_start"]
        pkg = "org.srx.manager.debug"
        with tempfile.TemporaryDirectory() as tmp:
            artifact = Path(tmp) / "manager.apk"
            artifact.write_bytes(b"candidate")
            digest = gate.__globals__["hashlib"].sha256(artifact.read_bytes()).hexdigest()
            for fail in (None, "digest", "compat", "absent", "warning", "warm", "page", "anr"):
                def adb(command, **kwargs):
                    self.assertEqual(command[:3], ["adb", "-s", "emulator-5554"])
                    last = command[-1]
                    if last.startswith("getprop"): return "1\n" + ("4096" if fail == "page" else "16384")
                    if last.startswith("date"): return "11-30 12:00:00.000"
                    if "install" in command: return "Success"
                    if last.startswith("pm path"): return "package:/data/app/test/base.apk"
                    if last.startswith("sha256sum"): return "wrong" if fail == "digest" else digest
                    if last.startswith("am force-stop"): return ""
                    if last.startswith("am start"):
                        self.assertEqual(120, kwargs["timeout"])
                        return "Status: ok\nLaunchState: " + ("WARM" if fail == "warm" else "COLD")
                    if last.startswith("dumpsys window"): return f"mCurrentFocus=Window{{id u0 {pkg}/org.srx.manager.MainActivity}}"
                    if last.startswith("dumpsys package"): return "" if fail == "absent" else "pageSizeCompat=" + ("256" if fail == "compat" else "0")
                    if "logcat" in command: return {"warning": "Showing PageSizeMismatchDialog for package "+pkg, "anr": "ANR in "+pkg}.get(fail, "")
                    raise AssertionError(command)

                with self.subTest(fail=fail), mock.patch.dict(gate.__globals__, check_archive=lambda path: None), mock.patch.dict("os.environ", ANDROID_SERIAL="emulator-5554", SRT_DISPOSABLE_DEVICE="1"), mock.patch("subprocess.check_output", side_effect=adb):
                    if fail:
                        with self.assertRaises(ValueError):
                            gate(artifact, pkg, Path(tmp)/"record.json")
                    else:
                        self.assertEqual(digest, gate(artifact, pkg, Path(tmp)/"record.json")["sha256"])
