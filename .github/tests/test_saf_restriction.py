"""Run the SAF primary-volume restriction override extracted from production Java."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_mount_metadata_scope import function_body


ROOT = Path(__file__).resolve().parents[2]


def method(source, signature):
    start = source.index(signature)
    return source[start:source.index("{", start)] + function_body(source, signature)


@unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
class SafRestrictionTest(unittest.TestCase):
    def test_primary_override_preserves_tree_boundaries(self):
        saf = (ROOT/"java_src/org/srx/hook/SafDocumentRows.java").read_text(encoding="utf8")
        hooker = (ROOT/"java_src/org/srx/hook/Hooker.java").read_text(encoding="utf8")
        methods = "\n".join((
            method(saf, "static Boolean primaryRestrictionOverride("),
            method(saf, "private static boolean isRestrictedCanonicalPath("),
            method(hooker, "public Object safRestrictedPathCallback("),
        )).replace("android.os.Process.myUid() / ANDROID_USER_ID_OFFSET", "0")
        fixture = r'''
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public class SafRestrictionFixture {
  static int backupCalls;
  static File testRoot;
  static int safRestrictionFallbackLogs;
  static Object[] hookSlots(Object[] args) { return args; }
  static Object callBackup(Object[] args) { backupCalls++; return Boolean.TRUE; }
  static class SafDocumentRows {
    /* SAF 目录限制方法 */
  }
  public static void main(String[] args) throws Throwable {
    File root = new File(args[0]);
    testRoot = root;
    check(Boolean.FALSE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Documents/SrxTree", root)), "ordinary folder was restricted");
    check(Boolean.FALSE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "", root)), "storage root restriction changed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Android/data/pkg", root)), "Android/data was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Android/obb/pkg", root)), "Android/obb was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Android/sandbox/pkg", root)), "Android/sandbox was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Documents/../Android/data/pkg", root)),
        "canonical restricted path was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Documents/escape/secret", root)),
        "canonical path escaping the emulated root was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Documents/missing", root)), "unverifiable directory was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "Documents/restricted/pkg", root)), "restricted identity was allowed");
    check(Boolean.TRUE.equals(SafDocumentRows.primaryRestrictionOverride(
        "primary", "ANDROID/DATA/pkg", root)), "unresolved or restricted spelling was allowed");
    check(SafDocumentRows.primaryRestrictionOverride(
        "uuid", "Documents/SrxTree", root) == null, "non-primary volume was overridden");
    Object result = new SafRestrictionFixture().safRestrictedPathCallback(
        new Object[] {new Object(), "primary", "Documents/SrxTree"});
    check(Boolean.FALSE.equals(result) && backupCalls == 0,
        "hook did not use the safe fallback: result=" + result + " backupCalls=" + backupCalls);
    result = new SafRestrictionFixture().safRestrictedPathCallback(
        new Object[] {new Object(), "uuid", "Documents/SrxTree"});
    check(Boolean.TRUE.equals(result) && backupCalls == 1, "non-primary path bypassed provider policy");
    System.out.println("OK");
  }
  static void check(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }
  /* SAF 目录限制回调 */
}
'''
        fixture = fixture.replace(
            "/* SAF 目录限制方法 */",
            methods[:methods.index("public Object safRestrictedPathCallback(")],
        ).replace(
            "/* SAF 目录限制回调 */",
            method(hooker, "public Object safRestrictedPathCallback(").replace(
                "android.os.Process.myUid() / ANDROID_USER_ID_OFFSET", "0"
            ).replace('new File("/storage/emulated/" + userId)', 'testRoot'),
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)/"emulated"
            for relative in ("Documents/SrxTree", "Android/data/pkg", "Android/obb/pkg", "Android/sandbox/pkg"):
                (root/relative).mkdir(parents=True, exist_ok=True)
            outside = Path(directory)/"outside"
            outside.mkdir()
            (root/"Documents/escape").symlink_to(outside, target_is_directory=True)
            (root/"Documents/restricted").symlink_to(root/"Android/data", target_is_directory=True)
            source = Path(directory)/"SafRestrictionFixture.java"
            source.write_text(fixture, encoding="utf8")
            logger = Path(directory)/"android/util/Log.java"
            logger.parent.mkdir(parents=True)
            logger.write_text(
                "package android.util; public final class Log { "
                "public static int w(String tag, String message) { return 0; } }",
                encoding="utf8",
            )
            subprocess.run(["javac", "-d", directory, str(logger), str(source)], check=True, timeout=45)
            subprocess.run(
                ["java", "-ea", "-cp", directory, "SafRestrictionFixture", str(root)],
                check=True,
                timeout=30,
            )


if __name__ == "__main__":
    unittest.main()
