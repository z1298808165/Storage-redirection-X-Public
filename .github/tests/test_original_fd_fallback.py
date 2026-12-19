"""Issue #26 残留问题回归：集合 URI 的原图 fd 请求必须有兜底。"""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_mount_metadata_scope import function_body

ROOT = Path(__file__).resolve().parents[2]
HOOKER = ROOT / "java_src/org/srx/hook/Hooker.java"
JAVAC = shutil.which("javac")
JAVA = shutil.which("java")


def method(source: str, signature: str) -> str:
    start = source.index(signature)
    return source[start : source.index("{", start)] + function_body(source, signature)


@unittest.skipUnless(JAVAC and JAVA, "需要 JDK 执行原图 fd 回归")
class OriginalFdFallbackTest(unittest.TestCase):
    def setUp(self):
        self.source = HOOKER.read_text(encoding="utf-8")

    def test_fallback_is_wired_and_narrow(self):
        callback = function_body(self.source, "public Object providerOpenCallback(")
        self.assertEqual(2, callback.count("fallbackOriginalFileDescriptor("))
        self.assertIn("logOpenFallback", callback)
        fallback = method(self.source, "private static Object fallbackOriginalFileDescriptor(")
        self.assertIn("failure instanceof FileNotFoundException", fallback)
        self.assertIn("Failed to fetch original file descriptor", fallback)
        self.assertIn("isOriginalFileDescriptorRequest", fallback)
        self.assertIn("logOpenFallbackGuard", fallback)
        self.assertIn("isReadOnlyMediaSource(captured.pfd)", fallback)
        dup = method(self.source, "private static ParcelFileDescriptor dupOriginalFileDescriptor(")
        self.assertIn("ParcelFileDescriptor.dup", dup)
        request = method(self.source, "private static boolean isOriginalFileDescriptorRequest(")
        self.assertIn('"openTypedAssetFile".equals(method.getName())', request)
        self.assertIn('uri.getPath()', request)
        self.assertIn('endsWith("/file")', request)
        capture = method(self.source, "private static void captureMediaSourceFileDescriptor(")
        self.assertIn("isOriginalFileDescriptorRequest(method, actualArgs)", capture)
        self.assertIn("originalFileDescriptorArgument(actualArgs)", capture)
        self.assertIn("dupOriginalFileDescriptor(source)", capture)
        self.assertNotIn("String.valueOf(actualArgs[0])", capture)
        self.assertNotIn("isOriginalFileDescriptorPath", self.source)

    def test_java_fallback_behavior(self):
        signatures = [
            "private static final class LogWindow",
            "public Object providerOpenCallback(",
            "private static boolean mayFallbackOriginalFileDescriptor(",
            "private static Object fallbackOriginalFileDescriptor(",
            "private static boolean isReadOnlyMediaSource(",
            "private static boolean isOriginalFileDescriptorRequest(",
            "private static boolean hasOriginalFileDescriptorArgument(",
            "private static ParcelFileDescriptor originalFileDescriptorArgument(",
            "private static ParcelFileDescriptor dupOriginalFileDescriptor(",
            "private static void logOpenFallback(",
            "private static void logOpenFallbackGuard(",
            "private static Object wrapOpenResult(ParcelFileDescriptor pfd)",
        ]
        methods = "\n".join(method(self.source, signature) for signature in signatures)
        fixture = r'''
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

public class OriginalFdFixture {
  static final String ANDROID_CONTENT_SCHEME = "content";
  static final String FILE_DESCRIPTOR_BUNDLE_KEY = "file_descriptor";
  static volatile boolean shouldLogValue;
  static volatile int delegateCount;

  static class FuseReadOnlyRequest { String path; }
  static class SourceFdCapture {
    final ParcelFileDescriptor pfd;
    final String path;
    final long size;
    final long elapsedMs;
    SourceFdCapture(ParcelFileDescriptor pfd, String path, long size, long elapsedMs) {
      this.pfd=pfd; this.path=path; this.size=size; this.elapsedMs=elapsedMs;
    }
  }

  static class OpenRequest {
    final Uri uri;
    final String mode;
    OpenRequest(Uri uri, String mode) { this.uri = uri; this.mode = mode; }
  }

  static class HookerFixture {
    Method target;
    Throwable backupFailure;
    Object backupResult;
    SourceFdCapture capturedSource;

    Object callBackup(Object[] args) throws Throwable {
      if (backupFailure != null) throw backupFailure;
      return backupResult;
    }
    Object callBackupPassthrough(Object[] args) throws Throwable { return callBackup(args); }
    Object callBackupWithProviderPassthrough(Object[] args) throws Throwable { return callBackup(args); }
    SourceFdCapture takeRecentMediaSourceFd(int uid) {
      SourceFdCapture value=capturedSource; capturedSource=null; return value;
    }
    void closeQuietly(Object value) {}
    boolean isInsideProviderInternalCall() { return false; }
    boolean isMediaProviderHookerOrReceiver(Object hooker, Object[] args) { return true; }
    boolean hasMediaStoreUriArg(Object[] args) { return true; }
    boolean redirectEnabled = true;
    boolean autoCapture = false;
    String capturePath = "/storage/emulated/0/DCIM/Camera/IMG.jpg";
    int captureCalls;
    boolean isRedirectEnabledForCallerUid(int uid) { return redirectEnabled; }
    void logOpenArgs(Object hooker, Object[] args, int uid, int pid, boolean enabled) {}
    void logOpenBackupFailure(int uid, Throwable failure) {}
    void logOpenResult(String kind, Object result) {}
    void enterProviderCallerScope(Object[] args, int uid, int pid) {}
    void exitCallerScope() {}
    void enterProviderInternalCall() {}
    void exitProviderInternalCall() {}
    void recordProviderOpenPath(Object hooker, Object[] raw, Object[] actual, int uid, int pid) {}
    void recordProviderOpenSuccess(Object hooker, Object[] raw, Object[] actual, Object result, int uid) {}
    void completeDirectMediaWriteFromSource(Object hooker, Object[] raw, Object[] actual, Object result, int uid) {}
    FuseReadOnlyRequest parseProviderOpenReadOnlyRequest(Object hooker, Object[] raw, Object[] actual, int uid) { return null; }
    boolean recordReadOnlyProviderOpenIfNeeded(FuseReadOnlyRequest request) { return false; }
    void logProviderOpenReadOnlyDeny(FuseReadOnlyRequest request) {}
    FileNotFoundException readOnlyOpenException(String path) { return new FileNotFoundException(); }
    OpenRequest parseOpenRequest(String name, Object[] args) { return new OpenRequest(Uri.parse("content://media/external/file"), "r"); }
    Object providerReceiver(Object[] args) { return null; }
    boolean isSingleItemMediaUri(Uri uri) { return false; }
    boolean callerOwnsMediaRow(Object provider, Uri uri) { return false; }
    void captureMediaSourceFileDescriptor(Object hooker, Object[] args, int uid) {
      captureCalls++;
      if (autoCapture && capturedSource == null) {
        capturedSource = new OriginalFdFixture.SourceFdCapture(
            new Pfd(capturePath, 77), capturePath, 1, 0);
      }
    }
    Object tryOpenMappedMediaFile(Object[] args, int uid, int pid) { return null; }
    Object[] unwrapArgs(Object[] args) {
      return args != null && args.length == 1 && args[0] instanceof Object[]
          ? (Object[]) args[0] : args;
    }
    /* 注入生产方法 */
  }

  static class Pfd extends ParcelFileDescriptor {
    final String path;
    final int fd;
    boolean closed;
    final String resolved;
    Pfd(String path, int fd) { this(path, fd, path); }
    Pfd(String path, int fd, String resolved) { this.path = path; this.fd = fd; this.resolved = resolved; }
    public FileDescriptor getFileDescriptor() { return new FileDescriptor(); }
    public int getFd() { return fd; }
    public long getStatSize() { return 1; }
    public void close() { closed = true; }
  }

  static boolean shouldLog() { return shouldLogValue; }
  static void logInfo(String message) { delegateCount++; }
  static String describeFailure(Throwable failure) { return failure.getClass().getName(); }
  static String sourceFileDescriptorPath(ParcelFileDescriptor pfd) {
    if (!(pfd instanceof Pfd)) return null;
    return ((Pfd) pfd).resolved;
  }
  static boolean isAfd(Object value) {
    return value != null && AssetFileDescriptor.class.isAssignableFrom(value.getClass());
  }
  static void check(boolean value, String message) {
    if (!value) throw new AssertionError(message);
  }

  public static void main(String[] args) throws Throwable {
    HookerFixture.LogWindow requests = new HookerFixture.LogWindow();
    HookerFixture.LogWindow delegates = new HookerFixture.LogWindow();
    for (int n = 1; n <= 96; n++) check(requests.next(100000) == n, "原图采样计数异常");
    check(requests.next(159999) == 0, "额度用完后仍记录");
    check(delegates.next(159999) == 1, "委托额度被原图请求占用");
    check(requests.next(160000) == 1, "下一窗口没有恢复采样");
    HookerFixture hooker = new HookerFixture();
    hooker.target = OriginalFdFixture.class.getMethod("openTypedAssetFile", Uri.class, String.class, Bundle.class);
    hooker.backupFailure = new FileNotFoundException("Failed to fetch original file descriptor");

    Pfd source = new Pfd("/storage/emulated/0/DCIM/Camera/IMG.jpg", 42, "/proc/5570/fd/206");
    Bundle bundle = new Bundle();
    bundle.putParcelable(FILE_DESCRIPTOR_BUNDLE_KEY, source);
    Object[] openArgs = { Uri.parse("content://media/external/file"), "*/*", bundle, null };

    hooker.capturedSource = new OriginalFdFixture.SourceFdCapture(source, "/proc/5570/fd/206", 1, 0);
    Object fallback = hooker.providerOpenCallback(openArgs);
    check(isAfd(fallback), "原始 fd 兜底未返回 AssetFileDescriptor");

    hooker.capturedSource = new OriginalFdFixture.SourceFdCapture(source, "/proc/5570/fd/206", 1, 0);
    shouldLogValue = true;
    delegateCount = 0;
    check(isAfd(hooker.providerOpenCallback(openArgs)), "详细日志路径兜底失败");
    check(delegateCount > 0, "详细日志下 guard 未记录");

    shouldLogValue = false;
    hooker.capturedSource = null;
    hooker.backupFailure = null;
    hooker.backupResult = new AssetFileDescriptor(null, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    Object original = hooker.providerOpenCallback(openArgs);
    check(original == hooker.backupResult, "原版成功路径不应被兜底替换");

    hooker.backupFailure = new IllegalStateException("other failure");
    try {
      hooker.providerOpenCallback(openArgs);
      throw new AssertionError("非 fd 错误不应静默兜底");
    } catch (IllegalStateException expected) {
    }

    hooker.backupFailure = new IllegalStateException("other failure again");
    hooker.capturedSource = new OriginalFdFixture.SourceFdCapture(source, "/proc/5570/fd/206", 1, 0);
    try {
      hooker.providerOpenCallback(openArgs);
      throw new AssertionError("非目标异常不应静默兜底");
    } catch (IllegalStateException expected) {
    }
    check(hooker.capturedSource != null, "非目标异常不应消费已捕获 fd");
    hooker.capturedSource = null;

    hooker.backupFailure = new FileNotFoundException("Failed to fetch original file descriptor");
    hooker.capturedSource = null;
    try {
      hooker.providerOpenCallback(openArgs);
      throw new AssertionError("没有已捕获 fd 不应兜底");
    } catch (FileNotFoundException expected) {
    }

    // 两条入口都要保留可写 fd 的系统异常，也不能把仅路径句柄当作只读文件。
    hooker.autoCapture = true;
    for (boolean enabled : new boolean[] {true, false}) {
      hooker.redirectEnabled = enabled;
      for (int flags : new int[] {1, 2, 3, 0x402, 0x200000, -1, -2}) {
        android.system.Os.flags = flags;
        try {
          hooker.providerOpenCallback(openArgs);
          throw new AssertionError("错误地补偿了不可读或可写句柄: " + flags);
        } catch (FileNotFoundException expected) {
          check(expected == hooker.backupFailure, "必须保留系统原始异常");
        }
        check(hooker.capturedSource == null, "异常分支未取走临时副本");
      }
      for (String path : new String[] {null, "/some/image", "/other/data.unknown", "/proc/5570/fd/206"}) {
        hooker.capturePath = path;
        android.system.Os.flags = 0x8000;
        check(isAfd(hooker.providerOpenCallback(openArgs)), "只读兜底不能依赖扩展名或路径");
        android.system.Os.flags = 2;
        try {
          hooker.providerOpenCallback(openArgs);
          throw new AssertionError("无已知格式时也不能改变可写句柄的转换结果");
        } catch (FileNotFoundException expected) {
          check(expected == hooker.backupFailure, "保留可写句柄的原始异常");
        }
      }
      android.system.Os.flags = 2;
      Throwable saved = hooker.backupFailure;
      hooker.backupFailure = null;
      check(hooker.providerOpenCallback(openArgs) == hooker.backupResult, "可写原生成功不能改写");
      hooker.backupFailure = saved;
      hooker.capturedSource = null;
    }
    android.system.Os.flags = 0;
    hooker.redirectEnabled = false;
    hooker.autoCapture = true;
    hooker.captureCalls = 0;
    hooker.capturedSource = null;
    hooker.backupFailure = new FileNotFoundException("Failed to fetch original file descriptor");
    Object disabledFallback = hooker.providerOpenCallback(openArgs);
    check(isAfd(disabledFallback), "未开启重定向时原图 fd 兜底失败");
    check(hooker.captureCalls == 1, "未开启重定向时未捕获原图 fd");
    hooker.redirectEnabled = true;
    hooker.autoCapture = false;
    hooker.capturedSource = null;

    hooker.target = OriginalFdFixture.class.getMethod("targetOpenMethod", Uri.class, String.class, Bundle.class);
    bundle.putParcelable(FILE_DESCRIPTOR_BUNDLE_KEY, source);
    try {
      hooker.providerOpenCallback(openArgs);
      throw new AssertionError("非 openTypedAssetFile 不应兜底");
    } catch (FileNotFoundException expected) {
    }

    System.out.println("OK");
  }

  public static void openTypedAssetFile(Uri uri, String mode, Bundle opts) {}
  public static void targetOpenMethod(Uri uri, String mode, Bundle opts) {}
}
'''
        fixture = fixture.replace("/* 注入生产方法 */", methods)
        with tempfile.TemporaryDirectory(prefix="original-fd-") as directory:
            root = Path(directory)
            android = root / "android"
            for package in ("content/res", "net", "os", "system", "util"):
                (android / package).mkdir(parents=True, exist_ok=True)
            def write(relative, body):
                (android / relative).write_text(body, encoding="utf-8")
            write("system/OsConstants.java", """
package android.system;
public class OsConstants {
  public static final int F_GETFL = 3, O_ACCMODE = 3, O_RDONLY = 0;
}
""")
            write("system/ErrnoException.java", """
package android.system;
public class ErrnoException extends Exception {}
""")
            write("system/Os.java", """
package android.system;
public class Os {
  public static int flags;
  public static int fcntlInt(java.io.FileDescriptor fd, int cmd, int arg) throws ErrnoException {
    if (cmd != OsConstants.F_GETFL || fd == null) throw new AssertionError();
    if (flags == -1) throw new ErrnoException();
    if (flags == -2) throw new IllegalStateException();
    return flags;
  }
}
""")
            write("net/Uri.java", """
package android.net;
public class Uri {
  private final String value;
  private Uri(String value) { this.value = value; }
  public static Uri parse(String value) { return new Uri(value); }
  public String getScheme() { return value.startsWith("content:") ? "content" : null; }
  public String getAuthority() { return value.contains("://media/") ? "media" : null; }
  public String getLastPathSegment() { String[] parts=value.split("/"); return parts[parts.length-1]; }
  public String getPath() { int at=value.indexOf("//"); int slash=value.indexOf("/", at+2); return slash < 0 ? "" : value.substring(slash); }
  public String toString() { return value; }
}
""")
            write("os/ParcelFileDescriptor.java", """
package android.os;
import java.io.FileDescriptor;
public class ParcelFileDescriptor {
  public static ParcelFileDescriptor dup(FileDescriptor fd) { return new ParcelFileDescriptor(); }
  public FileDescriptor getFileDescriptor() { return new FileDescriptor(); }
  public int getFd() { return -1; }
  public long getStatSize() { return -1; }
  public void close() {}
}
""")
            write("os/Binder.java", """
package android.os;
public class Binder {
  public static int getCallingUid() { return 10171; }
  public static int getCallingPid() { return 1; }
}
""")
            write("os/Bundle.java", """
package android.os;
public class Bundle {
  private final java.util.Map<String,Object> values = new java.util.HashMap<>();
  public void putParcelable(String key, Object value) { values.put(key, value); }
  public void remove(String key) { values.remove(key); }
  public Object getParcelable(String key) { return values.get(key); }
  public boolean containsKey(String key) { return values.containsKey(key); }
  public boolean isEmpty() { return values.isEmpty(); }
  public boolean hasFileDescriptor(String key) { return values.get(key) instanceof ParcelFileDescriptor; }
  public long getSize(String key) { return 0; }
}
""")
            write("util/Log.java", """
package android.util;
public class Log {
  public static int i(String tag, String message) { return 0; }
  public static int w(String tag, String message) { return 0; }
}
""")
            write("content/res/AssetFileDescriptor.java", """
package android.content.res;
import android.os.ParcelFileDescriptor;
public class AssetFileDescriptor {
  public static final long UNKNOWN_LENGTH = -1;
  private final ParcelFileDescriptor pfd;
  public AssetFileDescriptor(ParcelFileDescriptor pfd, long start, long length) { this.pfd=pfd; }
  public ParcelFileDescriptor getParcelFileDescriptor() { return pfd; }
  public long getStartOffset() { return 0; }
  public long getLength() { return UNKNOWN_LENGTH; }
  public void close() {}
}
""")
            source = root / "OriginalFdFixture.java"
            source.write_text(fixture, encoding="utf-8")
            compile_result = subprocess.run(
                [JAVAC, "-encoding", "UTF-8", "-cp", str(root), str(source)],
                cwd=root, capture_output=True, timeout=60,
            )
            self.assertEqual(0, compile_result.returncode, compile_result.stderr)
            result = subprocess.run(
                [JAVA, "-ea", "-cp", str(root), "OriginalFdFixture"],
                cwd=root, capture_output=True, timeout=30,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()