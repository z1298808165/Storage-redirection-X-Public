// SPDX-License-Identifier: Apache-2.0
// LSPlant Java hook 目标与回调：承接存储路径、MediaProvider 行和 SAF 文档结果处理。

package org.srx.hook;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.AbstractCursor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Hooker {
  private static final String HIDDEN_ROW_SENTINEL = "\u001FSRX_HIDDEN_ROW";
  private static final String READ_ONLY_DENIED_SENTINEL_PREFIX = "__SRX_READ_ONLY_DENIED__:";
  private static final String ANDROID_CONTENT_SCHEME = "content";
  private static final String FILE_DESCRIPTOR_BUNDLE_KEY = "file_descriptor";
  private static final int ANDROID_USER_ID_OFFSET = 100000;
  private static final int ANDROID_APP_UID_START = 10000;
  private static final String[] PUBLIC_MEDIA_ROOTS = {
    "Alarms",
    "Audiobooks",
    "DCIM",
    "Documents",
    "Download",
    "Movies",
    "Music",
    "Notifications",
    "Pictures",
    "Podcasts",
    "Recordings",
    "Ringtones"
  };
  private static final String[] MEDIA_PROVIDER_CLASS_NAMES = {
    "com.android.providers.media.MediaProvider",
    "com.android.providers.media.module.MediaProvider",
    "com.google.android.providers.media.MediaProvider",
    "com.google.android.providers.media.module.MediaProvider"
  };
  private static final String[] MEDIA_FILE_UTILS_CLASS_NAMES = {
    "android.os.FileUtils",
    "com.android.providers.media.util.FileUtils",
    "com.android.providers.media.module.util.FileUtils",
    "com.google.android.providers.media.util.FileUtils",
    "com.google.android.providers.media.module.util.FileUtils",
    "com.google.android.providers.media.module.FileUtils"
  };
  private static final ArrayList<Hooker> HOOKS = new ArrayList<>();
  private static final HashSet<String> HOOKED_QUERY_CLASSES = new HashSet<>();
  private static final HashSet<String> HOOKED_OPEN_CLASSES = new HashSet<>();
  private static final HashSet<String> HOOKED_MUTATION_CLASSES = new HashSet<>();
  private static final HashSet<String> HOOKED_MUTATION_METHODS = new HashSet<>();
  private static final HashSet<String> HOOKED_FUSE_CLASSES = new HashSet<>();
  private static final HashSet<String> HOOKED_DIRECTORY_METHODS = new HashSet<>();
  private static final HashSet<String> HOOKED_NATIVE_DIRECTORY_METHODS = new HashSet<>();
  private static final HashSet<String> HOOKED_FILE_SYSTEM_ACCESS_METHODS = new HashSet<>();
  private static final HashSet<String> HOOKED_MEDIA_FILE_UTILS_METHODS = new HashSet<>();
  private static final HashSet<Method> HOOKED_MEDIA_FILE_COLUMN_METHODS = new HashSet<>();
  private static final HashSet<ClassLoader> SCANNER_LOADERS = new HashSet<>();
  private static volatile MediaScanFiles mediaScanFiles;
  private static final HashSet<Class<?>> MEDIA_FILE_COLUMN_CLASSES_LOGGED = new HashSet<>();
  private static final HashSet<String> MEDIA_FILE_UTILS_CLASSES_LOGGED = new HashSet<>();
  private static final HashSet<String> MEDIA_FILE_UTILS_REJECTED_LOGGED = new HashSet<>();
  private static final HashSet<String> HOOKED_ACTIVITY_THREAD_METHODS = new HashSet<>();
  private static final ThreadLocal<MediaFileBuildContext> MEDIA_FILE_BUILD_CONTEXT =
      new ThreadLocal<>();
  private static final ThreadLocal<Boolean> LOGICAL_MEDIA_FILE_COLUMNS = new ThreadLocal<>();
  private static volatile boolean QUERY_HOOK_PENDING = true;
  private static int QUERY_LOG_COUNT;
  private static int QUERY_NULL_EMPTY_LOG_COUNT;
  private static int OPEN_LOG_COUNT;
  // 原图请求和集合委托需要成对追踪，不能被普通 open 耗尽进程终身的采样额度。
  private static final LogWindow ORIGINAL_REQUEST_LOG = new LogWindow();
  private static final LogWindow COLLECTION_DELEGATE_LOG = new LogWindow();

  private static final class LogWindow {
    private long startMs;
    private int count;

    synchronized int next(long nowMs) {
      if (nowMs - startMs >= 60000L) {
        startMs = nowMs;
        count = 0;
      }
      return count < 96 ? ++count : 0;
    }
  }

  private static int MUTATION_LOG_COUNT;
  private static int CURSOR_LOG_COUNT;
  private static int FILTER_LOG_COUNT;
  private static int INTERNAL_QUERY_LOG_COUNT;
  private static int OPEN_RESULT_LOG_COUNT;
  private static int OPEN_DELEGATE_LOG_COUNT;
  private static int MUTATION_RESULT_LOG_COUNT;
  private static int MUTATION_FAILURE_LOG_COUNT;
  private static int FUSE_READ_ONLY_LOG_COUNT;
  private static int FUSE_FILE_OPEN_ALLOW_LOG_COUNT;
  private static int FUSE_REDIRECT_LOG_COUNT;
  private static int FUSE_FILE_OPEN_MODE_LOG_COUNT;
  private static int QUERY_KEEP_LOG_COUNT;
  private static int KEPT_ROW_LOG_COUNT;
  private static int BUCKET_PROBE_LOG_COUNT;
  private static int DOWNLOAD_MEDIA_PATCH_LOG_COUNT;
  private static int MEDIA_SOURCE_CAPTURE_LOG_COUNT;
  private static int DIRECT_MEDIA_WRITE_LOG_COUNT;
  private static int BUCKET_ID_REWRITE_LOG_COUNT;

  /**
   * URI 到重定向后沙箱路径的映射，用于把 insert 阶段的落点带到提交阶段。
   *
   * <p>使用 {@link LinkedHashMap} 按插入顺序逐条淘汰最旧条目。此前满容量时整表 {@code clear()}，批量导入超过 {@link
   * #REDIRECTED_MEDIA_TARGET_LIMIT} 个文件会把尚未进入 提交阶段的改名记录一起丢弃，那些文件会永久停留在 {@code .pending-} 名下——数据完整
   * 但在相册与文件管理器中不可见。
   */
  private static final LinkedHashMap<String, String> REDIRECTED_MEDIA_TARGETS =
      new LinkedHashMap<>();

  private static final int REDIRECTED_MEDIA_TARGET_LIMIT = 64;

  /**
   * insert 阶段登记的直写记录，等待写入完成阶段取用。
   *
   * <p>按插入顺序维护，便于在容量上限处淘汰最旧条目。此前既没有容量上限，也只在条目 被查询时才按 60 秒过期清理，从未被查询的条目会永久驻留在 MediaProvider 进程里。
   */
  private static final LinkedHashMap<String, PendingDirectMediaWrite> PENDING_DIRECT_MEDIA_WRITES =
      new LinkedHashMap<>();

  /** MediaProvider 可能清理 binder 身份后在另一线程创建相对路径目录，保留短时调用方提示。 */
  private static final LinkedHashMap<String, DirectoryCallerHint> RECENT_MEDIA_DIRECTORY_CALLERS =
      new LinkedHashMap<>();

  private static final int PENDING_DIRECT_MEDIA_WRITE_LIMIT = 256;
  private static final int RECENT_MEDIA_DIRECTORY_CALLER_LIMIT = 64;
  private static final long RECENT_MEDIA_DIRECTORY_CALLER_TTL_MS = 60000L;

  /** 直写记录的存活时间，超过即视为已失效。 */
  private static final long PENDING_DIRECT_MEDIA_WRITE_TTL_MS = 60000L;

  /** 相册分组键改写记录，按插入顺序维护以便逐条淘汰最旧条目。 */
  private static final LinkedHashMap<String, String> RECENT_BUCKET_ID_REWRITES =
      new LinkedHashMap<>();

  private static final int MAX_RECENT_BUCKET_ID_REWRITES = 512;
  private static final Pattern INLINE_BUCKET_ID_EQUALS =
      Pattern.compile("(\\bbucket_id\\s*=\\s*)(')?(-?\\d+)(')?", Pattern.CASE_INSENSITIVE);
  private static final Pattern INLINE_BUCKET_ID_IN =
      Pattern.compile("(\\bbucket_id\\s+in\\s*\\()([^)]*)(\\))", Pattern.CASE_INSENSITIVE);
  private static final int MAX_QUERY_PATH_RECORDS = 128;
  private static final int FUSE_DIR_ACCESS_FOR_READ = 1;
  private static final int FUSE_DIR_ACCESS_FOR_WRITE = 2;
  private static final int FUSE_DIR_ACCESS_FOR_CREATE = 3;
  private static final int FUSE_DIR_ACCESS_FOR_DELETE = 4;
  private static final int FUSE_KIND_OPEN = 1;
  private static final int FUSE_KIND_MKDIR = 2;
  private static final int FUSE_KIND_MKNOD = 3;
  private static final int FUSE_KIND_RENAME = 4;
  private static final int FUSE_KIND_UNLINK = 5;
  private static final int FUSE_KIND_RMDIR = 6;
  private static final int FILE_SYSTEM_ACCESS_OK = 0x08;
  private static final ThreadLocal<Integer> PROVIDER_INTERNAL_DEPTH = new ThreadLocal<>();
  private static final ThreadLocal<Boolean> DIRECTORY_REDIRECT_ACTIVE = new ThreadLocal<>();
  private static final ThreadLocal<Integer> MEDIA_PROVIDER_CALLER_UID = new ThreadLocal<>();
  private static final ThreadLocal<Boolean> MEDIA_BULK_ITEM = new ThreadLocal<>();
  private static final ThreadLocal<String> MEDIA_PROVIDER_MUTATION_METHOD = new ThreadLocal<>();
  public Method backup;
  private Member target;

  private native Method doHook(Member target, Method callback);

  private native boolean doHookFileSystemCreateDirectory(Member target);

  private native boolean doUnhook(Member target);

  static native boolean isVerifiedMediaFd(String physical, int fd);

  private static native void pushScannedFile(String path, int fd);

  private static native void popScannedFile();

  public Object callback(Object[] args) throws Throwable {
    if (isInsideProviderInternalCall()) {
      logInternalQueryBypass(this);
      return callBackupWithProviderPassthrough(args);
    }
    int callerUid = android.os.Binder.getCallingUid();
    int callerPid = android.os.Binder.getCallingPid();
    enterProviderCallerScope(args, callerUid, callerPid);
    try {
      if (!isRedirectEnabledForCallerUid(callerUid)) {
        return callBackupPassthrough(args);
      }
      Object[] actualArgs = unwrapArgs(args);
      logQueryArgs(this, actualArgs, callerUid);
      SelectionPatch.apply(args, actualArgs, callerUid);
      ProjectionPatch projectionPatch = ProjectionPatch.apply(args, actualArgs);
      boolean allowMissingMappedTarget = isSingleItemQuery(actualArgs);
      Object result;
      enterProviderInternalCall();
      try {
        result = callBackup(args);
      } finally {
        exitProviderInternalCall();
      }
      logQueryInvocationShape(actualArgs, callerUid, result);
      if (result instanceof Cursor) {
        return FilteringCursor.wrap(
            (Cursor) result,
            callerUid,
            projectionPatch.visibleColumns,
            allowMissingMappedTarget,
            actualArgs);
      }
      if (result == null) {
        Cursor empty = emptyQueryCursorIfSafe(actualArgs, projectionPatch, callerUid);
        if (empty != null) return empty;
      }
      logQueryResult(result);
      return result;
    } finally {
      exitCallerScope();
    }
  }

  public Object providerOpenCallback(Object[] args) throws Throwable {
    if (isInsideProviderInternalCall()) return callBackupWithProviderPassthrough(args);
    int callerUid = android.os.Binder.getCallingUid();
    int callerPid = android.os.Binder.getCallingPid();
    enterProviderCallerScope(args, callerUid, callerPid);
    try {
      Object[] actualArgs = unwrapArgs(args);
      if (!isMediaProviderHookerOrReceiver(this, args) && !hasMediaStoreUriArg(actualArgs)) {
        return callBackupPassthrough(args);
      }
      boolean redirectEnabled = isRedirectEnabledForCallerUid(callerUid);
      logOpenArgs(this, actualArgs, callerUid, callerPid, redirectEnabled);
      if (!redirectEnabled) {
        // 未开启重定向的调用方必须保持 MediaProvider 原始 URI/FD 语义。
        // 这里若继续尝试映射文件，可能把未配置应用的原图读取带入其它调用方
        // 的路径提示或映射目标，导致缩略图可见但原图打开失败。
        recordProviderOpenPath(this, args, actualArgs, callerUid, callerPid);
        Method openMethod = target instanceof Method ? (Method) target : null;
        // Issue #26 真机场景中系统进程 redirect_enabled=false，也会通过
        // getOriginalMediaFormatFileDescriptor 传入原始 fd。只在该请求形状下捕获，
        // 供后续特征失败兜底复用；普通 open 不捕获。
        if (isOriginalFileDescriptorRequest(openMethod, actualArgs)) {
          captureMediaSourceFileDescriptor(this, actualArgs, callerUid);
        }
        Object result;
        try {
          result = callBackupPassthrough(args);
        } catch (Throwable passthroughFailure) {
          SourceFdCapture capturedFd =
              mayFallbackOriginalFileDescriptor(openMethod, actualArgs, passthroughFailure)
                  ? takeRecentMediaSourceFd(callerUid)
                  : null;
          try {
            Object fallback =
                fallbackOriginalFileDescriptor(
                    openMethod, actualArgs, passthroughFailure, capturedFd);
            if (fallback != null) {
              logOpenFallback("original_fd_fallback", callerUid, passthroughFailure);
              logOpenResult("original_fd_fallback", fallback);
              return fallback;
            }
          } finally {
            closeQuietly(capturedFd);
          }
          // 与重定向分支同款的静默失败：未开启重定向的调用方（QQ/B 站图片走这里）
          // open 被拒时应用侧只会看到空图，此前这里不留任何痕迹。
          logOpenBackupFailure(callerUid, passthroughFailure);
          throw passthroughFailure;
        }
        if (result == null) {
          // MediaProvider 的 open 正常路径要么返回 fd 要么抛异常，null 属于异常信号。
          logOpenBackupFailure(callerUid, null);
        }
        if (result != null) recordProviderOpenSuccess(this, args, actualArgs, result, callerUid);
        logOpenResult("passthrough", result);
        return result;
      }
      enterProviderInternalCall();
      try {
        FuseReadOnlyRequest readOnlyRequest =
            parseProviderOpenReadOnlyRequest(this, args, actualArgs, callerUid);
        if (recordReadOnlyProviderOpenIfNeeded(readOnlyRequest)) {
          logProviderOpenReadOnlyDeny(readOnlyRequest);
          closeQuietly(takeRecentMediaSourceFd(callerUid));
          throw readOnlyOpenException(readOnlyRequest.path);
        }
        OpenRequest open =
            target instanceof Method
                ? parseOpenRequest(((Method) target).getName(), actualArgs)
                : null;
        if (open != null
            && "media".equals(open.uri.getAuthority())
            && isSingleItemMediaUri(open.uri)
            && !callerOwnsMediaRow(providerReceiver(args), open.uri)) {
          return callBackupWithProviderPassthrough(args);
        }
        captureMediaSourceFileDescriptor(this, actualArgs, callerUid);
        Object mappedResult = tryOpenMappedMediaFile(args, callerUid, callerPid);
        if (mappedResult != null) {
          recordProviderOpenSuccess(this, args, actualArgs, mappedResult, callerUid);
          logOpenResult("mapped", mappedResult);
          return mappedResult;
        }
        recordProviderOpenPath(this, args, actualArgs, callerUid, callerPid);
        Object result;
        try {
          result = callBackup(args);
        } catch (Throwable backupFailure) {
          Method openMethod = target instanceof Method ? (Method) target : null;
          SourceFdCapture capturedFd =
              mayFallbackOriginalFileDescriptor(openMethod, actualArgs, backupFailure)
                  ? takeRecentMediaSourceFd(callerUid)
                  : null;
          try {
            Object fallback =
                fallbackOriginalFileDescriptor(openMethod, actualArgs, backupFailure, capturedFd);
            if (fallback != null) {
              logOpenFallback("original_fd_fallback", callerUid, backupFailure);
              logOpenResult("original_fd_fallback", fallback);
              return fallback;
            }
          } finally {
            closeQuietly(capturedFd);
          }
          // 原始 open 抛出的异常在这里原本是静默的：调用方（应用）会自行捕获并把失败降级成
          // null，于是现场只剩「应用侧拿不到 fd」，既看不到原因也看不到路径。显式记一条，
          // 让「open 被谁拒了」可查——真机上排查 MediaStore 创建失败时就卡在这一步。
          logOpenBackupFailure(callerUid, backupFailure);
          throw backupFailure;
        }
        if (result == null) {
          // 原始 open 返回 null 同样不会留下任何痕迹，而调用方只会看到「打开失败」。
          logOpenBackupFailure(callerUid, null);
        }
        completeDirectMediaWriteFromSource(this, args, actualArgs, result, callerUid);
        if (result != null) recordProviderOpenSuccess(this, args, actualArgs, result, callerUid);
        logOpenResult("backup", result);
        return result;
      } finally {
        exitProviderInternalCall();
      }
    } finally {
      exitCallerScope();
    }
  }

  public Object providerMutationCallback(Object[] args) throws Throwable {
    String mutationMethod = target instanceof Method ? ((Method) target).getName() : null;
    // 某些 Android 版本的 MediaProvider 在 attachInfo 之后才切换线程上下文 ClassLoader，
    // 首次 mutation 是拿到该 ClassLoader 并补装 FileUtils hook 的最后稳定入口。
    android.content.ContentProvider provider = providerReceiver(args);
    if (provider != null && isMediaProviderClass(provider.getClass().getName())) {
      bindMediaScanProvider(provider);
      tryInstallMediaFileColumnHooks(provider.getClass());
      tryInstallMediaFileUtilsHooks(provider.getClass().getClassLoader());
    }
    if (target instanceof Method) {
      tryInstallMediaFileColumnHooks(((Method) target).getDeclaringClass());
      tryInstallMediaFileUtilsHooks(((Method) target).getDeclaringClass().getClassLoader());
    }
    tryInstallMediaProviderFromActivityThread();
    tryInstallMediaFileUtilsHooksForKnownLoaders();
    tryInstallMediaFileUtilsHooks(Thread.currentThread().getContextClassLoader());
    Integer batchUid = MEDIA_PROVIDER_CALLER_UID.get();
    boolean batchItem =
        batchUid != null
            && "bulkInsert".equals(MEDIA_PROVIDER_MUTATION_METHOD.get())
            && "insert".equals(mutationMethod);
    if (isInsideProviderInternalCall() && !batchItem) {
      if ("insert".equals(mutationMethod) && Boolean.TRUE.equals(MEDIA_BULK_ITEM.get()))
        return callBackup(args);
      return isInsertLikeMutation(mutationMethod)
          ? callBackupWithProviderPassthrough(args)
          : callBackup(args);
    }
    int callerUid = batchItem ? batchUid.intValue() : android.os.Binder.getCallingUid();
    int callerPid = android.os.Binder.getCallingPid();
    enterProviderCallerScope(args, callerUid, callerPid);
    try {
      Object[] actualArgs = unwrapArgs(args);
      if (!isMediaProviderHookerOrReceiver(this, args)
          && !hasMediaStoreUriArg(actualArgs)
          && !hasSafeMediaStoreMutationValues(actualArgs)) {
        return callBackupPassthrough(args);
      }
      boolean redirectEnabled = isRedirectEnabledForCallerUid(callerUid);
      MutationPatchResult patch =
          redirectEnabled || shouldProbeMediaStoreMutationPatch(callerUid)
              ? patchMediaStoreValues(args, actualArgs, callerUid, mutationMethod)
              : new MutationPatchResult(false, false);
      // 仅对已启用重定向的调用方补回 pending 目标。MediaProvider、截图服务等
      // 系统调用方可能复用相同 URI；若无条件套用旧登记，会把普通写入改到其它应用的沙箱。
      String pendingPath = null;
      if ("update".equals(mutationMethod)) {
        pendingPath = redirectEnabled ? patchPendingMediaUpdatePath(args, actualArgs) : "disabled";
      }
      logMutationArgs(this, actualArgs, callerUid, callerPid, patch.patchedAny, pendingPath);
      Integer previousUid = MEDIA_PROVIDER_CALLER_UID.get();
      String previousMethod = MEDIA_PROVIDER_MUTATION_METHOD.get();
      if (batchItem) MEDIA_BULK_ITEM.set(true);
      int uriIndex = findMutationUriIndex(actualArgs);
      android.net.Uri item = uriIndex >= 0 ? (android.net.Uri) actualArgs[uriIndex] : null;
      MEDIA_PROVIDER_CALLER_UID.set(Integer.valueOf(callerUid));
      MEDIA_PROVIDER_MUTATION_METHOD.set(mutationMethod);
      enterProviderVirtualScope();
      try {
        enterProviderInternalCall();
        try {
          Object result;
          try {
            result = redirectEnabled ? callBackup(args) : callBackupWithProviderPassthrough(args);
          } catch (Throwable error) {
            Integer recovered =
                redirectEnabled
                    ? recoverCommittedRedirectedMediaUpdate(
                        provider, actualArgs, callerUid, mutationMethod, error)
                    : null;
            if (recovered == null) {
              logMutationFailure(this, callerUid, callerPid, error);
              throw error;
            }
            result = recovered;
          }
          registerDirectWriteAfterInsert(
              args, result, callerUid, mutationMethod, patch.directWriteRequested);
          rememberRedirectedMediaTarget(
              actualArgs,
              result,
              callerUid,
              mutationMethod,
              redirectEnabled,
              patch.patchedAny || patch.directWriteRequested);
          if (redirectEnabled) {
            // 提交搬运需要先消费 URI -> 沙箱目标登记；完成直写清理会删除该登记。
            commitRedirectedPendingFile(actualArgs, result, mutationMethod);
            finishDirectMediaWriteAfterUpdate(actualArgs, result, mutationMethod);
            if ("update".equals(mutationMethod)
                && item != null
                && isSingleItemMediaUri(item)
                && result instanceof Number
                && ((Number) result).intValue() == 1) {
              ContentValues published = findContentValues(actualArgs);
              if (published != null
                  && Integer.valueOf(0).equals(published.getAsInteger("is_pending"))
                  && mediaScanFiles != null)
                mediaScanFiles.finishPublication(item, packageNameForUid(callerUid));
            }
          }
          probeInsertedMediaRow(provider, result, mutationMethod);
          logMutationResult(this, result);
          return result;
        } finally {
          exitProviderInternalCall();
          if (batchItem) MEDIA_BULK_ITEM.remove();
          if (previousMethod == null) MEDIA_PROVIDER_MUTATION_METHOD.remove();
          else MEDIA_PROVIDER_MUTATION_METHOD.set(previousMethod);
          if (previousUid == null) MEDIA_PROVIDER_CALLER_UID.remove();
          else MEDIA_PROVIDER_CALLER_UID.set(previousUid);
        }
      } finally {
        exitProviderVirtualScope();
      }
    } finally {
      exitCallerScope();
    }
  }

  public Object providerFuseCallback(Object[] args) throws Throwable {
    boolean insideProviderInternalCall = isInsideProviderInternalCall();
    Object[] actualArgs = unwrapArgs(args);
    FuseReadOnlyRequest request = parseFuseReadOnlyRequest(this, actualArgs);
    if (request == null) {
      return insideProviderInternalCall
          ? callBackupWithProviderPassthrough(args)
          : callBackup(args);
    }
    enterCallerScope(request.callerUid, -1);
    try {
      if (recordReadOnlyFuseOperation(
          request.kind,
          request.opName,
          request.opFilter,
          request.path,
          request.fromPath,
          request.callerUid,
          request.flags)) {
        logFuseReadOnlyDeny(request);
        return Integer.valueOf(android.system.OsConstants.EROFS);
      }
      FusePathPatch patch = patchFuseMutationArgs(args, actualArgs, request);
      Object result = callBackup(args);
      logFuseRedirect(patch, result);
      return result;
    } finally {
      exitCallerScope();
    }
  }

  public Object providerDirectoryCallback(Object[] args) throws Throwable {
    if (Boolean.TRUE.equals(DIRECTORY_REDIRECT_ACTIVE.get())) {
      return callBackup(args);
    }
    File receiver = directoryReceiver(args);
    if (receiver == null) return callBackup(args);
    boolean enteredScope = enterDirectoryCallerScope(receiver.getPath());
    try {
      return providerDirectoryCallbackScoped(args, receiver, currentCallerIdentity().uid);
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  private Object providerDirectoryCallbackScoped(Object[] args, File receiver, int callerUid)
      throws Throwable {
    String sourcePath = receiver.getPath();
    recordProviderDirectoryPath(sourcePath, callerUid, android.os.Binder.getCallingPid());
    String mappingPath = mediaStoreDisplayPath(sourcePath, callerUid);
    if (mappingPath == null) mappingPath = sourcePath;
    String directPath = resolveMediaStoreDirectPathForValues(mappingPath, callerUid);
    if (directPath == null || directPath.equals(receiver.getPath())) return callBackup(args);
    DIRECTORY_REDIRECT_ACTIVE.set(Boolean.TRUE);
    try {
      Method method = target instanceof Method ? (Method) target : null;
      File directDirectory = new File(directPath);
      boolean created =
          method != null && "mkdir".equals(method.getName())
              ? directDirectory.mkdir()
              : directDirectory.mkdirs();
      boolean available = created || directDirectory.isDirectory();
      if (available) {
        rememberProviderRedirectSourceDirectory(sourcePath, directPath);
      }
      logInfo(
          "media direct directory method="
              + (method == null ? null : method.getName())
              + " from="
              + sourcePath
              + " to="
              + directPath
              + " created="
              + created
              + " available="
              + available);
      return Boolean.valueOf(available);
    } finally {
      DIRECTORY_REDIRECT_ACTIVE.remove();
    }
  }

  /** MediaProvider 先通过 File.getParentFile 计算目录，再调用 mkdirs；父目录必须在此处完成重定向。 */
  public Object providerFileParentCallback(Object[] args) throws Throwable {
    if (Boolean.TRUE.equals(DIRECTORY_REDIRECT_ACTIVE.get())
        || Boolean.TRUE.equals(LOGICAL_MEDIA_FILE_COLUMNS.get())) return callBackup(args);
    if (!isInsertLikeMutation(MEDIA_PROVIDER_MUTATION_METHOD.get())) return callBackup(args);
    File receiver = directoryReceiver(args);
    if (receiver == null) return callBackup(args);
    boolean enteredScope = enterDirectoryCallerScope(receiver.getPath());
    try {
      return providerFileParentCallbackScoped(args, receiver, currentCallerIdentity().uid);
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  private Object providerFileParentCallbackScoped(Object[] args, File receiver, int callerUid)
      throws Throwable {
    String sourcePath = receiver.getPath();
    recordProviderDirectoryPath(sourcePath, callerUid, android.os.Binder.getCallingPid());
    String mappingPath = mediaStoreDisplayPath(sourcePath, callerUid);
    if (mappingPath == null) mappingPath = sourcePath;
    String directPath = resolveMediaStoreDirectPathForValues(mappingPath, callerUid);
    if (directPath == null || directPath.equals(sourcePath)) return callBackup(args);
    int parentEnd = directPath.lastIndexOf('/');
    File directParent = parentEnd > 0 ? new File(directPath.substring(0, parentEnd)) : null;
    if (directParent == null) return callBackup(args);
    // getParentFile 必须向上收敛。像 /data/media/0/Android 这类沙箱祖先目录会被映射回自身子树，
    // 一旦返回子孙目录，File.mkdirs 的逐级向上递归就会在同一节点上无限打转。
    String directParentPath = directParent.getPath();
    if (directParentPath.equals(sourcePath) || directParentPath.startsWith(sourcePath + "/")) {
      logDebug("media direct parent skip cycle from=" + sourcePath + " to=" + directParentPath);
      return callBackup(args);
    }
    logInfo("media direct parent from=" + sourcePath + " to=" + directParentPath);
    return directParent;
  }

  /**
   * MediaProvider insert 在构造结果 File 时可能绕过 java.io.File.mkdirs hook。直接改写 FileUtils
   * 返回的结果对象，令后续建目录和临时文件都使用私有目标；数据库字段在 computeValuesFromData 返回后恢复为公共逻辑路径，保持 MediaStore 查询契约不变。
   */
  public Object providerMediaFileUtilsCallback(Object[] args) throws Throwable {
    Method method = target instanceof Method ? (Method) target : null;
    String methodName = method == null ? null : method.getName();
    if (Boolean.TRUE.equals(LOGICAL_MEDIA_FILE_COLUMNS.get())) return callBackup(args);
    if ("computeValuesFromData".equals(methodName) || "computeDataFromValues".equals(methodName)) {
      Object result;
      try {
        result = callBackup(args);
      } finally {
        restoreMediaFileBuildValues(args);
      }
      return result;
    }
    if ("mkdirs".equals(methodName) || "mkdir".equals(methodName)) {
      return providerMediaFileUtilsDirectoryCallback(args, methodName);
    }
    if (!"buildFile".equals(methodName)
        && !"buildUniqueFile".equals(methodName)
        && !"buildNonUniqueFile".equals(methodName)) {
      return callBackup(args);
    }
    Object[] actualArgs = unwrapArgs(args);
    int parentIndex = firstFileArgumentIndex(actualArgs);
    if (parentIndex < 0) return callBackup(args);
    File publicParent = (File) actualArgs[parentIndex];
    boolean enteredScope = enterDirectoryCallerScope(publicParent.getPath());
    try {
      int callerUid = mediaDirectoryCallerUid();
      if (callerUid < ANDROID_APP_UID_START) return callBackup(args);
      String directParentPath =
          resolveMediaStoreDirectPathForValues(publicParent.getPath(), callerUid);
      if (directParentPath == null || directParentPath.equals(publicParent.getPath()))
        return callBackup(args);

      // FileUtils 后续参数是 MIME 类型、文件名或扩展名，不是目录路径；只重写父目录。
      Object[] patchedArgs = replaceFileArgument(args, parentIndex, new File(directParentPath));
      Object result = callBackup(patchedArgs);
      if (!(result instanceof File)) return result;
      File directFile = (File) result;
      String publicPath = new File(publicParent, directFile.getName()).getPath();
      MEDIA_FILE_BUILD_CONTEXT.set(new MediaFileBuildContext(publicPath));
      logInfo(
          "media direct FileUtils method="
              + methodName
              + " from="
              + publicPath
              + " to="
              + directFile.getPath());
      return result;
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  private Object providerMediaFileUtilsDirectoryCallback(Object[] args, String methodName)
      throws Throwable {
    Object[] actualArgs = unwrapArgs(args);
    int fileIndex = firstFileArgumentIndex(actualArgs);
    if (fileIndex < 0) return callBackup(args);
    File source = (File) actualArgs[fileIndex];
    boolean enteredScope = enterDirectoryCallerScope(source.getPath());
    try {
      int callerUid = mediaDirectoryCallerUid();
      if (callerUid < ANDROID_APP_UID_START) return callBackup(args);
      String mappingPath = mediaStoreDisplayPath(source.getPath(), callerUid);
      if (mappingPath == null) mappingPath = source.getPath();
      String directPath = resolveMediaStoreDirectPathForValues(mappingPath, callerUid);
      if (directPath == null || directPath.equals(source.getPath())) return callBackup(args);
      Object result = callBackup(replaceFileArgument(args, fileIndex, new File(directPath)));
      logInfo(
          "media direct FileUtils directory method="
              + methodName
              + " from="
              + source.getPath()
              + " to="
              + directPath
              + " result="
              + result);
      return result;
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  public Object providerMediaFileColumnCallback(Object[] args) throws Throwable {
    Method method = target instanceof Method ? (Method) target : null;
    String methodName = method == null ? null : method.getName();
    String mutationMethod = MEDIA_PROVIDER_MUTATION_METHOD.get();
    // insert 成功后，MediaProvider 会在发布 pending 文件的 update 中再次执行
    // ensureFileColumns。此处必须继续把私有请求目录换算为映射目标，否则 update
    // 会重新看到 Android/data 路径并以“禁止插入私有文件”结束。
    if (mutationMethod != null
        && !isInsertLikeMutation(mutationMethod)
        && !"update".equals(mutationMethod)) return callBackup(args);
    Object[] actualArgs = unwrapArgs(args);
    ContentValues values = findContentValues(actualArgs);
    if (values == null) return callBackup(args);
    MediaFileBuildContext pendingContext = MEDIA_FILE_BUILD_CONTEXT.get();
    if ("update".equals(mutationMethod)
        && pendingContext != null
        && pendingContext.publicPath != null
        && pendingContext.publicPath.length() > 0) {
      String pendingRelative = mediaStoreRelativePath(pendingContext.publicPath);
      if (pendingRelative != null) {
        values.put(MediaStore.MediaColumns.DATA, pendingContext.publicPath);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, pendingRelative);
        patchDirectoryColumns(values, pendingRelative);
        logInfo("media pending column path patched to=" + pendingContext.publicPath);
        return callBackup(args);
      }
    }
    Integer scopedUid = MEDIA_PROVIDER_CALLER_UID.get();
    int callerUid = scopedUid == null ? android.os.Binder.getCallingUid() : scopedUid.intValue();
    if (callerUid < ANDROID_APP_UID_START) return callBackup(args);
    String relativePath = values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH);
    if (relativePath == null || relativePath.length() == 0) {
      relativePath = relativePathFromDirectoryColumns(values);
    }
    String displayName = firstString(values, MediaStore.MediaColumns.DISPLAY_NAME, "display_name");
    String publicPath = buildMediaStoreProbePath(relativePath, displayName, callerUid);
    String directPath = resolveMediaStoreDirectPathForValues(publicPath, callerUid);
    if (isSrxSandboxFallbackPath(directPath, callerUid)) {
      // 保留平台选定的待发布文件名或解决重名后的文件名。
      // 调用方作用域内的原生文件操作仍使用私有后端路径。
      Boolean previous = LOGICAL_MEDIA_FILE_COLUMNS.get();
      LOGICAL_MEDIA_FILE_COLUMNS.set(Boolean.TRUE);
      try {
        return callBackup(args);
      } finally {
        if (previous == null) LOGICAL_MEDIA_FILE_COLUMNS.remove();
        else LOGICAL_MEDIA_FILE_COLUMNS.set(previous);
      }
    }
    String directRelativePath = physicalRelativePath(directPath, callerUid);
    if (directRelativePath == null
        || trimRelativePathSlash(directRelativePath).equals(trimRelativePathSlash(relativePath))) {
      // 这条写入不重定向（例如命中 allowed_real_paths 放行），但 _data 仍需归位为公共形态。
      //
      // MediaProvider 在 ensureFileColumns 里分两步写 _data：FileUtils.computeDataFromValues 先用
      // canonical 路径写一次，随后又用 res.getAbsolutePath() 覆盖一次。而
      // resolveMediaStoreDirectPathForValues 有意让 MediaProvider 在 /data/media 物理形态上建目录
      // （该进程看到的是系统 FUSE，在 /storage/emulated 上建目录可能失败），两次写入因此都是物理
      // 形态。FileUtils.extractVolumeName 的正则是 ^/storage/([^/]+)，匹配不上就回退成
      // VOLUME_INTERNAL；internal 卷没有 _data 到 file_uri 的映射，随后按 uri 的查询与
      // openFileDescriptor 都会找不到该行，调用方看到的是 No item at <uri>（真机上表现为
      // quality-allow(chinese-language): 保留真实 CI 日志签名，便于按原文检索故障。
      // createMedia returned null（表示 createMedia 返回空结果）。
      //
      // 这里不能借用 MEDIA_FILE_BUILD_CONTEXT：providerMediaFileUtilsCallback 会在自己的 finally
      // 里把它消费掉，而 MediaProvider 的第二次赋值发生在那之后。改为在 callBackup 返回后直接改写
      // values，时序上必定晚于两次赋值。
      //
      // 只换卷前缀、不动文件名：pending 行的 _data 必须保留 .pending-<id>-<名称> 形态，提交阶段
      // 的改名以它为起点；若在此处替换成最终名，改名的源路径就不存在了。
      Object result = callBackup(args);
      restoreMediaStoreVolumePrefix(values, callerUid);
      return result;
    }

    boolean hadRelative = values.containsKey(MediaStore.MediaColumns.RELATIVE_PATH);
    Object originalRelative = values.get(MediaStore.MediaColumns.RELATIVE_PATH);
    boolean hadPrimary = values.containsKey("primary_directory");
    Object originalPrimary = values.get("primary_directory");
    boolean hadSecondary = values.containsKey("secondary_directory");
    Object originalSecondary = values.get("secondary_directory");
    String publicParent = new File(publicPath).getParent();
    String directParent = new File(directPath).getParent();
    if (publicParent != null && directParent != null && new File(directParent).isDirectory()) {
      rememberProviderRedirectSourceDirectory(publicParent, directParent);
    }
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, directRelativePath);
    patchDirectoryColumns(values, directRelativePath);
    MEDIA_FILE_BUILD_CONTEXT.set(new MediaFileBuildContext(publicPath));
    try {
      return callBackup(args);
    } finally {
      restoreMediaFileBuildValues(args);
      restoreContentValue(
          values, MediaStore.MediaColumns.RELATIVE_PATH, hadRelative, originalRelative);
      restoreContentValue(values, "primary_directory", hadPrimary, originalPrimary);
      restoreContentValue(values, "secondary_directory", hadSecondary, originalSecondary);
      logInfo(
          "media direct file columns method="
              + methodName
              + " from="
              + publicPath
              + " to="
              + directPath);
    }
  }

  private static void restoreContentValue(
      ContentValues values, String key, boolean present, Object original) {
    if (values == null) return;
    if (!present) {
      values.remove(key);
    } else if (original instanceof String) {
      values.put(key, (String) original);
    } else if (original instanceof Integer) {
      values.put(key, (Integer) original);
    } else if (original instanceof Long) {
      values.put(key, (Long) original);
    } else if (original instanceof Boolean) {
      values.put(key, (Boolean) original);
    } else if (original != null) {
      values.put(key, String.valueOf(original));
    }
  }

  private static int firstFileArgumentIndex(Object[] args) {
    if (args == null) return -1;
    for (int i = 0; i < args.length; i++) {
      if (args[i] instanceof File) return i;
    }
    return -1;
  }

  private static Object[] replaceFileArgument(Object[] args, int index, File replacement) {
    return replaceArgument(args, index, replacement);
  }

  private static Object[] replaceArgument(Object[] args, int index, Object replacement) {
    if (args == null) return null;
    if (args.length == 1 && args[0] instanceof Object[]) {
      Object[] nested = ((Object[]) args[0]).clone();
      nested[index] = replacement;
      return new Object[] {nested};
    }
    Object[] copy = args.clone();
    copy[index] = replacement;
    return copy;
  }

  private static void restoreMediaFileBuildValues(Object[] args) {
    MediaFileBuildContext context = MEDIA_FILE_BUILD_CONTEXT.get();
    if (context == null) return;
    try {
      Object[] actualArgs = unwrapArgs(args);
      if (actualArgs.length == 0 || !(actualArgs[0] instanceof ContentValues)) return;
      if (context.publicPath == null || context.publicPath.length() == 0) return;
      ContentValues values = (ContentValues) actualArgs[0];
      values.put(MediaStore.MediaColumns.DATA, context.publicPath);
      String relativePath = mediaStoreRelativePath(context.publicPath);
      if (relativePath != null) values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
    } finally {
      MEDIA_FILE_BUILD_CONTEXT.remove();
    }
  }

  /**
   * 把 values 里的 _data 从物理形态（{@code /data/media/<user>/...}）换回公共形态 （{@code
   * /storage/emulated/<user>/...}），只替换卷前缀，其余段（含 `.pending-` 临时文件名）原样保留。
   *
   * <p>MediaProvider 用 {@code FileUtils.extractVolumeName} 从 _data 反推卷名，其正则为 {@code
   * ^/storage/([^/]+)}。物理形态匹配不上，会退化成 {@code VOLUME_INTERNAL}，导致行落进 internal 卷——该卷没有 _data 到
   * file_uri 的映射，随后按 uri 的查询与 openFileDescriptor 都 找不到这一行。返回到公共形态即可让卷名正确解析为 {@code
   * external_primary}。
   *
   * <p>物理与公共形态是同一份数据的两种叫法（后者经系统 FUSE 转发到前者），因此改写不改变落点。
   */
  private static void restoreMediaStoreVolumePrefix(ContentValues values, int callerUid) {
    if (values == null) return;
    String data = values.getAsString(MediaStore.MediaColumns.DATA);
    if (data == null || data.length() == 0) return;
    int userId = userIdFromUid(callerUid);
    if (userId >= 0) {
      String physicalRoot = "/data/media/" + userId + "/";
      if (data.startsWith(physicalRoot)) {
        values.put(
            MediaStore.MediaColumns.DATA,
            "/storage/emulated/" + userId + "/" + data.substring(physicalRoot.length()));
        return;
      }
    }
    // 拿不到调用方 user 时退回通用转换：只认 /data/media/<单个数字段>/ 这一种形态。
    String display = mediaStoreDisplayPath(data, callerUid);
    if (display != null && !display.equals(data)) {
      values.put(MediaStore.MediaColumns.DATA, display);
    }
  }

  private static String mediaStoreRelativePath(String path) {
    if (path == null || !path.startsWith("/storage/emulated/")) return null;
    int rootEnd = path.indexOf('/', "/storage/emulated/".length());
    if (rootEnd < 0 || rootEnd + 1 >= path.length()) return "/";
    int parentEnd = path.lastIndexOf('/');
    if (parentEnd <= rootEnd) return "/";
    return path.substring(rootEnd + 1, parentEnd + 1);
  }

  private static File directoryReceiver(Object[] args) {
    if (args == null || args.length == 0) return null;
    if (args[0] instanceof File) return (File) args[0];
    if (args.length == 1 && args[0] instanceof Object[]) {
      Object[] nested = (Object[]) args[0];
      return nested.length > 0 && nested[0] instanceof File ? (File) nested[0] : null;
    }
    return null;
  }

  public Object providerFileOpenCallback(Object[] args) throws Throwable {
    boolean insideProviderInternalCall = isInsideProviderInternalCall();
    Object[] actualArgs = unwrapArgs(args);
    FuseFileOpenRequest request = parseFuseFileOpenRequest(this, actualArgs);
    if (request == null) {
      return insideProviderInternalCall
          ? callBackupWithProviderPassthrough(args)
          : callBackup(args);
    }
    enterCallerScope(request.callerUid, request.callerTid);
    try {
      FusePathPatch patch = patchFuseFileOpenArgs(args, actualArgs, request);
      Object result;
      try {
        result = callBackup(args);
      } catch (Throwable t) {
        int status = fileOpenThrowableStatus(t);
        if (status == Integer.MIN_VALUE || !shouldAllowFuseFileOpen(request)) throw t;
        Object allowed = createAllowedFileOpenResult(null, request);
        if (allowed == null) throw t;
        logFuseFileOpenAllow(request, status);
        return allowed;
      }
      logFuseRedirect(patch, result);
      int status = fileOpenResultStatus(result);
      if (status == 0 || !shouldAllowFuseFileOpen(request)) return result;
      Object allowed = createAllowedFileOpenResult(result, request);
      if (allowed == null) return result;
      logFuseFileOpenAllow(request, status);
      return allowed;
    } finally {
      exitCallerScope();
    }
  }

  // ContentProvider.attachInfo 的 hook 回调：原方法跑完后再尝试安装 query hook
  public Object attachInfoCallback(Object[] args) throws Throwable {
    Object result = callBackup(args);
    android.content.ContentProvider provider = providerReceiver(args);
    if (provider != null && isMediaProviderClass(provider.getClass().getName())) {
      bindMediaScanProvider(provider);
    }
    Class<?> clazz =
        provider != null
            ? provider.getClass()
            : args.length >= 1 && args[0] != null ? args[0].getClass() : null;
    if (clazz != null) {
      if (QUERY_HOOK_PENDING) {
        tryInstallQueryHook(clazz);
      }
      tryInstallOpenHook(clazz);
      tryInstallMutationHook(clazz);
      tryInstallFuseHook(clazz);
      // MediaProvider 可能在注入入口之后才由独立 ClassLoader 加载，FileUtils hook 不能依赖
      // QUERY_HOOK_PENDING 的一次性状态，必须在 attachInfo 阶段用当前 Provider 的 ClassLoader
      // 再次尝试安装；Android 16+ 还可能重写 attachInfo。
      tryLoadAndHookMediaProvider(clazz.getClassLoader());
    }
    return result;
  }

  public Object callBackup(Object[] args) throws Throwable {
    if (backup == null) return null;
    if (args != null && args.length == 1 && args[0] instanceof Object[]) args = (Object[]) args[0];
    boolean isStatic = isStaticTarget();
    int parameterCount =
        target instanceof Method
            ? ((Method) target).getParameterCount()
            : Math.max(0, args.length - 1);
    boolean hasReceiverSlot = args.length > parameterCount;
    Object receiver = !isStatic && hasReceiverSlot ? args[0] : null;
    int firstArg = hasReceiverSlot ? 1 : 0;
    Object[] actualArgs = new Object[args.length > firstArg ? args.length - firstArg : 0];
    if (actualArgs.length > 0) {
      System.arraycopy(args, firstArg, actualArgs, 0, actualArgs.length);
    }
    try {
      return backup.invoke(receiver, actualArgs);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause != null) throw cause;
      throw e;
    }
  }

  private Object callBackupPassthrough(Object[] args) throws Throwable {
    enterProviderInternalCall();
    try {
      return callBackupWithProviderPassthrough(args);
    } finally {
      exitProviderInternalCall();
    }
  }

  private Object callBackupWithProviderPassthrough(Object[] args) throws Throwable {
    enterProviderPassthrough();
    try {
      return callBackup(args);
    } finally {
      exitProviderPassthrough();
    }
  }

  public boolean unhook() {
    return target != null && doUnhook(target);
  }

  private static void enterProviderInternalCall() {
    Integer depth = PROVIDER_INTERNAL_DEPTH.get();
    PROVIDER_INTERNAL_DEPTH.set(depth == null ? 1 : depth.intValue() + 1);
  }

  private static void exitProviderInternalCall() {
    Integer depth = PROVIDER_INTERNAL_DEPTH.get();
    if (depth == null || depth.intValue() <= 1) {
      PROVIDER_INTERNAL_DEPTH.remove();
    } else {
      PROVIDER_INTERNAL_DEPTH.set(depth.intValue() - 1);
    }
  }

  private static boolean isInsideProviderInternalCall() {
    Integer depth = PROVIDER_INTERNAL_DEPTH.get();
    return depth != null && depth.intValue() > 0;
  }

  public static boolean installExternalStorageHook() throws ReflectiveOperationException {
    boolean installed =
        installInternalMethod(
            android.content.ContentProvider.class.getDeclaredMethod(
                "attachInfo", android.content.Context.class, android.content.pm.ProviderInfo.class),
            "safAttachCallback");
    android.util.Log.w("SRX", "external storage attach hook installed=" + installed);
    return installed;
  }

  private static volatile Class<?> safRowProvider;
  private static volatile Class<?> safRestrictionProvider;
  private static volatile SafDocumentRows.IdResolver safIds;

  public Object safAttachCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    Class<?> provider = slots[0].getClass();
    if (provider.getName().equals(SafDocumentRows.PROVIDER)
        && provider.getSuperclass().getName().equals(SafDocumentRows.BASE)) {
      installSafRows(provider);
    }
    return callBackup(args);
  }

  private static synchronized void installSafRows(Class<?> provider) {
    if (safRowProvider == provider && safIds != null && safRestrictionProvider == provider) return;
    if (safRestrictionProvider != provider) {
      try {
        Method restricted =
            SafDocumentRows.instanceMethod(
                provider, "isRestrictedPath", boolean.class, String.class, String.class);
        if (installInternalMethod(restricted, "safRestrictedPathCallback"))
          safRestrictionProvider = provider;
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        logWarn("SAF restricted path hook unavailable", e);
      }
    }
    if (safIds == null) {
      try {
        SafDocumentRows.IdResolver resolver =
            new SafDocumentRows.IdResolver(
                provider,
                Class.forName(provider.getName() + "$RootInfo", false, provider.getClassLoader()));
        if (installInternalMethod(
            SafDocumentRows.instanceMethod(
                provider, "getDocIdForFileMaybeCreate", String.class, File.class, boolean.class),
            "safIdCallback")) safIds = resolver;
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        logWarn("SAF document ID hook unavailable", e);
      }
    }
    if (safRowProvider != provider) {
      try {
        Class<?> base = provider.getSuperclass();
        Method row =
            SafDocumentRows.instanceMethod(
                base,
                "includeFile",
                MatrixCursor.RowBuilder.class,
                MatrixCursor.class,
                String.class,
                File.class);
        Method type =
            SafDocumentRows.instanceMethod(
                base, "getDocumentType", String.class, String.class, File.class);
        Method file =
            SafDocumentRows.instanceMethod(base, "getFileForDocId", File.class, String.class);
        if (installInternalMethod(type, "safTypeCallback")
            && installInternalMethod(file, "safFileCallback")
            && installInternalMethod(row, "safRowCallback")) safRowProvider = provider;
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        logWarn("SAF document row hook unavailable", e);
      }
    }
    android.util.Log.i(
        "SRX",
        "SAF document hooks ids="
            + (safIds != null)
            + " rows="
            + (safRowProvider == provider)
            + " restrictions="
            + (safRestrictionProvider == provider));
  }

  public Object safRestrictedPathCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    if (slots.length == 3 && slots[1] instanceof String && slots[2] instanceof String) {
      int userId = android.os.Process.myUid() / ANDROID_USER_ID_OFFSET;
      File root = new File("/storage/emulated/" + userId);
      Boolean override =
          SafDocumentRows.primaryRestrictionOverride((String) slots[1], (String) slots[2], root);
      if (override != null) {
        if (safRestrictionFallbackLogs++ < 8) {
          android.util.Log.w(
              "SRX",
              "SAF primary restriction root_id="
                  + slots[1]
                  + " path="
                  + slots[2]
                  + " restricted="
                  + override);
        }
        return override;
      }
    }
    return callBackup(args);
  }

  private static int safRestrictionFallbackLogs;

  private static Object[] hookSlots(Object[] args) {
    return args.length == 1 && args[0] instanceof Object[] ? (Object[]) args[0] : args;
  }

  public Object safIdCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    SafDocumentRows.IdResolver ids = safIds;
    if (ids != null && Boolean.FALSE.equals(slots[2])) {
      String id = ids.documentId(slots[0], (File) slots[1]);
      if (id != null) return id;
    }
    return callBackup(args);
  }

  public Object safRowCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    if (slots[0].getClass() != safRowProvider) return callBackup(args);
    SafDocumentRows.Projection p =
        SafDocumentRows.Projection.forColumns(((MatrixCursor) slots[1]).getColumnNames());
    SafDocumentRows.PendingFile previous = SafDocumentRows.pending.get();
    if (slots[2] == null || p == SafDocumentRows.Projection.ORIGINAL) {
      if (slots[2] == null) slots[3] = p.wrap((File) slots[3]);
      if (previous == null) return callBackup(args);
      // 嵌套行即使没有自己的快照，也不能消费外层尚未解析的同名文档。
      SafDocumentRows.pending.remove();
    } else {
      SafDocumentRows.pending.set(new SafDocumentRows.PendingFile(slots[0], (String) slots[2], p));
    }
    try {
      return callBackup(args);
    } finally {
      if (previous == null) SafDocumentRows.pending.remove();
      else SafDocumentRows.pending.set(previous);
    }
  }

  public Object safFileCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    SafDocumentRows.PendingFile row = SafDocumentRows.pending.get();
    if (row == null || row.provider != slots[0] || !row.id.equals(slots[1]))
      return callBackup(args);
    SafDocumentRows.pending.remove();
    return row.projection.wrap((File) callBackup(args));
  }

  public Object safTypeCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    if (slots[2] instanceof SafDocumentRows.RowFile
        && ((SafDocumentRows.RowFile) slots[2]).skipMime) return null;
    return callBackup(args);
  }

  // 在选择器结束时读取最终结果；同一进程内可以同时存在多个调用方的 Activity。
  public static boolean installDocumentsUiHook() {
    boolean finishHook = false;
    try {
      finishHook = installSafPickerFinishHook();
    } catch (Throwable t) {
      logWarn("java hook saf picker finish failed", t);
    }
    return finishHook;
  }

  private static boolean installSafPickerFinishHook() throws Throwable {
    Class<?> activity = Class.forName("android.app.Activity");
    Method callback = Hooker.class.getDeclaredMethod("safPickerFinishCallback", Object[].class);
    callback.setAccessible(true);
    for (Method method : activity.getDeclaredMethods()) {
      if (!"finish".equals(method.getName()) || method.getParameterCount() != 0) continue;
      Hooker hooker = new Hooker();
      Method backup = hooker.doHook(method, callback);
      if (backup == null) continue;
      backup.setAccessible(true);
      hooker.backup = backup;
      hooker.target = method;
      HOOKS.add(hooker);
      return true;
    }
    return false;
  }

  public Object safPickerFinishCallback(Object[] args) throws Throwable {
    try {
      if (args != null && args.length > 0 && args[0] instanceof android.app.Activity) {
        android.app.Activity activity = (android.app.Activity) args[0];
        if (activity.getClass().getName().contains("documentsui")
            && !activity.isFinishing()
            && activity.getIntent() != null
            && android.content.Intent.ACTION_CREATE_DOCUMENT.equals(
                activity.getIntent().getAction())) {
          java.lang.reflect.Field code = android.app.Activity.class.getDeclaredField("mResultCode");
          code.setAccessible(true);
          if (code.getInt(activity) == android.app.Activity.RESULT_OK) {
            java.lang.reflect.Field field =
                android.app.Activity.class.getDeclaredField("mResultData");
            field.setAccessible(true);
            android.content.Intent result = (android.content.Intent) field.get(activity);
            if (result != null && result.getData() != null)
              recordSafSelection(activity, result.getData());
          }
        }
      }
    } catch (Throwable t) {
      logWarn("java hook saf picker finish failed", t);
    }
    return callBackup(args);
  }

  private static void recordSafSelection(android.app.Activity activity, android.net.Uri uri)
      throws Exception {
    String pkg = null;
    int uid = -1;
    try {
      Class<?> type = android.app.Activity.class;
      uid = (Integer) type.getMethod("getLaunchedFromUid").invoke(activity);
      pkg = (String) type.getMethod("getLaunchedFromPackage").invoke(activity);
    } catch (ReflectiveOperationException ignored) {
      // 旧版本通过系统维护的调用包名取得同一用户的 UID。
    }
    if (pkg == null || pkg.isEmpty() || uid < ANDROID_APP_UID_START) {
      pkg = activity.getCallingPackage();
      if (pkg == null || pkg.isEmpty()) return;
      uid = activity.getPackageManager().getApplicationInfo(pkg, 0).uid;
    }
    if (uid % ANDROID_USER_ID_OFFSET < ANDROID_APP_UID_START) return;
    String target = safSelectionTarget(uri, uid / ANDROID_USER_ID_OFFSET);
    if (target == null) return;
    String timestamp =
        new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(new java.util.Date());
    emitMonitorRecord(
        timestamp
            + "|"
            + activity.getPackageName()
            + "|"
            + pkg
            + "|SELECT|"
            + target
                .replace("%", "%25")
                .replace("|", "%7C")
                .replace("\r", "%0D")
                .replace("\n", "%0A")
            + "|field_encoding=percent|ret=0|errno=0|identify_method=saf_provider"
            + "|identify_reliability=high|event_role=request|op=saf_select|op_filter=saf_select"
            + "|source=saf_provider|caller_uid="
            + uid);
  }

  private static String safSelectionTarget(android.net.Uri uri, int userId) {
    if (uri == null || !"content".equals(uri.getScheme())) return null;
    if ("com.android.externalstorage.documents".equals(uri.getAuthority())
        && uri.getPathSegments().size() == 2
        && "document".equals(uri.getPathSegments().get(0))) {
      String id = android.provider.DocumentsContract.getDocumentId(uri);
      if (id.startsWith("primary:")) {
        String relative = id.substring("primary:".length());
        boolean valid = relative.indexOf('\0') < 0;
        for (String part : relative.split("/", -1)) {
          if (part.isEmpty() || part.equals(".") || part.equals("..")) valid = false;
        }
        if (valid) return "/storage/emulated/" + userId + "/" + relative;
      }
    }
    // 不为监视打开文档；其它 Provider 的 ID 由其自身解释。
    return uri.toString();
  }

  // 注入入口：直接查找已知 Provider 类并 hook，同时保留 attachInfo 兜底。
  public static boolean installMediaProviderHook() {
    try {
      // 策略1: 直接通过 ClassLoader 查找当前进程已加载的 Provider 类。
      boolean directHooked = tryDirectProviderHook();
      tryInstallDirectoryHooks();
      tryInstallActivityThreadProviderHook();
      tryInstallMediaFileUtilsHooksForKnownLoaders();
      // 策略2: 兜底 - hook attachInfo 等待 Provider 实例触发。
      Class<?> cpClass = Class.forName("android.content.ContentProvider");
      installMutationFallback(cpClass);
      Method attachInfo = findAttachInfo(cpClass);
      if (attachInfo == null) return directHooked;
      Method callback = Hooker.class.getDeclaredMethod("attachInfoCallback", Object[].class);
      callback.setAccessible(true);
      Hooker hooker = new Hooker();
      Method backup = hooker.doHook(attachInfo, callback);
      if (backup == null) return directHooked;
      backup.setAccessible(true);
      hooker.backup = backup;
      hooker.target = attachInfo;
      HOOKS.add(hooker);
      return true;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean tryDirectProviderHook() {
    String[] candidates = providerHookClassCandidates();
    boolean hookedAny = false;
    for (String name : candidates) {
      try {
        Class<?> clazz = Class.forName(name);
        logInfo("tryDirectProviderHook: found class " + name);
        tryInstallQueryHook(clazz);
        tryInstallOpenHook(clazz);
        tryInstallMutationHook(clazz);
        tryInstallFuseHook(clazz);
        if (isMediaProviderClass(clazz.getName())) {
          tryInstallMediaFileColumnHooks(clazz);
          tryInstallMediaFileUtilsHooks(clazz.getClassLoader());
        }
        hookedAny = true;
      } catch (ClassNotFoundException ignored) {
        // 当前进程中不存在此类
      } catch (Throwable t) {
        logWarn("tryDirectProviderHook error for " + name, t);
      }
    }
    return hookedAny || !QUERY_HOOK_PENDING;
  }

  private static synchronized void tryLoadAndHookMediaProvider(ClassLoader loader) {
    if (loader == null) return;
    String[] candidates = providerHookClassCandidates();
    for (String name : candidates) {
      try {
        Class<?> clazz = loader.loadClass(name);
        if (clazz != null) {
          if (isMediaProviderClass(clazz.getName())) {
            logInfo("java hook media provider class loaded " + clazz.getName());
            try {
              tryInstallMediaFileColumnHooks(clazz);
            } catch (Throwable t) {
              logWarn("java hook media file columns loader failed " + name, t);
            }
            try {
              tryInstallMediaFileUtilsHooks(clazz.getClassLoader());
            } catch (Throwable t) {
              logWarn("java hook media FileUtils loader failed " + name, t);
            }
          }
          try {
            tryInstallQueryHook(clazz);
          } catch (Throwable t) {
            logWarn("java hook media query installer failed " + name, t);
          }
          try {
            tryInstallOpenHook(clazz);
          } catch (Throwable t) {
            logWarn("java hook media open installer failed " + name, t);
          }
          try {
            tryInstallMutationHook(clazz);
          } catch (Throwable t) {
            logWarn("java hook media mutation installer failed " + name, t);
          }
          try {
            tryInstallFuseHook(clazz);
          } catch (Throwable t) {
            logWarn("java hook media fuse installer failed " + name, t);
          }
        }
      } catch (ClassNotFoundException ignored) {
      } catch (Throwable ignored) {
      }
    }
  }

  private static String[] providerHookClassCandidates() {
    return new String[] {
      "com.android.providers.media.MediaProvider",
      "com.android.providers.media.module.MediaProvider",
      "com.google.android.providers.media.MediaProvider",
      "com.google.android.providers.media.module.MediaProvider",
      "com.android.providers.downloads.DownloadProvider",
      "com.android.providers.downloads.DownloadStorageProvider",
      "com.android.externalstorage.ExternalStorageProvider",
      "com.android.documentsui.archives.ArchivesProvider"
    };
  }

  private static Method findAttachInfo(Class<?> cpClass) {
    for (Method m : cpClass.getDeclaredMethods()) {
      if (!"attachInfo".equals(m.getName())) continue;
      Class<?>[] params = m.getParameterTypes();
      if (params.length == 2
          && "android.content.Context".equals(params[0].getName())
          && "android.content.pm.ProviderInfo".equals(params[1].getName())) {
        return m;
      }
    }
    return null;
  }

  private static Object currentActivityThread() {
    try {
      Class<?> clazz = Class.forName("android.app.ActivityThread");
      Method method = clazz.getDeclaredMethod("currentActivityThread");
      method.setAccessible(true);
      return method.invoke(null);
    } catch (Throwable ignored) {
      return null;
    }
  }

  static Object fieldValue(Object target, String name) {
    if (target == null || name == null) return null;
    for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
      try {
        Field field = c.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
      } catch (NoSuchFieldException ignored) {
      } catch (Throwable ignored) {
        return null;
      }
    }
    return null;
  }

  private static synchronized void tryInstallQueryHook(Class<?> clazz) {
    if (!QUERY_HOOK_PENDING) return;
    for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
      String name = c.getName();
      if (!isMediaProviderClass(name)) continue;
      if (!HOOKED_QUERY_CLASSES.add(name)) continue;
      installQueryOn(c);
    }
  }

  private static synchronized void tryInstallOpenHook(Class<?> clazz) {
    for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
      String name = c.getName();
      if (!isProviderOpenHookClass(name)) continue;
      if (!HOOKED_OPEN_CLASSES.add(name)) continue;
      installOpenOn(c);
    }
  }

  private static synchronized void tryInstallMutationHook(Class<?> clazz) {
    for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
      String name = c.getName();
      if (!isProviderMutationHookClass(name)) continue;
      if (!HOOKED_MUTATION_CLASSES.add(name)) continue;
      installMutationOn(c);
    }
  }

  private static synchronized void tryInstallMediaFileColumnHooks(Class<?> clazz) {
    if (clazz == null) return;
    if (isMediaProviderClass(clazz.getName())) {
      installBindingWriter(clazz.getClassLoader());
      installMediaScanner(clazz.getClassLoader());
    }
    try {
      boolean firstClassObservation = MEDIA_FILE_COLUMN_CLASSES_LOGGED.add(clazz);
      if (firstClassObservation) {
        logInfo("java hook media file columns class found " + clazz.getName());
      }
      Method callback =
          Hooker.class.getDeclaredMethod("providerMediaFileColumnCallback", Object[].class);
      callback.setAccessible(true);
      int candidateMethodCount = 0;
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          String name = method.getName();
          if (!("ensureFileColumns".equals(name)
              || "ensureUniqueFileColumns".equals(name)
              || "ensureNonUniqueFileColumns".equals(name))) continue;
          if (!hasContentValuesParameter(method)) continue;
          candidateMethodCount++;
          String sig = describeMethod(method);
          if (!HOOKED_MEDIA_FILE_COLUMN_METHODS.add(method)) continue;
          try {
            method.setAccessible(true);
            Hooker hooker = new Hooker();
            Method backup = hooker.doHook(method, callback);
            if (backup == null) {
              HOOKED_MEDIA_FILE_COLUMN_METHODS.remove(method);
              logWarn("java hook media file columns failed " + sig);
              continue;
            }
            backup.setAccessible(true);
            hooker.backup = backup;
            hooker.target = method;
            HOOKS.add(hooker);
            logInfo("java hook media file columns ok " + sig);
          } catch (Throwable t) {
            // 单个私有重载被运行时拒绝时，仍需继续安装公开包装方法。
            HOOKED_MEDIA_FILE_COLUMN_METHODS.remove(method);
            logWarn("java hook media file columns installer failed " + sig, t);
          }
        }
      }
      if (firstClassObservation && candidateMethodCount == 0) {
        logWarn("java hook media file columns target methods missing " + clazz.getName());
      }
    } catch (Throwable t) {
      logWarn("java hook media file columns installer failed " + clazz, t);
    }
  }

  private static synchronized void bindMediaScanProvider(android.content.ContentProvider provider) {
    if (mediaScanFiles == null && provider.getContext() != null) {
      mediaScanFiles = new MediaScanFiles(provider);
    }
  }

  private static final HashSet<ClassLoader> BINDING_LOADERS = new HashSet<>();

  private static void installBindingWriter(ClassLoader loader) {
    if (BINDING_LOADERS.contains(loader)) return;
    try {
      Class<?> builder =
          Class.forName("com.android.providers.media.util.SQLiteQueryBuilder", false, loader);
      Method insert =
          builder.getDeclaredMethod(
              "insert", android.database.sqlite.SQLiteDatabase.class, ContentValues.class);
      Class<?> helper = Class.forName("com.android.providers.media.DatabaseHelper", false, loader);
      Method update =
          builder.getDeclaredMethod(
              "update",
              android.database.sqlite.SQLiteDatabase.class,
              ContentValues.class,
              String.class,
              String[].class);
      Method upgrade =
          helper.getDeclaredMethod(
              "onUpgrade", android.database.sqlite.SQLiteDatabase.class, int.class, int.class);
      if (installInternalMethod(upgrade, "bindingSchemaCallback")
          && installInternalMethod(update, "bindingMoveCallback")
          && installInternalMethod(insert, "bindingInsertCallback")) {
        BINDING_LOADERS.add(loader);
        logInfo("private media binding writer ready");
      }
    } catch (ReflectiveOperationException error) {
      if (BINDING_LOADERS.isEmpty()) logWarn("media binding writer unavailable", error);
    }
  }

  public Object bindingSchemaCallback(Object[] args) throws Throwable {
    Object[] slots = hookSlots(args);
    return MediaBindings.upgrade(
        (android.database.sqlite.SQLiteDatabase) slots[1], () -> callBackup(args));
  }

  public Object bindingMoveCallback(Object[] args) throws Throwable {
    Integer uid = MEDIA_PROVIDER_CALLER_UID.get();
    if (uid == null
        || !"update".equals(MEDIA_PROVIDER_MUTATION_METHOD.get())
        || !isRedirectEnabledForCallerUid(uid)) return callBackup(args);
    Object[] slots = hookSlots(args);
    ContentValues values = (ContentValues) slots[2];
    String next = values.getAsString("_data");
    if (next == null || !"files".equals(fieldValue(slots[0], "mTables"))) return callBackup(args);
    MediaScanFiles files = mediaScanFiles;
    android.database.sqlite.SQLiteDatabase db = (android.database.sqlite.SQLiteDatabase) slots[1];
    String owner = packageNameForUid(uid);
    String privatePath = MediaScanFiles.backing(next, owner, uid / ANDROID_USER_ID_OFFSET);
    if (files == null
        || !files.bindings.path.equals(db.getPath())
        || privatePath == null
        || !privatePath.equals(resolveMediaStoreDirectPathForValues(next, uid)))
      return callBackup(args);
    if (!db.inTransaction()) throw new IllegalStateException("移动私有媒体文件需要条目所在的事务");
    String version = files.bindings.uuid();
    files.bindings.ready(db, version);
    return MediaBindings.move(db, owner, next, () -> callBackup(args));
  }

  public Object bindingInsertCallback(Object[] args) throws Throwable {
    Integer uid = MEDIA_PROVIDER_CALLER_UID.get();
    String method = MEDIA_PROVIDER_MUTATION_METHOD.get();
    Object[] slots = hookSlots(args);
    if (slots.length != 3) throw new IllegalStateException("媒体写入回调的参数不符合预期");
    android.database.sqlite.SQLiteDatabase db = (android.database.sqlite.SQLiteDatabase) slots[1];
    ContentValues values = (ContentValues) slots[2];
    String logical = values.getAsString("_data");
    String owner = values.getAsString("owner_package_name");
    boolean eligible = uid != null && ("insert".equals(method) || "bulkInsert".equals(method));
    boolean enabled = eligible && isRedirectEnabledForCallerUid(uid);
    String table = (String) fieldValue(slots[0], "mTables");
    if (!enabled
        || !"files".equals(table)
        || logical == null
        || owner == null
        || !owner.equals(packageNameForUid(uid))
        || !"external_primary".equals(values.getAsString("volume_name"))) return callBackup(args);
    File file = new File(logical);
    String display = values.getAsString("_display_name");
    String published =
        isPendingFileOf(file.getName(), display)
            ? new File(file.getParent(), display).getPath()
            : logical;
    String expected = MediaScanFiles.backing(published, owner, uid / ANDROID_USER_ID_OFFSET);
    String actual = resolveMediaStoreDirectPathForValues(published, uid);
    if (expected == null || !expected.equals(actual)) return callBackup(args);
    MediaScanFiles files = mediaScanFiles;
    if (files == null || !db.inTransaction() || !files.bindings.path.equals(db.getPath()))
      throw new IllegalStateException("插入私有媒体条目需要对应外部数据库的事务");
    MediaBindings bindings = files.bindings;
    String uuid = bindings.uuid();
    bindings.ready(db, uuid);
    return bindings.insert(db, uuid, owner, logical, () -> callBackup(args));
  }

  private static void installMediaScanner(ClassLoader loader) {
    if (!SCANNER_LOADERS.add(loader)) return;
    try {
      Class<?> scanner =
          Class.forName("com.android.providers.media.scan.ModernMediaScanner", false, loader);
      installScannerMethod(scanner.getDeclaredMethod("scanFile", File.class, int.class));
      Class<?> scan = Class.forName(scanner.getName() + "$Scan", false, loader);
      installScannerMethod(
          scan.getDeclaredMethod(
              "addUnknownIdsAndGetMediaTypeCount", android.os.Bundle.class, long[].class));
      installScannerMethod(
          scan.getDeclaredMethod(
              "visitFile",
              java.nio.file.Path.class,
              java.nio.file.attribute.BasicFileAttributes.class));
    } catch (ReflectiveOperationException error) {
      logWarn("media scanner hook unavailable", error);
    }
  }

  private static void installScannerMethod(Method method) throws ReflectiveOperationException {
    installInternalMethod(method, "mediaScanCallback");
  }

  private static final HashSet<Method> INTERNAL_METHODS = new HashSet<>();

  private static boolean installInternalMethod(Method method, String name)
      throws ReflectiveOperationException {
    if (INTERNAL_METHODS.contains(method)) return true;
    Method callback = Hooker.class.getDeclaredMethod(name, Object[].class);
    method.setAccessible(true);
    callback.setAccessible(true);
    Hooker hooker = new Hooker();
    Method backup = hooker.doHook(method, callback);
    if (backup == null) {
      logWarn("hook rejected " + method, null);
      return false;
    }
    backup.setAccessible(true);
    hooker.backup = backup;
    hooker.target = method;
    INTERNAL_METHODS.add(method);
    HOOKS.add(hooker);
    return true;
  }

  /** 将媒体扫描请求路由到对应文件，并在批量扫描时补入清单记录。 */
  public Object mediaScanCallback(Object[] args) throws Throwable {
    MediaScanFiles files = mediaScanFiles;
    if (files == null) return callBackup(args);
    Object[] slots = hookSlots(args);
    if (slots.length != 3) return callBackup(args);
    boolean directoryEntry =
        slots[1] instanceof java.nio.file.Path
            && slots[2] instanceof java.nio.file.attribute.BasicFileAttributes
            && ((java.nio.file.attribute.BasicFileAttributes) slots[2]).isRegularFile();
    if (slots[1] instanceof File || directoryEntry) {
      String logical = directoryEntry ? slots[1].toString() : ((File) slots[1]).getPath();
      ParcelFileDescriptor scanned;
      enterProviderInternalCall();
      try {
        scanned = files.open(logical);
      } catch (MediaScanFiles.Unavailable unavailable) {
        if (directoryEntry) return java.nio.file.FileVisitResult.CONTINUE;
        scanned = null;
      } finally {
        exitProviderInternalCall();
      }
      try (ParcelFileDescriptor fd = scanned) {
        if (fd == null) return callBackup(args);
        if (directoryEntry) {
          java.nio.file.Path pinned = java.nio.file.Paths.get("/proc/self/fd/" + fd.getFd());
          args =
              replaceArgument(
                  slots,
                  2,
                  java.nio.file.Files.readAttributes(
                      pinned, java.nio.file.attribute.BasicFileAttributes.class));
        }
        pushScannedFile(logical, fd.getFd());
        try {
          return callBackup(args);
        } finally {
          popScannedFile();
        }
      }
    }
    if (slots[1] instanceof android.os.Bundle && slots[2] instanceof long[]) {
      Object uri = fieldValue(slots[0], "mFilesUri");
      if (uri instanceof android.net.Uri) {
        long[] included;
        enterProviderInternalCall();
        try {
          included =
              files.includePrivateFiles(
                  (android.net.Uri) uri, (android.os.Bundle) slots[1], (long[]) slots[2]);
        } finally {
          exitProviderInternalCall();
        }
        if (included != slots[2]) return callBackup(replaceArgument(slots, 2, included));
      }
    }
    return callBackup(args);
  }

  private static synchronized void installMutationFallback(Class<?> clazz) {
    if (clazz == null) return;
    // Transport 完成权限检查并设置归因后才进入 provider，避免拒绝请求提前污染提示。
    installMutationOn(clazz);
  }

  private static synchronized void tryInstallFuseHook(Class<?> clazz) {
    for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
      String name = c.getName();
      if (!isMediaProviderClass(name)) continue;
      if (!HOOKED_FUSE_CLASSES.add(name)) continue;
      installFuseOn(c);
    }
  }

  private static synchronized void tryInstallDirectoryHooks() {
    try {
      Class<?> fileClass = File.class;
      for (String methodName : new String[] {"mkdirs", "mkdir", "getParentFile"}) {
        String key = fileClass.getName() + "#" + methodName;
        if (!HOOKED_DIRECTORY_METHODS.add(key)) continue;
        Method method = fileClass.getDeclaredMethod(methodName);
        Method callback =
            Hooker.class.getDeclaredMethod(
                "getParentFile".equals(methodName)
                    ? "providerFileParentCallback"
                    : "providerDirectoryCallback",
                Object[].class);
        callback.setAccessible(true);
        Hooker hooker = new Hooker();
        Method backup = hooker.doHook(method, callback);
        if (backup == null) {
          HOOKED_DIRECTORY_METHODS.remove(key);
          continue;
        }
        backup.setAccessible(true);
        hooker.backup = backup;
        hooker.target = method;
        HOOKS.add(hooker);
        logInfo("java hook directory ok " + key);
      }
      tryInstallNativeDirectoryHooks();
    } catch (Throwable t) {
      logWarn("java hook directory installer failed", t);
    }
  }

  /**
   * MediaProvider 的部分 Android 版本会内联 java.io.File.mkdirs 与 UnixFileSystem.createDirectory，或通过
   * NIO/libcore Os 直接创建目录。
   *
   * <p>目录创建必须在不可内联的 native 终点使用同一条路径规则，否则会留下公共父目录。
   */
  private static synchronized void tryInstallNativeDirectoryHooks() {
    try {
      Field fileSystemField = File.class.getDeclaredField("fs");
      fileSystemField.setAccessible(true);
      Object fileSystem = fileSystemField.get(null);
      if (fileSystem != null) {
        installFileSystemNativeDirectoryMethod(
            findFileSystemNativeDirectoryMethod(fileSystem.getClass()));
        installFileSystemAccessMethod(findFileSystemAccessMethod(fileSystem.getClass()));
      }
    } catch (Throwable t) {
      logWarn("java hook filesystem native directory runtime lookup failed", t);
    }
    for (String className : new String[] {"java.io.UnixFileSystem", "java.io.LinuxFileSystem"}) {
      try {
        Class<?> fileSystem = Class.forName(className);
        installFileSystemNativeDirectoryMethod(findFileSystemNativeDirectoryMethod(fileSystem));
        installFileSystemAccessMethod(findFileSystemAccessMethod(fileSystem));
      } catch (ClassNotFoundException ignored) {
      } catch (Throwable t) {
        logWarn("java hook filesystem native directory installer failed " + className, t);
      }
    }
    try {
      Class<?> files = Class.forName("java.nio.file.Files");
      for (Method method : files.getDeclaredMethods()) {
        if (!"createDirectories".equals(method.getName())
            && !"createDirectory".equals(method.getName())) continue;
        installNativeDirectoryMethod(method);
      }
    } catch (Throwable t) {
      logWarn("java hook NIO directory installer failed", t);
    }
    try {
      Class<?> os = Class.forName("android.system.Os");
      for (Method method : os.getDeclaredMethods()) {
        if (!"mkdir".equals(method.getName()) && !"mkdirat".equals(method.getName())) continue;
        installNativeDirectoryMethod(method);
      }
    } catch (Throwable t) {
      logWarn("java hook Os directory installer failed", t);
    }
  }

  private static Method findFileSystemNativeDirectoryMethod(Class<?> fileSystem) {
    for (Class<?> c = fileSystem; c != null; c = c.getSuperclass()) {
      try {
        Method method = c.getDeclaredMethod("createDirectory0", File.class);
        if (Modifier.isNative(method.getModifiers())) return method;
      } catch (NoSuchMethodException ignored) {
      }
    }
    return null;
  }

  private static Method findFileSystemAccessMethod(Class<?> fileSystem) {
    for (Class<?> c = fileSystem; c != null; c = c.getSuperclass()) {
      try {
        Method method = c.getDeclaredMethod("checkAccess", File.class, Integer.TYPE);
        if (method.getReturnType() == Boolean.TYPE && !Modifier.isNative(method.getModifiers())) {
          return method;
        }
      } catch (NoSuchMethodException ignored) {
      }
    }
    return null;
  }

  private static void installFileSystemAccessMethod(Method method) throws Throwable {
    if (method == null) return;
    String key = describeMethod(method);
    if (!HOOKED_FILE_SYSTEM_ACCESS_METHODS.add(key)) return;
    Method callback =
        Hooker.class.getDeclaredMethod("providerFileSystemAccessCallback", Object[].class);
    callback.setAccessible(true);
    method.setAccessible(true);
    Hooker hooker = new Hooker();
    Method backup = hooker.doHook(method, callback);
    if (backup == null) {
      HOOKED_FILE_SYSTEM_ACCESS_METHODS.remove(key);
      logWarn("java hook filesystem access rejected " + key);
      return;
    }
    backup.setAccessible(true);
    hooker.backup = backup;
    hooker.target = method;
    HOOKS.add(hooker);
    logInfo("java hook filesystem access ok " + key);
  }

  public Object providerFileSystemAccessCallback(Object[] args) throws Throwable {
    Object[] actualArgs = unwrapArgs(args);
    if (actualArgs == null) return callBackup(args);
    File source = null;
    Integer access = null;
    for (Object value : actualArgs) {
      if (source == null && value instanceof File) source = (File) value;
      if (value instanceof Integer) access = (Integer) value;
    }
    if (source != null
        && access != null
        && access.intValue() == FILE_SYSTEM_ACCESS_OK
        && isProviderVirtualPathVisible(source.getPath())) {
      logInfo("java filesystem virtual exists path=" + source.getPath());
      return Boolean.TRUE;
    }
    return callBackup(args);
  }

  private static void installNativeDirectoryMethod(Method method) throws Throwable {
    if (method == null) return;
    String key = describeMethod(method);
    if (!HOOKED_NATIVE_DIRECTORY_METHODS.add(key)) return;
    Method callback =
        Hooker.class.getDeclaredMethod("providerNativeDirectoryCallback", Object[].class);
    callback.setAccessible(true);
    method.setAccessible(true);
    Hooker hooker = new Hooker();
    Method backup = hooker.doHook(method, callback);
    if (backup == null) {
      HOOKED_NATIVE_DIRECTORY_METHODS.remove(key);
      logWarn("java hook native directory rejected " + key);
      return;
    }
    backup.setAccessible(true);
    hooker.backup = backup;
    hooker.target = method;
    HOOKS.add(hooker);
    logInfo("java hook native directory ok " + key);
  }

  private static void installFileSystemNativeDirectoryMethod(Method method) {
    String key = describeMethod(method);
    if (!HOOKED_NATIVE_DIRECTORY_METHODS.add(key)) return;
    try {
      method.setAccessible(true);
      if (!new Hooker().doHookFileSystemCreateDirectory(method)) {
        HOOKED_NATIVE_DIRECTORY_METHODS.remove(key);
        logWarn("java hook filesystem native directory rejected " + key);
        return;
      }
      logInfo("java hook filesystem native directory ok " + key);
    } catch (Throwable t) {
      HOOKED_NATIVE_DIRECTORY_METHODS.remove(key);
      logWarn("java hook filesystem native directory failed " + key, t);
    }
  }

  private static File rewriteFileSystemNativeDirectory(File source) {
    if (source == null) return null;
    int callerUid = mediaDirectoryCallerUid();
    if (callerUid < ANDROID_APP_UID_START) return source;
    String sourcePath = source.getPath();
    recordProviderDirectoryPath(sourcePath, callerUid, android.os.Binder.getCallingPid());
    String mappingPath = mediaStoreDisplayPath(sourcePath, callerUid);
    if (mappingPath == null) mappingPath = sourcePath;
    String directPath = resolveMediaStoreDirectPathForValues(mappingPath, callerUid);
    if (directPath == null || directPath.equals(sourcePath)) return source;
    logInfo("media filesystem native directory from=" + sourcePath + " to=" + directPath);
    return new File(directPath);
  }

  private static boolean enterFileSystemNativeDirectoryCallerScope(File source) {
    return source != null && enterDirectoryCallerScope(source.getPath());
  }

  public Object providerNativeDirectoryCallback(Object[] args) throws Throwable {
    if (Boolean.TRUE.equals(DIRECTORY_REDIRECT_ACTIVE.get())) return callBackup(args);
    Object[] actualArgs = unwrapArgs(args);
    if (actualArgs == null) return callBackup(args);
    int pathIndex = -1;
    String sourcePath = null;
    for (int i = 0; i < actualArgs.length; i++) {
      Object value = actualArgs[i];
      if (value instanceof File) {
        pathIndex = i;
        sourcePath = ((File) value).getPath();
        break;
      }
      if (value instanceof Path) {
        pathIndex = i;
        sourcePath = value.toString();
        break;
      }
      if (value instanceof String
          && (((String) value).startsWith("/storage/emulated/")
              || ((String) value).startsWith("/data/media/"))) {
        pathIndex = i;
        sourcePath = (String) value;
        break;
      }
    }
    if (pathIndex < 0 || sourcePath == null) return callBackup(args);
    boolean enteredScope = enterDirectoryCallerScope(sourcePath);
    try {
      int callerUid = mediaDirectoryCallerUid();
      recordProviderDirectoryPath(sourcePath, callerUid, android.os.Binder.getCallingPid());
      if (callerUid < ANDROID_APP_UID_START) return callBackup(args);
      String mappingPath = mediaStoreDisplayPath(sourcePath, callerUid);
      if (mappingPath == null) mappingPath = sourcePath;
      String directPath = resolveMediaStoreDirectPathForValues(mappingPath, callerUid);
      if (directPath == null || directPath.equals(sourcePath)) return callBackup(args);
      Object sourceArg = actualArgs[pathIndex];
      Object replacement =
          sourceArg instanceof File
              ? new File(directPath)
              : sourceArg instanceof Path ? Paths.get(directPath) : directPath;
      replaceActualArg(args, actualArgs, pathIndex, replacement);
      DIRECTORY_REDIRECT_ACTIVE.set(Boolean.TRUE);
      try {
        Object result = callBackup(args);
        logInfo(
            "media native directory method="
                + (target instanceof Method ? ((Method) target).getName() : null)
                + " from="
                + sourcePath
                + " to="
                + directPath
                + " result="
                + result);
        return result;
      } finally {
        DIRECTORY_REDIRECT_ACTIVE.remove();
      }
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  private static synchronized void tryInstallActivityThreadProviderHook() {
    try {
      Class<?> activityThread = Class.forName("android.app.ActivityThread");
      Method callback =
          Hooker.class.getDeclaredMethod("activityThreadInstallProviderCallback", Object[].class);
      callback.setAccessible(true);
      for (Method method : activityThread.getDeclaredMethods()) {
        if (!"installProvider".equals(method.getName())) continue;
        String key = describeMethod(method);
        if (!HOOKED_ACTIVITY_THREAD_METHODS.add(key)) continue;
        Hooker hooker = new Hooker();
        Method backup = hooker.doHook(method, callback);
        if (backup == null) {
          HOOKED_ACTIVITY_THREAD_METHODS.remove(key);
          logWarn("java hook ActivityThread installProvider failed " + key);
          continue;
        }
        backup.setAccessible(true);
        hooker.backup = backup;
        hooker.target = method;
        HOOKS.add(hooker);
        logInfo("java hook ActivityThread installProvider ok " + key);
      }
    } catch (Throwable t) {
      logWarn("java hook ActivityThread installProvider installer failed", t);
    }
  }

  public Object activityThreadInstallProviderCallback(Object[] args) throws Throwable {
    Object result = callBackup(args);
    android.content.ContentProvider provider = providerFromObject(result, 0);
    if (provider != null && isMediaProviderClass(provider.getClass().getName())) {
      ClassLoader loader = provider.getClass().getClassLoader();
      logInfo("java hook media provider loader acquired " + loader);
      tryLoadAndHookMediaProvider(loader);
      tryInstallMediaFileColumnHooks(provider.getClass());
      tryInstallMediaFileUtilsHooks(loader);
    }
    return result;
  }

  private static synchronized void tryInstallMediaFileUtilsHooks(ClassLoader loader) {
    if (loader == null) return;
    Method callback;
    try {
      callback = Hooker.class.getDeclaredMethod("providerMediaFileUtilsCallback", Object[].class);
      callback.setAccessible(true);
    } catch (Throwable t) {
      logWarn("java hook media FileUtils callback unavailable", t);
      return;
    }
    for (String className : MEDIA_FILE_UTILS_CLASS_NAMES) {
      try {
        Class<?> fileUtils = Class.forName(className, false, loader);
        boolean firstClassObservation = MEDIA_FILE_UTILS_CLASSES_LOGGED.add(className);
        if (firstClassObservation) {
          logInfo("java hook media FileUtils class found " + className);
        }
        int candidateMethodCount = 0;
        for (Method method : fileUtils.getDeclaredMethods()) {
          String methodName = method.getName();
          if ("buildFile".equals(methodName)
              || "buildUniqueFile".equals(methodName)
              || "buildNonUniqueFile".equals(methodName)
              || "mkdirs".equals(methodName)
              || "mkdir".equals(methodName)
              || "computeValuesFromData".equals(methodName)
              || "computeDataFromValues".equals(methodName)) {
            candidateMethodCount++;
            try {
              installMediaFileUtilsMethod(fileUtils, method, callback);
            } catch (Throwable t) {
              logWarn("java hook media FileUtils method failed " + method, t);
            }
          }
        }
        if (firstClassObservation && candidateMethodCount == 0) {
          logWarn("java hook media FileUtils target methods missing " + className);
        }
      } catch (ClassNotFoundException ignored) {
        // AOSP 与 Google MediaProvider 使用不同的 Java 包名，缺失候选属于正常情况。
      } catch (Throwable t) {
        logWarn("java hook media FileUtils installer failed " + className, t);
      }
    }
  }

  /**
   * MediaProvider 的模块类可能由独立的 APEX 或 PathClassLoader 加载，注入入口拿到的 ContentProvider 类加载器不一定就是该加载器。启动和首次
   * mutation 时同时探测已知加载器， 避免只在错误的 loader 上尝试导致 FileUtils hook 永久缺失。
   */
  private static void tryInstallMediaFileUtilsHooksForKnownLoaders() {
    HashSet<ClassLoader> loaders = new HashSet<>();
    loaders.add(Hooker.class.getClassLoader());
    loaders.add(ClassLoader.getSystemClassLoader());
    loaders.add(Thread.currentThread().getContextClassLoader());
    try {
      loaders.add(Class.forName("android.content.ContentProvider").getClassLoader());
    } catch (Throwable ignored) {
    }
    try {
      loaders.add(Class.forName("android.app.ActivityThread").getClassLoader());
    } catch (Throwable ignored) {
    }
    for (ClassLoader loader : loaders) {
      if (loader == null) continue;
      tryInstallMediaFileUtilsHooks(loader);
      tryLoadAndHookMediaProvider(loader);
    }
  }

  private static void installMediaFileUtilsMethod(
      Class<?> fileUtils, Method method, Method callback) throws Throwable {
    String methodName = method.getName();
    StringBuilder keyBuilder =
        new StringBuilder(fileUtils.getName()).append('#').append(methodName);
    for (Class<?> parameterType : method.getParameterTypes()) {
      keyBuilder.append('(').append(parameterType.getName()).append(')');
    }
    String key = keyBuilder.toString();
    if (!HOOKED_MEDIA_FILE_UTILS_METHODS.add(key)) return;
    method.setAccessible(true);
    Hooker hooker = new Hooker();
    Method backup = hooker.doHook(method, callback);
    if (backup == null) {
      HOOKED_MEDIA_FILE_UTILS_METHODS.remove(key);
      if (MEDIA_FILE_UTILS_REJECTED_LOGGED.add(key)) {
        logWarn("java hook media FileUtils rejected " + key);
      }
      return;
    }
    backup.setAccessible(true);
    hooker.backup = backup;
    hooker.target = method;
    HOOKS.add(hooker);
    logInfo("java hook media FileUtils ok " + key);
  }

  private static boolean isMediaProviderClass(String name) {
    if (name == null) return false;
    for (String candidate : MEDIA_PROVIDER_CLASS_NAMES) {
      if (candidate.equals(name)) return true;
    }
    return false;
  }

  private static boolean isProviderOpenHookClass(String name) {
    return isMediaProviderClass(name) || isSafWriteProviderClass(name);
  }

  private static boolean isProviderOpenMethodName(String name) {
    return "openFile".equals(name)
        || "openAssetFile".equals(name)
        || "openTypedAssetFile".equals(name);
  }

  private static boolean isProviderMutationHookClass(String name) {
    return isMediaProviderClass(name) || isSafWriteProviderClass(name);
  }

  private static boolean isSafWriteProviderClass(String name) {
    return "com.android.providers.downloads.DownloadProvider".equals(name)
        || "com.android.providers.downloads.DownloadStorageProvider".equals(name)
        || "com.android.externalstorage.ExternalStorageProvider".equals(name)
        || "com.android.documentsui.archives.ArchivesProvider".equals(name);
  }

  private static boolean isMediaProviderHooker(Hooker hooker) {
    if (hooker == null || !(hooker.target instanceof Method)) return false;
    return isMediaProviderClass(((Method) hooker.target).getDeclaringClass().getName());
  }

  private static boolean isMediaProviderHookerOrReceiver(Hooker hooker, Object[] rawArgs) {
    if (isMediaProviderHooker(hooker)) return true;
    android.content.ContentProvider receiver = providerReceiver(rawArgs);
    if (receiver == null) return false;
    for (Class<?> c = receiver.getClass(); c != null; c = c.getSuperclass()) {
      if (isMediaProviderClass(c.getName())) return true;
    }
    return false;
  }

  private static boolean hasMediaStoreUriArg(Object[] args) {
    if (args == null) return false;
    for (Object arg : args) {
      if (hasMediaStoreUriArg(arg, 0)) return true;
    }
    return false;
  }

  private static boolean hasMediaStoreUriArg(Object arg, int depth) {
    if (arg == null || depth > 3) return false;
    if (arg instanceof android.net.Uri && String.valueOf(arg).startsWith("content://media/")) {
      return true;
    }
    if (arg instanceof Object[]) {
      Object[] values = (Object[]) arg;
      for (int i = 0; i < values.length; i++) {
        if (hasMediaStoreUriArg(values[i], depth + 1)) return true;
      }
    }
    return false;
  }

  private static boolean hasSafeMediaStoreMutationValues(Object[] args) {
    if (args == null) return false;
    for (Object arg : args) {
      if (arg instanceof ContentValues) {
        if (hasSafeMediaStoreMutationValue((ContentValues) arg)) return true;
      } else if (arg instanceof ContentValues[]) {
        ContentValues[] values = (ContentValues[]) arg;
        for (int i = 0; i < values.length; i++) {
          if (hasSafeMediaStoreMutationValue(values[i])) return true;
        }
      }
    }
    return false;
  }

  private static boolean hasSafeMediaStoreMutationValue(ContentValues values) {
    if (values == null || values.size() == 0) return false;
    String data = firstString(values, "_data", "data");
    if (isSafePublicMediaValuePath(data)) return true;
    String relative = values.getAsString("relative_path");
    if (relative == null || relative.length() == 0)
      relative = relativePathFromDirectoryColumns(values);
    return isSafePublicMediaRelativePath(relative);
  }

  private static boolean shouldProbeMediaStoreMutationPatch(int callerUid) {
    return callerUid >= 0;
  }

  private static android.content.ContentProvider providerReceiver(Object[] rawArgs) {
    Object receiver = null;
    if (rawArgs != null && rawArgs.length > 0) {
      receiver = rawArgs[0];
      if (rawArgs.length == 1 && rawArgs[0] instanceof Object[]) {
        Object[] nested = (Object[]) rawArgs[0];
        if (nested.length > 0) receiver = nested[0];
      }
    }
    if (receiver instanceof android.content.ContentProvider)
      return (android.content.ContentProvider) receiver;
    if (receiver != null) {
      for (Class<?> clazz = receiver.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
        try {
          Method getProvider = clazz.getDeclaredMethod("getContentProvider");
          getProvider.setAccessible(true);
          Object value = getProvider.invoke(receiver);
          if (value instanceof android.content.ContentProvider) {
            return (android.content.ContentProvider) value;
          }
        } catch (Throwable ignored) {
        }
      }
      for (Class<?> clazz = receiver.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
        for (Field field : clazz.getDeclaredFields()) {
          try {
            field.setAccessible(true);
            Object value = field.get(receiver);
            if (value instanceof android.content.ContentProvider) {
              return (android.content.ContentProvider) value;
            }
          } catch (Throwable ignored) {
          }
        }
      }
    }
    return null;
  }

  private static android.content.ContentProvider providerFromObject(Object value, int depth) {
    if (value == null || depth > 4) return null;
    if (value instanceof android.content.ContentProvider) {
      return (android.content.ContentProvider) value;
    }
    for (Class<?> clazz = value.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
      try {
        Method getProvider = clazz.getDeclaredMethod("getContentProvider");
        getProvider.setAccessible(true);
        Object provider = getProvider.invoke(value);
        if (provider instanceof android.content.ContentProvider) {
          return (android.content.ContentProvider) provider;
        }
      } catch (Throwable ignored) {
      }
    }
    if (value instanceof Object[]) {
      for (Object item : (Object[]) value) {
        android.content.ContentProvider provider = providerFromObject(item, depth + 1);
        if (provider != null) return provider;
      }
      return null;
    }
    if (value instanceof Map) {
      int count = 0;
      for (Object item : ((Map<?, ?>) value).values()) {
        android.content.ContentProvider provider = providerFromObject(item, depth + 1);
        if (provider != null) return provider;
        if (++count >= 32) break;
      }
      return null;
    }
    for (Class<?> clazz = value.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
      for (Field field : clazz.getDeclaredFields()) {
        if (!android.content.ContentProvider.class.isAssignableFrom(field.getType())
            && !field.getName().contains("provider")) continue;
        try {
          field.setAccessible(true);
          android.content.ContentProvider provider =
              providerFromObject(field.get(value), depth + 1);
          if (provider != null) return provider;
        } catch (Throwable ignored) {
        }
      }
    }
    return null;
  }

  private static void tryInstallMediaProviderFromActivityThread() {
    Object thread = currentActivityThread();
    if (thread == null) return;
    for (Class<?> clazz = thread.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
      try {
        Field field = clazz.getDeclaredField("mProviderMap");
        field.setAccessible(true);
        android.content.ContentProvider provider = providerFromObject(field.get(thread), 0);
        if (provider != null && isMediaProviderClass(provider.getClass().getName())) {
          ClassLoader loader = provider.getClass().getClassLoader();
          logInfo("java hook media provider loader acquired from ActivityThread " + loader);
          tryLoadAndHookMediaProvider(loader);
          tryInstallMediaFileColumnHooks(provider.getClass());
          tryInstallMediaFileUtilsHooks(loader);
          return;
        }
      } catch (Throwable ignored) {
      }
    }
  }

  private static void installQueryOn(Class<?> clazz) {
    try {
      Method callback = Hooker.class.getDeclaredMethod("callback", Object[].class);
      callback.setAccessible(true);
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          if (!"query".equals(method.getName())) continue;
          String sig = describeMethod(method);
          Hooker hooker = new Hooker();
          Method backup = hooker.doHook(method, callback);
          if (backup == null) {
            logWarn("java hook query failed " + sig);
            continue;
          }
          backup.setAccessible(true);
          hooker.backup = backup;
          hooker.target = method;
          HOOKS.add(hooker);
          QUERY_HOOK_PENDING = false;
          logInfo("java hook query ok " + sig);
        }
      }
    } catch (Throwable ignored) {
    }
  }

  private static void installOpenOn(Class<?> clazz) {
    try {
      Method callback = Hooker.class.getDeclaredMethod("providerOpenCallback", Object[].class);
      callback.setAccessible(true);
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          String name = method.getName();
          if (!isProviderOpenMethodName(name)) continue;
          String sig = describeMethod(method);
          Hooker hooker = new Hooker();
          Method backup = hooker.doHook(method, callback);
          if (backup == null) {
            logWarn("java hook open failed " + sig);
            continue;
          }
          backup.setAccessible(true);
          hooker.backup = backup;
          hooker.target = method;
          HOOKS.add(hooker);
          logInfo("java hook open ok " + sig);
        }
      }
    } catch (Throwable ignored) {
    }
  }

  private static void installMutationOn(Class<?> clazz) {
    try {
      Method callback = Hooker.class.getDeclaredMethod("providerMutationCallback", Object[].class);
      callback.setAccessible(true);
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          String name = method.getName();
          if (!"insert".equals(name) && !"update".equals(name) && !"bulkInsert".equals(name))
            continue;
          if (!hasContentValuesParameter(method)) continue;
          String sig = describeMethod(method);
          if (!HOOKED_MUTATION_METHODS.add(sig)) continue;
          Hooker hooker = new Hooker();
          Method backup = hooker.doHook(method, callback);
          if (backup == null) {
            HOOKED_MUTATION_METHODS.remove(sig);
            logWarn("java hook media mutation failed " + sig);
            continue;
          }
          backup.setAccessible(true);
          hooker.backup = backup;
          hooker.target = method;
          HOOKS.add(hooker);
          logInfo("java hook media mutation ok " + sig);
        }
      }
    } catch (Throwable t) {
      logWarn("java hook media mutation installer failed " + clazz, t);
    }
  }

  private static boolean hasContentValuesParameter(Method method) {
    Class<?>[] params = method.getParameterTypes();
    for (Class<?> param : params) {
      if (ContentValues.class.isAssignableFrom(param)
          || ContentValues[].class.isAssignableFrom(param)) return true;
    }
    return false;
  }

  private static void installFuseOn(Class<?> clazz) {
    try {
      Method fuseCallback = Hooker.class.getDeclaredMethod("providerFuseCallback", Object[].class);
      Method fileOpenCallback =
          Hooker.class.getDeclaredMethod("providerFileOpenCallback", Object[].class);
      fuseCallback.setAccessible(true);
      fileOpenCallback.setAccessible(true);
      for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
        for (Method method : c.getDeclaredMethods()) {
          boolean isFileOpen = isFuseFileOpenMethod(method);
          if (!isFileOpen && !isFuseMutationMethod(method)) continue;
          String sig = describeMethod(method);
          Hooker hooker = new Hooker();
          Method backup = hooker.doHook(method, isFileOpen ? fileOpenCallback : fuseCallback);
          if (backup == null) {
            logWarn("java hook fuse failed " + sig);
            continue;
          }
          backup.setAccessible(true);
          hooker.backup = backup;
          hooker.target = method;
          HOOKS.add(hooker);
          logInfo("java hook fuse ok " + sig);
        }
      }
    } catch (Throwable ignored) {
    }
  }

  private static boolean isFuseMutationMethod(Method method) {
    if (method == null) return false;
    Class<?> returnType = method.getReturnType();
    if (returnType != Integer.TYPE && returnType != Integer.class) return false;
    String name = method.getName();
    Class<?>[] params = method.getParameterTypes();
    if ("insertFileIfNecessaryForFuse".equals(name)) {
      return params.length == 2 && params[0] == String.class && params[1] == Integer.TYPE;
    }
    if ("deleteFileForFuse".equals(name)) {
      return (params.length == 2 || params.length == 3)
          && params[0] == String.class
          && params[1] == Integer.TYPE;
    }
    if ("renameForFuse".equals(name)) {
      return params.length == 3
          && params[0] == String.class
          && params[1] == String.class
          && params[2] == Integer.TYPE;
    }
    if ("isDirAccessAllowedForFuse".equals(name)) {
      return params.length == 3
          && params[0] == String.class
          && params[1] == Integer.TYPE
          && params[2] == Integer.TYPE;
    }
    if ("isDirectoryCreationOrDeletionAllowedForFuse".equals(name)) {
      return params.length == 3
          && params[0] == String.class
          && params[1] == Integer.TYPE
          && params[2] == Boolean.TYPE;
    }
    return false;
  }

  private static boolean isFuseFileOpenMethod(Method method) {
    if (method == null) return false;
    String name = method.getName();
    if (!"onFileOpenForFuse".equals(name) && !"onFileOpen".equals(name)) return false;
    Class<?> returnType = method.getReturnType();
    if (!"com.android.providers.media.FileOpenResult".equals(returnType.getName())) return false;
    Class<?>[] params = method.getParameterTypes();
    return params.length >= 6
        && params[0] == String.class
        && params[1] == String.class
        && params[2] == Integer.TYPE
        && params[3] == Integer.TYPE;
  }

  private static String describeMethod(Method method) {
    StringBuilder sb = new StringBuilder();
    sb.append(method.getDeclaringClass().getName())
        .append('#')
        .append(method.getName())
        .append('(');
    Class<?>[] params = method.getParameterTypes();
    for (int i = 0; i < params.length; i++) {
      if (i > 0) sb.append(',');
      sb.append(params[i].getName());
    }
    sb.append(')');
    return sb.toString();
  }

  private static native String filterPath(String path, int callerUid);

  private static native boolean shouldHideCursorPath(String path, int callerUid);

  private static native String resolveOpenPath(String path, int callerUid);

  private static native boolean storagePathExistsBySyscall(String path);

  /** 游标行存在性判定：按父目录折叠枚举，逐行只查名字；只供行循环使用。 */
  private static native boolean pathExistsForCursorRow(String path);

  /** 整行判定：null 保留原路径，空串隐藏，其余为改写后的路径。 */
  private static native String cursorRowAction(String path, int callerUid, boolean allowMissing);

  private static native boolean isProviderVirtualPathVisible(String path);

  private static native void rememberProviderRedirectSourceDirectory(
      String sourcePath, String targetPath);

  private static native String rewriteMediaStorePath(String path, int callerUid);

  private static native String resolveMediaStoreDirectPath(String path, int callerUid);

  private static native String resolveDownloadPlaceholder(
      String originalPath, String relativePath, String displayName, boolean video, int callerUid);

  private static native String rewriteMediaStoreBucketId(String bucketId, int callerUid);

  private static native void recordQueryAccessPath(String path, int callerUid);

  private static native void recordProviderOpenPath(
      String path, int callerUid, int callerPid, String callerPackage);

  private static native void emitMonitorRecord(String line);

  private static native void recordProviderDirectoryPath(
      String path, int callerUid, int callerPid, String callerPackage);

  private static native void recordProviderOpenSuccess(
      String path, int callerUid, String callerPackage, String opFilter, int resultFd);

  private static native boolean recordReadOnlyFuseOperation(
      int kind,
      String opName,
      String opFilter,
      String path,
      String fromPath,
      int callerUid,
      int flags);

  private static native boolean allowsPublicMappingTarget(String path, int callerUid);

  private static native boolean allowsOwnAndroidPrivatePath(String path, int callerUid);

  private static native boolean isRedirectEnabledForCallerUid(int callerUid);

  private static final ThreadLocal<java.util.ArrayDeque<CallerIdentity>> CALLER_IDENTITIES =
      new ThreadLocal<>();

  private static final class CallerIdentity {
    final int uid;
    final int pid;
    final String packageName;
    final String snapshot;
    final boolean restorable;
    SourceFdCapture sourceFd;

    CallerIdentity(int uid, int pid, String snapshot) {
      org.json.JSONObject fields;
      try {
        fields = new org.json.JSONObject(snapshot == null ? "{}" : snapshot);
      } catch (org.json.JSONException invalid) {
        fields = new org.json.JSONObject();
      }
      this.uid = fields.optInt("uid", uid);
      this.pid = fields.optInt("pid", pid);
      this.packageName = fields.optString("package", "");
      this.snapshot = snapshot;
      this.restorable =
          this.pid > 0
              && fields.optLong("start_time", 0) > 0
              && fields.optString("boundary", "unverified").equals("none")
              && this.packageName.length() > 0;
    }
  }

  private static CallerIdentity currentCallerIdentity() {
    java.util.ArrayDeque<CallerIdentity> stack = CALLER_IDENTITIES.get();
    return stack == null || stack.isEmpty() ? null : stack.peek();
  }

  private static String callerResourceKey(Object resource) {
    CallerIdentity identity = currentCallerIdentity();
    return (identity == null ? "" : identity.uid + ":" + identity.packageName) + ":" + resource;
  }

  private static void enterProviderCallerScope(Object[] args, int uid, int pid) {
    android.content.ContentProvider provider = providerReceiver(args);
    // getCallingPackage 同时验证包名属于 Binder UID；共享 UID 内仍是请求声明的包名。
    String packageName = provider == null ? "" : provider.getCallingPackage();
    enterCallerScope(uid, pid, packageName);
  }

  private static void enterCallerScope(int uid, int pid) {
    enterCallerScope(uid, pid, "");
  }

  private static void enterCallerScope(int uid, int pid, String packageName) {
    enterCallerScope(uid, pid, packageName, null);
  }

  private static void enterCallerScope(int uid, int pid, String packageName, String captured) {
    java.util.ArrayDeque<CallerIdentity> stack = CALLER_IDENTITIES.get();
    if (stack == null) {
      stack = new java.util.ArrayDeque<>();
      CALLER_IDENTITIES.set(stack);
    }
    stack.push(
        new CallerIdentity(uid, pid, nativeEnterCallerScope(uid, pid, packageName, captured)));
  }

  private static void exitCallerScope() {
    try {
      nativeExitCallerScope();
    } finally {
      java.util.ArrayDeque<CallerIdentity> stack = CALLER_IDENTITIES.get();
      if (stack != null) {
        if (!stack.isEmpty()) closeQuietly(stack.pop().sourceFd);
        if (stack.isEmpty()) CALLER_IDENTITIES.remove();
      }
    }
  }

  private static native String nativeEnterCallerScope(
      int uid, int pid, String packageName, String captured);

  private static native void nativeExitCallerScope();

  private static native void enterProviderPassthrough();

  private static native void exitProviderPassthrough();

  private static native void enterProviderVirtualScope();

  private static native void exitProviderVirtualScope();

  private static native boolean isDebugLoggingEnabled();

  private static boolean shouldLog() {
    try {
      return isDebugLoggingEnabled();
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static void logInfo(String message) {
    if (shouldLog()) android.util.Log.i("SRX", message);
  }

  private static void logWarn(String message) {
    if (shouldLog()) android.util.Log.w("SRX", message);
  }

  private static void logWarn(String message, Throwable t) {
    if (shouldLog()) android.util.Log.w("SRX", message, t);
  }

  private static void logDebug(String message) {
    if (shouldLog()) android.util.Log.d("SRX", message);
  }

  private static FuseReadOnlyRequest parseFuseReadOnlyRequest(Hooker hooker, Object[] args) {
    if (hooker == null || !(hooker.target instanceof Method) || args == null) return null;
    String methodName = ((Method) hooker.target).getName();
    if ("insertFileIfNecessaryForFuse".equals(methodName)) {
      if (args.length < 2 || !(args[0] instanceof String)) return null;
      int uid = intArg(args[1], -1);
      return new FuseReadOnlyRequest(
          FUSE_KIND_MKNOD, methodName, "open:create", (String) args[0], "", uid, -1);
    }
    if ("deleteFileForFuse".equals(methodName)) {
      if (args.length < 2 || !(args[0] instanceof String)) return null;
      int uid = intArg(args[1], -1);
      return new FuseReadOnlyRequest(
          FUSE_KIND_UNLINK, methodName, "delete", (String) args[0], "", uid, -1);
    }
    if ("renameForFuse".equals(methodName)) {
      if (args.length < 3 || !(args[0] instanceof String) || !(args[1] instanceof String))
        return null;
      int uid = intArg(args[2], -1);
      return new FuseReadOnlyRequest(
          FUSE_KIND_RENAME, methodName, "rename", (String) args[1], (String) args[0], uid, -1);
    }
    if ("isDirAccessAllowedForFuse".equals(methodName)) {
      if (args.length < 3 || !(args[0] instanceof String)) return null;
      int uid = intArg(args[1], -1);
      int accessType = intArg(args[2], FUSE_DIR_ACCESS_FOR_READ);
      if (accessType == FUSE_DIR_ACCESS_FOR_READ) return null;
      if (accessType == FUSE_DIR_ACCESS_FOR_CREATE) {
        return new FuseReadOnlyRequest(
            FUSE_KIND_MKDIR, methodName, "mkdir", (String) args[0], "", uid, accessType);
      }
      if (accessType == FUSE_DIR_ACCESS_FOR_DELETE) {
        return new FuseReadOnlyRequest(
            FUSE_KIND_RMDIR, methodName, "rmdir", (String) args[0], "", uid, accessType);
      }
      if (accessType == FUSE_DIR_ACCESS_FOR_WRITE) {
        return new FuseReadOnlyRequest(
            FUSE_KIND_OPEN, methodName, "open:write", (String) args[0], "", uid, accessType);
      }
      return new FuseReadOnlyRequest(
          FUSE_KIND_OPEN, methodName, "fuse_dir_access", (String) args[0], "", uid, accessType);
    }
    if ("isDirectoryCreationOrDeletionAllowedForFuse".equals(methodName)) {
      if (args.length < 3 || !(args[0] instanceof String)) return null;
      int uid = intArg(args[1], -1);
      boolean forCreate = args[2] instanceof Boolean && ((Boolean) args[2]).booleanValue();
      return new FuseReadOnlyRequest(
          forCreate ? FUSE_KIND_MKDIR : FUSE_KIND_RMDIR,
          methodName,
          forCreate ? "mkdir" : "rmdir",
          (String) args[0],
          "",
          uid,
          forCreate ? FUSE_DIR_ACCESS_FOR_CREATE : FUSE_DIR_ACCESS_FOR_DELETE);
    }
    return null;
  }

  private static FusePathPatch patchFuseMutationArgs(
      Object[] rawArgs, Object[] actualArgs, FuseReadOnlyRequest request) {
    if (actualArgs == null || request == null || !shouldRewriteFusePath(request)) return null;
    FusePathPatch patch = null;
    if (request.kind == FUSE_KIND_RENAME) {
      patch = rewriteFusePathArg(rawArgs, actualArgs, request, 0, patch);
      patch = rewriteFusePathArg(rawArgs, actualArgs, request, 1, patch);
      return patch;
    }
    return rewriteFusePathArg(rawArgs, actualArgs, request, 0, null);
  }

  private static FusePathPatch patchFuseFileOpenArgs(
      Object[] rawArgs, Object[] actualArgs, FuseFileOpenRequest request) {
    if (actualArgs == null
        || request == null
        || !request.forWrite
        || request.callerUid < ANDROID_APP_UID_START) return null;
    FuseReadOnlyRequest rewriteRequest =
        new FuseReadOnlyRequest(
            FUSE_KIND_OPEN,
            request.method.getName(),
            "open:write",
            request.path,
            request.ioPath,
            request.callerUid,
            -1);
    FusePathPatch patch = rewriteFusePathArg(rawArgs, actualArgs, rewriteRequest, 0, null);
    return rewriteFusePathArg(rawArgs, actualArgs, rewriteRequest, 1, patch);
  }

  private static boolean shouldRewriteFusePath(FuseReadOnlyRequest request) {
    if (request.callerUid < ANDROID_APP_UID_START) return false;
    if (request.kind == FUSE_KIND_MKDIR
        || request.kind == FUSE_KIND_MKNOD
        || request.kind == FUSE_KIND_RENAME
        || request.kind == FUSE_KIND_UNLINK
        || request.kind == FUSE_KIND_RMDIR) return true;
    return request.kind == FUSE_KIND_OPEN
        && request.opFilter != null
        && (request.opFilter.indexOf("write") >= 0 || request.opFilter.indexOf("create") >= 0);
  }

  private static FusePathPatch rewriteFusePathArg(
      Object[] rawArgs,
      Object[] actualArgs,
      FuseReadOnlyRequest request,
      int index,
      FusePathPatch previous) {
    if (actualArgs == null
        || index < 0
        || index >= actualArgs.length
        || !(actualArgs[index] instanceof String)) return previous;
    String original = (String) actualArgs[index];
    String mapped = resolveOpenPathSafe(original, request.callerUid);
    if (mapped == null || mapped.length() == 0 || mapped.equals(original)) return previous;
    replaceActualArg(rawArgs, actualArgs, index, mapped);
    return new FusePathPatch(
        request.opName, request.kind, request.callerUid, index, original, mapped);
  }

  private static String resolveOpenPathSafe(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    try {
      return resolveOpenPath(path, callerUid);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static FuseFileOpenRequest parseFuseFileOpenRequest(Hooker hooker, Object[] args) {
    if (hooker == null || !(hooker.target instanceof Method) || args == null) return null;
    Method method = (Method) hooker.target;
    if (!isFuseFileOpenMethod(method)) return null;
    if (args.length < 6 || !(args[0] instanceof String) || !(args[1] instanceof String))
      return null;
    int uid = intArg(args[2], -1);
    boolean forWrite = isFuseFileOpenForWrite(args);
    return new FuseFileOpenRequest(
        method, (String) args[0], (String) args[1], uid, intArg(args[3], -1), forWrite);
  }

  private static boolean isFuseFileOpenForWrite(Object[] args) {
    if (args == null) return false;
    if (args.length > 4 && args[4] instanceof Integer) {
      int mode = ((Integer) args[4]).intValue();
      boolean write = fileOpenModeHasWriteIntent(mode);
      logFuseFileOpenMode(mode, write);
      if (write) return true;
    }
    for (int i = 5; i < args.length; i++) {
      if (args[i] instanceof Boolean && ((Boolean) args[i]).booleanValue()) return true;
    }
    return false;
  }

  private static boolean fileOpenModeHasWriteIntent(int mode) {
    int access = mode & android.system.OsConstants.O_ACCMODE;
    if (access == android.system.OsConstants.O_WRONLY
        || access == android.system.OsConstants.O_RDWR) return true;
    if ((mode
            & (android.system.OsConstants.O_CREAT
                | android.system.OsConstants.O_TRUNC
                | android.system.OsConstants.O_APPEND))
        != 0) return true;
    return (mode & 0x20000000) != 0
        || // ParcelFileDescriptor write bit.
        (mode & (0x08000000 | 0x04000000 | 0x02000000)) != 0;
  }

  private static int intArg(Object value, int fallback) {
    return value instanceof Integer ? ((Integer) value).intValue() : fallback;
  }

  private static boolean shouldAllowFuseFileOpen(FuseFileOpenRequest request) {
    if (request == null || request.callerUid < ANDROID_APP_UID_START) return false;
    // 映射目标由该应用的 path_mappings 明确产生。MediaProvider 在 FUSE 层仍按目标
    // 公共目录做权限校验时，写入请求也要沿用映射授权，否则 QQ 的分片临时文件会被
    // 误判为“无权写入公共目录”。
    // 应用自身 Android/data、obb 私有目录的读写是 Android 语义本来就允许的操作，
    // 但 MediaProvider 的身份判定在调用方解析高压失效时可能误拒，导致应用读不到
    // 自己的媒体文件；放行口径与其自身 bypass 判定一致（路径属主包与调用 UID 匹配）。
    return allowsPublicMappingTargetSafe(request.path, request.callerUid)
        || allowsPublicMappingTargetSafe(request.ioPath, request.callerUid)
        || allowsOwnAndroidPrivatePathSafe(request.path, request.callerUid)
        || allowsOwnAndroidPrivatePathSafe(request.ioPath, request.callerUid);
  }

  private static boolean allowsOwnAndroidPrivatePathSafe(String path, int callerUid) {
    if (path == null || path.length() == 0) return false;
    try {
      return allowsOwnAndroidPrivatePath(path, callerUid);
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean allowsPublicMappingTargetSafe(String path, int callerUid) {
    if (path == null || path.length() == 0) return false;
    try {
      return allowsPublicMappingTarget(path, callerUid);
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static int fileOpenResultStatus(Object result) {
    if (result == null) return Integer.MIN_VALUE;
    try {
      Field field;
      try {
        field = result.getClass().getField("status");
      } catch (NoSuchFieldException ignored) {
        field = result.getClass().getDeclaredField("status");
        field.setAccessible(true);
      }
      return field.getInt(result);
    } catch (Throwable ignored) {
      return 0;
    }
  }

  private static int fileOpenThrowableStatus(Throwable t) {
    if (t instanceof FileNotFoundException) {
      String message = t.getMessage();
      if (message != null
          && (message.indexOf("EACCES") >= 0 || message.indexOf("Permission denied") >= 0)) {
        return -android.system.OsConstants.EACCES;
      }
    }
    return Integer.MIN_VALUE;
  }

  private static Object createAllowedFileOpenResult(Object original, FuseFileOpenRequest request) {
    try {
      Class<?> resultClass =
          original != null ? original.getClass() : request.method.getReturnType();
      Constructor<?> ctor =
          resultClass.getDeclaredConstructor(
              Integer.TYPE, Integer.TYPE,
              Integer.TYPE, long[].class);
      ctor.setAccessible(true);
      return ctor.newInstance(
          Integer.valueOf(0), Integer.valueOf(request.callerUid), Integer.valueOf(0), new long[0]);
    } catch (Throwable t) {
      logWarn(
          "fuse file open allow result failed path=" + (request == null ? "" : request.path), t);
      return null;
    }
  }

  private static void logFuseReadOnlyDeny(FuseReadOnlyRequest request) {
    logReadOnlyDeny("fuse", request);
  }

  private static void logProviderOpenReadOnlyDeny(FuseReadOnlyRequest request) {
    logReadOnlyDeny("provider_open", request);
  }

  private static void logFuseFileOpenAllow(FuseFileOpenRequest request, int originalStatus) {
    if (request == null) return;
    if (!shouldLog()) return;
    if (FUSE_FILE_OPEN_ALLOW_LOG_COUNT >= 96) return;
    FUSE_FILE_OPEN_ALLOW_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java fuse file open allow uid="
              + request.callerUid
              + " status="
              + originalStatus
              + " path="
              + request.path
              + " io="
              + request.ioPath
              + " n="
              + FUSE_FILE_OPEN_ALLOW_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logFuseFileOpenMode(int mode, boolean write) {
    if (!shouldLog()) return;
    if (FUSE_FILE_OPEN_MODE_LOG_COUNT >= 64) return;
    FUSE_FILE_OPEN_MODE_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java fuse file open mode=0x"
              + Integer.toHexString(mode)
              + " write="
              + write
              + " n="
              + FUSE_FILE_OPEN_MODE_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logFuseRedirect(FusePathPatch patch, Object result) {
    if (patch == null || !shouldLog()) return;
    if (FUSE_REDIRECT_LOG_COUNT >= 96) return;
    FUSE_REDIRECT_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java fuse redirect op="
              + patch.opName
              + " kind="
              + patch.kind
              + " uid="
              + patch.callerUid
              + " arg="
              + patch.argIndex
              + " from="
              + patch.fromPath
              + " to="
              + patch.toPath
              + " result="
              + String.valueOf(result)
              + " n="
              + FUSE_REDIRECT_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logReadOnlyDeny(String source, FuseReadOnlyRequest request) {
    if (request == null) return;
    if (!shouldLog()) return;
    if (FUSE_READ_ONLY_LOG_COUNT >= 96) return;
    FUSE_READ_ONLY_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java "
              + source
              + " readonly deny op="
              + request.opName
              + " filter="
              + request.opFilter
              + " uid="
              + request.callerUid
              + " path="
              + request.path
              + " from="
              + request.fromPath
              + " n="
              + FUSE_READ_ONLY_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static FuseReadOnlyRequest parseProviderOpenReadOnlyRequest(
      Hooker hooker, Object[] rawArgs, Object[] actualArgs, int callerUid) {
    try {
      if (hooker == null || !(hooker.target instanceof Method)) return null;
      Method method = (Method) hooker.target;
      if (!isProviderOpenMethodName(method.getName())) return null;
      OpenRequest request = parseOpenRequest(method.getName(), actualArgs);
      if (request == null || !isWriteMode(request.mode)) return null;
      String uriText = String.valueOf(request.uri);
      if (!uriText.startsWith("content://media/")) return null;

      String path = null;
      PendingDirectMediaWrite pending = peekPendingDirectMediaWrite(request.uri);
      if (pending != null && pending.callerUid == callerUid) path = pending.path;
      if (path == null || path.length() == 0) {
        android.content.ContentProvider receiver = providerReceiver(rawArgs);
        if (receiver != null) path = queryDataPath(receiver, request.uri);
      }
      return buildProviderOpenReadOnlyRequest(method.getName(), request, path, callerUid);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static FuseReadOnlyRequest buildProviderOpenReadOnlyRequest(
      String methodName, OpenRequest request, String path, int callerUid) {
    if (request == null || path == null || path.length() == 0) return null;
    String mappedPath = null;
    try {
      mappedPath = resolveOpenPath(path, callerUid);
    } catch (Throwable ignored) {
    }
    if (mappedPath == null || mappedPath.length() == 0 || mappedPath.equals(path)) {
      mappedPath = "";
    }
    return new FuseReadOnlyRequest(
        FUSE_KIND_OPEN,
        methodName,
        openOperationFilterForMode(request.mode),
        path,
        mappedPath,
        callerUid,
        openFlagsForMode(request.mode));
  }

  private static boolean recordReadOnlyProviderOpenIfNeeded(FuseReadOnlyRequest request) {
    return request != null
        && recordReadOnlyFuseOperation(
            request.kind,
            request.opName,
            request.opFilter,
            request.path,
            request.fromPath,
            request.callerUid,
            request.flags);
  }

  private static String openOperationFilterForMode(String mode) {
    return hasCreateIntentMode(mode) ? "open:create" : "open:write";
  }

  private static boolean hasCreateIntentMode(String mode) {
    if (mode == null) return false;
    String lower = mode.toLowerCase(Locale.ROOT);
    return lower.indexOf('w') >= 0 || lower.indexOf('a') >= 0 || lower.indexOf('t') >= 0;
  }

  private static int openFlagsForMode(String mode) {
    if (mode == null) return -1;
    String lower = mode.toLowerCase(Locale.ROOT);
    int flags = 0;
    boolean readable = lower.indexOf('r') >= 0;
    boolean writable =
        lower.indexOf('w') >= 0 || lower.indexOf('a') >= 0 || lower.indexOf('t') >= 0;
    if (writable) {
      flags |= readable ? android.system.OsConstants.O_RDWR : android.system.OsConstants.O_WRONLY;
      flags |= android.system.OsConstants.O_CREAT;
      if (lower.indexOf('a') >= 0) flags |= android.system.OsConstants.O_APPEND;
      if (lower.indexOf('t') >= 0 || "w".equals(lower)) flags |= android.system.OsConstants.O_TRUNC;
      return flags;
    }
    if (readable) return android.system.OsConstants.O_RDONLY;
    return -1;
  }

  private static FileNotFoundException readOnlyOpenException(String path) {
    return new FileNotFoundException(
        (path == null || path.length() == 0 ? "media file" : path) + ": Read-only file system");
  }

  private static final class FuseReadOnlyRequest {
    final int kind;
    final String opName;
    final String opFilter;
    final String path;
    final String fromPath;
    final int callerUid;
    final int flags;

    FuseReadOnlyRequest(
        int kind,
        String opName,
        String opFilter,
        String path,
        String fromPath,
        int callerUid,
        int flags) {
      this.kind = kind;
      this.opName = opName == null ? "" : opName;
      this.opFilter = opFilter == null ? "" : opFilter;
      this.path = path == null ? "" : path;
      this.fromPath = fromPath == null ? "" : fromPath;
      this.callerUid = callerUid;
      this.flags = flags;
    }
  }

  private static final class FuseFileOpenRequest {
    final Method method;
    final String path;
    final String ioPath;
    final int callerUid;
    final int callerTid;
    final boolean forWrite;

    FuseFileOpenRequest(
        Method method, String path, String ioPath, int callerUid, int callerTid, boolean forWrite) {
      this.method = method;
      this.path = path == null ? "" : path;
      this.ioPath = ioPath == null ? "" : ioPath;
      this.callerUid = callerUid;
      this.callerTid = callerTid;
      this.forWrite = forWrite;
    }
  }

  private static final class FusePathPatch {
    final String opName;
    final int kind;
    final int callerUid;
    final int argIndex;
    final String fromPath;
    final String toPath;

    FusePathPatch(
        String opName, int kind, int callerUid, int argIndex, String fromPath, String toPath) {
      this.opName = opName == null ? "" : opName;
      this.kind = kind;
      this.callerUid = callerUid;
      this.argIndex = argIndex;
      this.fromPath = fromPath == null ? "" : fromPath;
      this.toPath = toPath == null ? "" : toPath;
    }
  }

  private Object tryOpenMappedMediaFile(Object[] rawArgs, int callerUid, int callerPid)
      throws Throwable {
    String path = null;
    String mappedPath = null;
    OpenRequest request = null;
    Method method = null;
    android.content.ContentProvider receiver = null;
    try {
      if (!(target instanceof Method)) return null;
      method = (Method) target;
      if (!isProviderOpenMethodName(method.getName())) return null;
      receiver = providerReceiver(rawArgs);
      Object[] args = unwrapArgs(rawArgs);
      request = parseOpenRequest(method.getName(), args);
      if (request == null) return null;
      if (!String.valueOf(request.uri).startsWith("content://media/")) return null;
      if (!isSingleItemMediaUri(request.uri)) {
        logOpenDelegate("collection_uri_passthrough", String.valueOf(request.uri), "");
        return null;
      }
      if ("openTypedAssetFile".equals(method.getName()) && !isRawTypedOpen(args)) return null;
      path = queryDataPath(receiver, request.uri);
      if (path == null || path.length() == 0) {
        logOpenDelegate("mapped_query_miss", String.valueOf(request.uri), "");
        return null;
      }
      mappedPath = path == null ? null : resolveOpenPath(path, callerUid);
      if (mappedPath == null || mappedPath.length() == 0 || mappedPath.equals(path)) {
        logOpenDelegate("mapped_resolve_miss", path, mappedPath == null ? "" : mappedPath);
        return null;
      }
      rememberProviderOpenPath(mappedPath, callerUid, callerPid, packageNameForUid(callerUid));
      if (!isWriteMode(request.mode) && shouldDenyMissingMappedRead(mappedPath)) {
        logOpenDelegate("mapped_read_missing_denied", path, mappedPath);
        throw new FileNotFoundException(mappedPath);
      }
    } catch (FileNotFoundException denied) {
      throw denied;
    } catch (Throwable ignored) {
      // 过去这里完全静默：任何异常都让本次 open 退回 MediaProvider 自己的路径，而文件已经
      // 被重定向进沙箱时，那条路径必然 ENOENT——调用方只看到 `createMedia returned null`，
      // 失败原因（归因/查询/解析哪一步炸的）无从得知。真机排查（2026-11-09）就卡在这一层。
      // 与 logOpenBackupFailure 同口径：失败路径量小，且不受 verbose 门禁约束。
      logMappedOpenPrepFailure(callerUid, ignored);
      return null;
    }

    return openMappedFile(method, new File(mappedPath), request.mode);
  }

  private static boolean callerOwnsMediaRow(
      android.content.ContentProvider provider, android.net.Uri uri) {
    if (provider == null) return false;
    String caller = provider.getCallingPackage();
    if (caller == null || caller.isEmpty()) return false;
    try (Cursor cursor =
        provider.query(
            uri, new String[] {MediaStore.MediaColumns.OWNER_PACKAGE_NAME}, null, null, null)) {
      return cursor != null
          && cursor.moveToFirst()
          && caller.equals(cursor.getString(0))
          && !cursor.moveToNext();
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  private static Object openMappedFile(Method method, File file, String openMode)
      throws FileNotFoundException {
    int mode = ParcelFileDescriptor.parseMode(openMode);
    File parent = file.getParentFile();
    if ((mode & ParcelFileDescriptor.MODE_CREATE) != 0 && parent != null) parent.mkdirs();
    ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file, mode);
    try {
      return wrapOpenResult(method, pfd);
    } catch (Throwable failure) {
      closeQuietly(pfd);
      throw failure;
    }
  }

  private static boolean isRawTypedOpen(Object[] args) {
    if (args.length < 2 || !"*/*".equals(args[1])) return false;
    // 限定 MIME、额外参数及可取消请求均由 Provider 保留原有协商语义。
    for (int i = 2; i < args.length; i++) {
      if (args[i] instanceof android.os.Bundle && ((android.os.Bundle) args[i]).isEmpty()) continue;
      if (args[i] != null) return false;
    }
    return true;
  }

  private static OpenRequest parseOpenRequest(String methodName, Object[] args) {
    if (args == null || args.length == 0 || !(args[0] instanceof android.net.Uri)) return null;
    android.net.Uri uri = (android.net.Uri) args[0];
    if ("openTypedAssetFile".equals(methodName)) return new OpenRequest(uri, "r");
    if (args.length < 2 || !(args[1] instanceof String)) return null;
    return new OpenRequest(uri, (String) args[1]);
  }

  /**
   * Issue #26：MediaProvider.getOriginalMediaFormatFileDescriptor() 把应用传入的 file_descriptor 连同集合 URI
   * 交给 openTypedAssetFile。文件已经是原图、无法识别挂载等情况可能被包装成同一异常。 用异常、方法和集合 URI 筛选请求，再检查捕获的 fd，不能仅凭异常认定需要返回副本。
   */
  private static boolean mayFallbackOriginalFileDescriptor(
      Method method, Object[] args, Throwable failure) {
    if (!(failure instanceof FileNotFoundException)) return false;
    String message = failure.getMessage();
    return message != null
        && message.contains("Failed to fetch original file descriptor")
        && isOriginalFileDescriptorRequest(method, args);
  }

  /** 复制入口阶段已捕获的原始 fd，并包装成 MediaProvider openTypedAssetFile 的返回类型。 */
  private static Object fallbackOriginalFileDescriptor(
      Method method, Object[] args, Throwable failure, SourceFdCapture captured) {
    String message = failure == null ? null : failure.getMessage();
    logOpenFallbackGuard("enter", method, args, failure, message);
    if (!(failure instanceof FileNotFoundException)) {
      logOpenFallbackGuard("reject_failure_type", method, args, failure, message);
      return null;
    }
    if (message == null || !message.contains("Failed to fetch original file descriptor")) {
      logOpenFallbackGuard("reject_message", method, args, failure, message);
      return null;
    }
    if (!isOriginalFileDescriptorRequest(method, args)) {
      logOpenFallbackGuard("reject_request", method, args, failure, message);
      return null;
    }
    if (captured == null || captured.pfd == null) {
      logOpenFallbackGuard("reject_captured_fd", method, args, failure, message);
      return null;
    }
    // 平台 ExifInterface 将非空转换结果视为不可原地写回。只对只读原图补偿，
    // 可写或模式未知时保留系统异常，让调用方继续使用原来的可写 fd。
    if (!isReadOnlyMediaSource(captured.pfd)) {
      logOpenFallbackGuard("reject_source_mode", method, args, failure, message);
      return null;
    }
    ParcelFileDescriptor duplicate = dupOriginalFileDescriptor(captured.pfd);
    if (duplicate == null) {
      logOpenFallbackGuard("reject_dup", method, args, failure, message);
      return null;
    }
    return wrapOpenResult(duplicate);
  }

  private static boolean isReadOnlyMediaSource(ParcelFileDescriptor source) {
    // Android SDK 未公开 Linux O_PATH。仅路径句柄的访问位也是零，但不能读数据。
    final int oPath = 0x200000;
    try {
      int flags =
          android.system.Os.fcntlInt(
              source.getFileDescriptor(), android.system.OsConstants.F_GETFL, 0);
      return (flags & (android.system.OsConstants.O_ACCMODE | oPath))
          == android.system.OsConstants.O_RDONLY;
    } catch (android.system.ErrnoException | RuntimeException ignored) {
      return false;
    }
  }

  private static boolean isOriginalFileDescriptorRequest(Method method, Object[] args) {
    if (!(method != null && "openTypedAssetFile".equals(method.getName()))) return false;
    if (args == null || args.length == 0 || !(args[0] instanceof android.net.Uri)) return false;
    android.net.Uri uri = (android.net.Uri) args[0];
    if (!ANDROID_CONTENT_SCHEME.equalsIgnoreCase(uri.getScheme())) return false;
    if (!"media".equals(uri.getAuthority())) return false;
    String path = uri.getPath();
    return path != null && path.endsWith("/file");
  }

  private static boolean hasOriginalFileDescriptorArgument(Object[] args) {
    return originalFileDescriptorArgument(args) != null;
  }

  private static ParcelFileDescriptor originalFileDescriptorArgument(Object[] args) {
    if (args == null) return null;
    for (Object arg : args) {
      if (!(arg instanceof android.os.Bundle)) continue;
      android.os.Bundle bundle = (android.os.Bundle) arg;
      if (!bundle.containsKey(FILE_DESCRIPTOR_BUNDLE_KEY)) continue;
      Object value = bundle.getParcelable(FILE_DESCRIPTOR_BUNDLE_KEY);
      if (value instanceof ParcelFileDescriptor) return (ParcelFileDescriptor) value;
    }
    return null;
  }

  private static ParcelFileDescriptor dupOriginalFileDescriptor(ParcelFileDescriptor pfd) {
    if (pfd == null) return null;
    try {
      return ParcelFileDescriptor.dup(pfd.getFileDescriptor());
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void logOpenFallback(String reason, int callerUid, Throwable failure) {
    if (!shouldLog()) return;
    logInfo(
        "java open fallback reason="
            + reason
            + " caller_uid="
            + callerUid
            + " kind="
            + describeFailure(failure));
  }

  private static void logOpenFallbackGuard(
      String guard, Method method, Object[] args, Throwable failure, String message) {
    if (!shouldLog()) return;
    String methodName = method == null ? "null" : method.getName();
    String uri = args != null && args.length > 0 ? String.valueOf(args[0]) : "null";
    boolean hasFd = hasOriginalFileDescriptorArgument(args);
    logInfo(
        "java open fallback guard="
            + guard
            + " method="
            + methodName
            + " uri="
            + uri
            + " has_fd="
            + hasFd
            + " failure="
            + (failure == null ? "null" : failure.getClass().getName())
            + " message="
            + message);
  }

  private static Object wrapOpenResult(Method method, ParcelFileDescriptor pfd) {
    if (AssetFileDescriptor.class.isAssignableFrom(method.getReturnType())) {
      return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }
    return pfd;
  }

  private static Object wrapOpenResult(ParcelFileDescriptor pfd) {
    return new AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
  }

  private static final class OpenRequest {
    final android.net.Uri uri;
    final String mode;

    OpenRequest(android.net.Uri uri, String mode) {
      this.uri = uri;
      this.mode = mode == null || mode.length() == 0 ? "r" : mode;
    }
  }

  private static boolean isWriteMode(String mode) {
    return mode != null
        && (mode.indexOf('w') >= 0 || mode.indexOf('a') >= 0 || mode.indexOf('t') >= 0);
  }

  private static boolean shouldDenyMissingMappedRead(String path) {
    return !pathExistsBySyscall(path);
  }

  private static boolean pathExistsBySyscall(String path) {
    if (path == null || path.length() == 0) return false;
    try {
      return storagePathExistsBySyscall(path);
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean isSrxSandboxFallbackPath(String path, int callerUid) {
    if (path == null || path.length() == 0) return false;
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return false;
    String value = path.startsWith("file://") ? path.substring("file://".length()) : path;
    String dataPrefix = "/data/media/" + userId + "/Android/data/";
    String storagePrefix = "/storage/emulated/" + userId + "/Android/data/";
    return isSrxSandboxFallbackPathWithPrefix(value, dataPrefix)
        || isSrxSandboxFallbackPathWithPrefix(value, storagePrefix);
  }

  private static boolean isSrxSandboxFallbackPathWithPrefix(String path, String prefix) {
    if (!path.startsWith(prefix)) return false;
    int packageEnd = path.indexOf('/', prefix.length());
    if (packageEnd < 0) return false;
    String rest = path.substring(packageEnd + 1);
    return "sdcard".equals(rest) || rest.startsWith("sdcard/");
  }

  private static String queryDataPath(
      android.content.ContentProvider provider, android.net.Uri uri) {
    return queryDataPath(provider, uri, false);
  }

  private static String queryDataPath(
      android.content.ContentProvider provider, android.net.Uri uri, boolean requireSingleRow) {
    Cursor cursor = null;
    try {
      if (provider != null) {
        cursor = provider.query(uri, new String[] {"_data"}, null, null, null);
      } else {
        Object app = activityThreadApplication(currentActivityThread());
        if (app instanceof android.content.Context) {
          cursor =
              ((android.content.Context) app)
                  .getContentResolver()
                  .query(uri, new String[] {"_data"}, null, null, null);
        } else {
          logMediaDataQueryMiss(uri, "no_context");
          return null;
        }
      }
      if (cursor == null) {
        logMediaDataQueryMiss(uri, "cursor_null");
        return null;
      }
      if (!cursor.moveToFirst()) {
        logMediaDataQueryMiss(uri, "no_row");
        return null;
      }
      String value = cursor.getString(0);
      if (requireSingleRow && cursor.moveToNext()) return null;
      if (value == null || value.length() == 0) {
        // 行存在但 _data 为空：调用方拿不到 fd，而原始 open 也会因为同一个原因失败。
        // 这条与 no_row 必须分开，否则无法区分「没有这条记录」与「有记录但没有物理路径」。
        logMediaDataQueryMiss(uri, "data_null");
        return null;
      }
      return value;
    } catch (Throwable failure) {
      logMediaDataQueryMiss(uri, describeFailure(failure));
      return null;
    } finally {
      if (cursor != null) {
        try {
          cursor.close();
        } catch (Throwable ignored) {
        }
      }
    }
  }

  /** 记录查询 `_data` 失败的原因，供定位「拿不到 fd / 回读不到行」类问题。 */
  private static void logMediaDataQueryMiss(android.net.Uri uri, String reason) {
    if (!shouldLog()) return;
    try {
      android.util.Log.i("SRX", "java media data query miss uri=" + uri + " reason=" + reason);
    } catch (Throwable ignored) {
    }
  }

  /** 把异常压成一行可检索的文本：类名加消息。 */
  private static String describeFailure(Throwable failure) {
    if (failure == null) return "unknown";
    String message = failure.getMessage();
    String name = failure.getClass().getName();
    return (message == null || message.length() == 0) ? name : name + ": " + message;
  }

  private static void recordProviderOpenPath(
      Hooker hooker, Object[] rawArgs, Object[] actualArgs, int callerUid, int callerPid) {
    try {
      if (!(hooker != null && hooker.target instanceof Method)) return;
      Method method = (Method) hooker.target;
      if (!isProviderOpenMethodName(method.getName())) return;
      OpenRequest request = parseOpenRequest(method.getName(), actualArgs);
      if (request == null) return;
      String uriText = String.valueOf(request.uri);
      if (!uriText.startsWith("content://media/")) return;
      android.content.ContentProvider receiver = providerReceiver(rawArgs);
      if (receiver == null) return;
      String path =
          queryDataPath(
              receiver,
              request.uri,
              !isWriteMode(request.mode) && !isSingleItemMediaUri(request.uri));
      rememberProviderOpenPath(path, callerUid, callerPid, packageNameForUid(callerUid));
      String mappedPath = null;
      try {
        mappedPath = path == null ? null : resolveOpenPath(path, callerUid);
      } catch (Throwable ignored) {
      }
      if (mappedPath != null && mappedPath.length() > 0 && !mappedPath.equals(path)) {
        rememberProviderOpenPath(mappedPath, callerUid, callerPid, packageNameForUid(callerUid));
      }
    } catch (Throwable ignored) {
    }
  }

  private static void recordProviderOpenSuccess(
      Hooker hooker, Object[] rawArgs, Object[] actualArgs, Object result, int callerUid) {
    try {
      if (!(hooker != null && hooker.target instanceof Method)) return;
      Method method = (Method) hooker.target;
      if (!isProviderOpenMethodName(method.getName())) return;
      OpenRequest request = parseOpenRequest(method.getName(), actualArgs);
      if (request == null || !isWriteMode(request.mode)) return;
      String uriText = String.valueOf(request.uri);
      if (!uriText.startsWith("content://media/")) return;
      android.content.ContentProvider receiver = providerReceiver(rawArgs);
      if (receiver == null) return;
      String path = queryDataPath(receiver, request.uri);
      if (path == null || path.length() == 0) return;
      int resultFd = providerOpenResultFd(result);
      recordProviderOpenSuccess(
          path,
          callerUid,
          packageNameForUid(callerUid),
          hasCreateIntentMode(request.mode) ? "provider_open:create" : "provider_open:write",
          Math.max(resultFd, 0));
    } catch (Throwable ignored) {
    }
  }

  private static int providerOpenResultFd(Object result) {
    try {
      if (result instanceof ParcelFileDescriptor) {
        return ((ParcelFileDescriptor) result).getFd();
      }
      if (result instanceof AssetFileDescriptor) {
        ParcelFileDescriptor pfd = ((AssetFileDescriptor) result).getParcelFileDescriptor();
        return pfd == null ? -1 : pfd.getFd();
      }
    } catch (Throwable ignored) {
    }
    return -1;
  }

  private static void rememberProviderOpenPath(String path, int callerUid) {
    rememberProviderOpenPath(path, callerUid, -1, packageNameForUid(callerUid));
  }

  /**
   * 将 MediaProvider 即将尝试创建的目录原路径登记为监视归因 hint。
   *
   * <p>这里登记的是 mkdir/mkdirs/native mkdir 回调当前看到的完整路径，不代表目录已经创建成功；实际结果由 native/FUSE
   * 请求路径记录。路径不是从子目录向父目录倒推，因此同一父目录存在多个应用子目录时不会串归属。
   *
   * <p>系统 uid（如 platform 1000 的 com.xiaomi.mirror）的调用方包名无法凭 uid 解析（共享组 成员过多），callerUid 区间门槛不再前置拦截，把
   * binder caller pid 一并交给 native 侧按 进程身份归因；应用 uid 的行为保持原语义。
   */
  private static void recordProviderDirectoryPath(String path, int callerUid, int callerPid) {
    if (path == null || path.length() == 0 || callerUid < 0) return;
    try {
      CallerIdentity identity = currentCallerIdentity();
      recordProviderDirectoryPath(
          path,
          callerUid,
          identity != null && identity.uid == callerUid ? identity.pid : callerPid,
          packageNameForPath(path, callerUid));
    } catch (Throwable ignored) {
    }
  }

  private static void rememberProviderOpenPath(
      String path, int callerUid, int callerPid, String callerPackage) {
    if (path == null || path.length() == 0 || callerUid < 0) return;
    try {
      recordProviderOpenPath(path, callerUid, callerPid, callerPackage);
    } catch (Throwable ignored) {
    }
  }

  private static void rememberMediaStoreMutationPathHint(
      String path, ContentValues values, int callerUid) {
    String hintPath = mediaStoreMutationHintPath(path, values, callerUid);
    if (hintPath == null || hintPath.length() == 0) return;
    rememberProviderOpenPath(hintPath, callerUid, -1, packageNameForUid(callerUid));
    // MediaProvider 可能异步创建相对路径目录，登记直接父目录以延续原始调用方归因。
    int userId = userIdFromUid(callerUid);
    String storageRoot = "/storage/emulated/" + userId;
    String publicHintPath = hintPath;
    String dataPrefix = "/data/media/" + userId + "/";
    if (hintPath.startsWith(dataPrefix)) {
      publicHintPath = storageRoot + "/" + hintPath.substring(dataPrefix.length());
    }
    String storagePrefix = storageRoot + "/";
    if (publicHintPath.startsWith(storagePrefix)) {
      int slash = publicHintPath.lastIndexOf('/');
      if (slash > storageRoot.length()) {
        String parent = publicHintPath.substring(0, slash);
        rememberProviderOpenPath(parent, callerUid);
        rememberMediaDirectoryCaller(parent, callerUid);
      }
    }
  }

  private static void rememberMediaDirectoryCaller(String path, int callerUid) {
    if (path == null || path.length() == 0) return;
    CallerIdentity current = currentCallerIdentity();
    CallerIdentity identity =
        current != null && current.uid == callerUid && current.restorable
            ? new CallerIdentity(current.uid, current.pid, current.snapshot)
            : null;
    path = mediaDirectoryCallerPath(path);
    long now = android.os.SystemClock.elapsedRealtime();
    synchronized (RECENT_MEDIA_DIRECTORY_CALLERS) {
      Iterator<String> stale = RECENT_MEDIA_DIRECTORY_CALLERS.keySet().iterator();
      while (stale.hasNext()) {
        DirectoryCallerHint hint = RECENT_MEDIA_DIRECTORY_CALLERS.get(stale.next());
        if (hint == null || now - hint.elapsedMs > RECENT_MEDIA_DIRECTORY_CALLER_TTL_MS) {
          stale.remove();
        }
      }
      DirectoryCallerHint previous = RECENT_MEDIA_DIRECTORY_CALLERS.get(path);
      if (previous != null
          && (previous.identity == null
              || identity == null
              || !previous.identity.snapshot.equals(identity.snapshot))) {
        RECENT_MEDIA_DIRECTORY_CALLERS.put(path, new DirectoryCallerHint(null, now));
        return;
      }
      // 容量压力不能清除尚未过期的冲突；新路径缺少缓存时保持未解析。
      if (previous == null
          && RECENT_MEDIA_DIRECTORY_CALLERS.size() >= RECENT_MEDIA_DIRECTORY_CALLER_LIMIT) return;
      RECENT_MEDIA_DIRECTORY_CALLERS.put(path, new DirectoryCallerHint(identity, now));
    }
  }

  private static DirectoryCallerHint recentMediaDirectoryCaller(String path) {
    if (path == null || path.length() == 0) return null;
    path = mediaDirectoryCallerPath(path);
    long now = android.os.SystemClock.elapsedRealtime();
    synchronized (RECENT_MEDIA_DIRECTORY_CALLERS) {
      DirectoryCallerHint hint = RECENT_MEDIA_DIRECTORY_CALLERS.get(path);
      if (hint == null) return null;
      if (now - hint.elapsedMs > RECENT_MEDIA_DIRECTORY_CALLER_TTL_MS) {
        RECENT_MEDIA_DIRECTORY_CALLERS.remove(path);
        return null;
      }
      return hint.identity == null ? null : hint;
    }
  }

  private static int mediaDirectoryCallerUid() {
    CallerIdentity identity = currentCallerIdentity();
    if (identity != null) return identity.uid;
    Integer scopedUid = MEDIA_PROVIDER_CALLER_UID.get();
    return scopedUid == null ? -1 : scopedUid.intValue();
  }

  private static String mediaDirectoryCallerPath(String path) {
    String prefix = "/data/media/";
    return path.startsWith(prefix) ? "/storage/emulated/" + path.substring(prefix.length()) : path;
  }

  private static boolean enterDirectoryCallerScope(String path) {
    if (currentCallerIdentity() != null) return false;
    int uid = android.os.Binder.getCallingUid();
    int pid = android.os.Binder.getCallingPid();
    if (uid == android.os.Process.myUid() && pid == android.os.Process.myPid()) {
      DirectoryCallerHint hint = recentMediaDirectoryCaller(path);
      if (hint != null) {
        CallerIdentity identity = hint.identity;
        enterCallerScope(identity.uid, identity.pid, identity.packageName, identity.snapshot);
        return true;
      }
    }
    enterCallerScope(uid, pid);
    return true;
  }

  private static String packageNameForPath(String path, int uid) {
    CallerIdentity identity = currentCallerIdentity();
    if (identity != null && identity.uid == uid) return identity.packageName;
    return packageNameForUid(uid);
  }

  private static String mediaStoreMutationHintPath(
      String path, ContentValues values, int callerUid) {
    if (path == null || path.length() == 0 || callerUid < ANDROID_APP_UID_START) return null;
    String value = path.trim();
    if (value.startsWith("file://")) value = value.substring("file://".length());
    if (value.startsWith("/storage/emulated/") || value.startsWith("/data/media/")) return value;
    String relative = normalizeRelativePathValue(value);
    if (relative.length() == 0 || hasUnsafeRelativePathSegment(relative)) return null;
    int slash = relative.indexOf('/');
    String root = slash >= 0 ? relative.substring(0, slash) : relative;
    if (!isPublicMediaRoot(root)) return null;
    if (slash < 0 && values != null) {
      String displayName = firstString(values, "_display_name", "display_name");
      if (displayName != null && displayName.length() > 0) relative = relative + "/" + displayName;
    }
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    return "/storage/emulated/" + userId + "/" + relative;
  }

  private static String packageNameForUid(int uid) {
    java.util.ArrayDeque<CallerIdentity> stack = CALLER_IDENTITIES.get();
    if (stack != null && !stack.isEmpty() && stack.peek().uid == uid) {
      return stack.peek().packageName;
    }
    if (uid < 0) return "";
    try {
      Object thread = currentActivityThread();
      if (thread == null) return "";
      Object app = activityThreadApplication(thread);
      if (app == null) return "";
      if (!(app instanceof android.content.Context)) return "";
      android.content.pm.PackageManager pm = ((android.content.Context) app).getPackageManager();
      if (pm == null) return "";
      String[] packages = pm.getPackagesForUid(uid);
      if (packages != null && packages.length == 1 && packages[0] != null) {
        return packages[0].trim();
      }
      // 共享 uid 组内有多个成员时无法凭 uid 区分发起进程；返回空串交给
      // native 侧归因链（下载行数据反查、路径提示）确定真实发起者。按
      // 顺序硬取组内某个成员会把引擎代写误归给无辜包（2026-10-24 真机：
      // android.media 组的下载代写被误归 soundpicker 并污染路径台账）。
      return "";
    } catch (Throwable ignored) {
      return "";
    }
  }

  private static Object activityThreadApplication(Object activityThread) {
    if (activityThread == null) return null;
    try {
      Method method = activityThread.getClass().getDeclaredMethod("getApplication");
      method.setAccessible(true);
      return method.invoke(activityThread);
    } catch (Throwable ignored) {
      return fieldValue(activityThread, "mInitialApplication");
    }
  }

  private static MutationPatchResult patchMediaStoreValues(
      Object[] rawArgs, Object[] actualArgs, int callerUid, String mutationMethod)
      throws FileNotFoundException {
    if (actualArgs == null || actualArgs.length == 0) return new MutationPatchResult(false, false);
    boolean patchedAny = false;
    boolean directWriteRequested = false;
    int uriIndex = findMutationUriIndex(actualArgs);
    android.net.Uri mutationUri = uriIndex >= 0 ? (android.net.Uri) actualArgs[uriIndex] : null;
    String requestedCollection = null;
    boolean insertLike = isInsertLikeMutation(mutationMethod);
    for (int i = 0; i < actualArgs.length; i++) {
      Object arg = actualArgs[i];
      if (arg instanceof ContentValues) {
        ContentValuesPatch patch =
            patchContentValues((ContentValues) arg, callerUid, mutationUri, insertLike);
        requestedCollection =
            mergeRequestedMediaCollection(requestedCollection, patch.mediaCollection);
        directWriteRequested |= patch.directWriteRequested;
        if (patch.values != arg) {
          replaceActualArg(rawArgs, actualArgs, i, patch.values);
          patchedAny = true;
        }
      } else if (arg instanceof ContentValues[]) {
        ContentValues[] values = (ContentValues[]) arg;
        ContentValues[] patchedValues = null;
        for (int j = 0; j < values.length; j++) {
          ContentValuesPatch patch =
              patchContentValues(values[j], callerUid, mutationUri, insertLike);
          requestedCollection =
              mergeRequestedMediaCollection(requestedCollection, patch.mediaCollection);
          directWriteRequested |= patch.directWriteRequested;
          if (patch.values != values[j]) {
            if (patchedValues == null) patchedValues = values.clone();
            patchedValues[j] = patch.values;
          }
        }
        if (patchedValues != null) {
          replaceActualArg(rawArgs, actualArgs, i, patchedValues);
          patchedAny = true;
        }
      }
    }
    if (insertLike
        && uriIndex >= 0
        && requestedCollection != null
        && requestedCollection.length() > 0) {
      android.net.Uri patchedUri = rewriteMutationCollectionUri(mutationUri, requestedCollection);
      if (patchedUri != null && !patchedUri.equals(mutationUri)) {
        replaceActualArg(rawArgs, actualArgs, uriIndex, patchedUri);
        patchedAny = true;
      }
    }
    return new MutationPatchResult(patchedAny, directWriteRequested);
  }

  private static ContentValuesPatch patchContentValues(
      ContentValues values, int callerUid, android.net.Uri mutationUri, boolean insertLike)
      throws FileNotFoundException {
    if (values == null || values.size() == 0) return new ContentValuesPatch(values, null, false);

    ContentValues patched = null;
    String requestedCollection = null;
    boolean directWriteRequested = false;
    String dataKey =
        values.containsKey("_data") ? "_data" : values.containsKey("data") ? "data" : null;
    if (insertLike && mutationUri != null && "media".equals(mutationUri.getAuthority())) {
      String explicitPath = dataKey == null ? null : values.getAsString(dataKey);
      String relative = values.getAsString("relative_path");
      if (relative == null) relative = relativePathFromDirectoryColumns(values);
      String logical =
          buildMediaStoreProbePath(
              relative, firstString(values, "_display_name", "display_name"), callerUid);
      if ((explicitPath != null || logical != null)
          && recordReadOnlyFuseOperation(
              FUSE_KIND_MKNOD,
              "providerInsert",
              "open:create",
              logical != null ? logical : explicitPath,
              explicitPath != null && !explicitPath.equals(logical) ? explicitPath : "",
              callerUid,
              -1)) {
        throw readOnlyOpenException(logical != null ? logical : explicitPath);
      }
    }
    if (dataKey != null) {
      String originalPath = values.getAsString(dataKey);
      rememberMediaStoreMutationPathHint(originalPath, values, callerUid);
      DownloadMediaPathPatch mediaPatch =
          insertLike
              ? rewriteDownloadPlaceholderPath(
                  originalPath, values,
                  callerUid, mutationUri)
              : null;
      if (mediaPatch != null) {
        patched = copyIfNeeded(patched, values);
        patched.put(dataKey, mediaPatch.mappedPath);
        patched.put("relative_path", mediaPatch.relativePath);
        patchDirectoryColumns(patched, mediaPatch.relativePath);
        if (mediaPatch.mimeType != null) patched.put("mime_type", mediaPatch.mimeType);
        forceDirectMediaStoreWrite(patched);
        requestedCollection = mediaPatch.mediaCollection;
        directWriteRequested = true;
      } else {
        String mappedPath = rewriteStoragePathForValues(originalPath, callerUid);
        if (mappedPath != null && !mappedPath.equals(originalPath)) {
          patched = copyIfNeeded(patched, values);
          patched.put(dataKey, mappedPath);
          patchRelativePathFromDataIfMissing(patched, mappedPath, callerUid);
        }
      }
    }

    ContentValues relativeSource = patched != null ? patched : values;
    String relativePath = relativeSource.getAsString("relative_path");
    if (relativePath == null || relativePath.length() == 0)
      relativePath = relativePathFromDirectoryColumns(relativeSource);
    if (insertLike && relativePath != null && relativePath.length() > 0) {
      String displayName = firstString(relativeSource, "_display_name", "display_name");
      DownloadMediaPathPatch mediaPatch =
          rewriteDownloadPlaceholderRelative(
              relativePath, displayName, values, callerUid, mutationUri);
      if (mediaPatch != null) {
        patched = copyIfNeeded(patched, values);
        patched.put("relative_path", mediaPatch.relativePath);
        patchDirectoryColumns(patched, mediaPatch.relativePath);
        if (mediaPatch.mimeType != null) patched.put("mime_type", mediaPatch.mimeType);
        forceDirectMediaStoreWrite(patched);
        requestedCollection = mediaPatch.mediaCollection;
        directWriteRequested = true;
        relativeSource = patched;
        relativePath = relativeSource.getAsString("relative_path");
      }
    }
    if (insertLike
        && dataKey == null
        && !directWriteRequested
        && Integer.valueOf(1).equals(values.getAsInteger("is_pending"))) {
      String name = firstString(relativeSource, "_display_name", "display_name");
      String logicalPath = buildMediaStoreProbePath(relativePath, name, callerUid);
      if (logicalPath != null && mediaStoreValueLandsInSandbox(logicalPath, callerUid)) {
        rememberMediaStoreMutationPathHint(logicalPath, relativeSource, callerUid);
        return new ContentValuesPatch(relativeSource, requestedCollection, false);
      }
    }
    if (relativePath != null && relativePath.length() > 0) {
      String displayName = firstString(relativeSource, "_display_name", "display_name");
      String probePath = buildMediaStoreProbePath(relativePath, displayName, callerUid);
      rememberMediaStoreMutationPathHint(probePath, relativeSource, callerUid);
      String mappedPath = rewriteStoragePathForValues(probePath, callerUid);
      String mappedRelative = relativePathFromStoragePath(mappedPath, callerUid);
      if (mappedRelative != null
          && !normalizeRelativePathValue(mappedRelative)
              .equals(normalizeRelativePathValue(relativePath))) {
        patched = copyIfNeeded(patched, values);
        patched.put("relative_path", mappedRelative);
        patchDirectoryColumns(patched, mappedRelative);
      }
    }
    // insert 且未提供 _data 时补一个公共形态的 _data。MediaProvider 的 ensureFileColumns
    // 以 _data 是否为空分流：_data 非空才按该路径建父目录并跳过 relative_path 的落点校验，
    // 否则会走到 assertPrivatePathNotInValues，只要 relative_path 里出现
    // Android/data/<包名>/sdcard/ 就直接抛「Inserting private file: ... is not allowed」。
    // 因此 relative_path 必须保持公共值，沙箱落点交由 _data 直写通道完成；这里补 _data 是为了
    // 让 MediaProvider 采纳公共路径分支，真正的重定向仍由后续直写登记与 native 层执行。
    //
    // 只在写入确实要落进私有沙箱时才补：补 _data 会让 patchedAny 变真，下游
    // rememberRedirectedMediaTarget 据此把该 URI 登记成重定向目标。被 allowed_real_paths
    // 放行的路径本就不该重定向，登记之后随后的 open 找不到映射目标、以 mapped_resolve_miss
    // 失败，表现正是 Android 13 场景 16 的 createMedia returned null。不进沙箱就完全不碰
    // values，与补 _data 之前的行为保持一致。
    if (insertLike && dataKey == null) {
      String insertDisplayName = firstString(relativeSource, "_display_name", "display_name");
      String publicPath = buildMediaStoreProbePath(relativePath, insertDisplayName, callerUid);
      if (publicPath != null
          && publicPath.length() > 0
          && mediaStoreValueLandsInSandbox(publicPath, callerUid)) {
        patched = copyIfNeeded(patched, values);
        patched.put("_data", publicPath);
        String publicRelative = mediaStoreRelativePath(publicPath);
        if (publicRelative != null) {
          patched.put("relative_path", publicRelative);
          patchDirectoryColumns(patched, publicRelative);
        }
        rememberMediaStoreMutationPathHint(publicPath, patched, callerUid);
      }
    }
    if (!insertLike && mutationUri != null) {
      ContentValues sizePatched = patchPendingDirectMediaUpdate(patched, values, mutationUri);
      if (sizePatched != null) patched = sizePatched;
    }

    return new ContentValuesPatch(
        patched == null ? values : patched, requestedCollection, directWriteRequested);
  }

  /**
   * update(is_pending=0) 的 ContentValues 通常不带 _data；补回 insert 时登记的公共目标， 防止 MediaProvider 的
   * ensureFileColumns 再次校验原始 Android/data 私有路径。
   */
  private static String patchPendingMediaUpdatePath(Object[] rawArgs, Object[] actualArgs) {
    try {
      int uriIndex = findMutationUriIndex(actualArgs);
      if (uriIndex < 0) return "no_uri";
      String publicPath;
      synchronized (REDIRECTED_MEDIA_TARGETS) {
        publicPath = REDIRECTED_MEDIA_TARGETS.get(callerResourceKey(actualArgs[uriIndex]));
      }
      if (publicPath == null || publicPath.length() == 0) return "no_target";
      ContentValues original = findContentValues(actualArgs);
      if (original == null) return "no_values";
      if (!Integer.valueOf(0).equals(original.getAsInteger("is_pending"))) return "not_publish";
      ContentValues patched = new ContentValues(original);
      patched.put(MediaStore.MediaColumns.DATA, publicPath);
      String relativePath = mediaStoreRelativePath(publicPath);
      if (relativePath != null) patched.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
      int valuesIndex = -1;
      for (int i = 0; i < actualArgs.length; i++) {
        if (actualArgs[i] == original) {
          valuesIndex = i;
          break;
        }
      }
      if (valuesIndex >= 0) replaceActualArg(rawArgs, actualArgs, valuesIndex, patched);
      MEDIA_FILE_BUILD_CONTEXT.set(new MediaFileBuildContext(publicPath));
      logInfo("media pending update path patched to=" + publicPath);
      return "patched";
    } catch (Throwable error) {
      logWarn("media pending update patch failed", error);
      return "error";
    }
  }

  /**
   * 部分 Android 17 MediaProvider 会先提交 pending 更新，再用旧目录字段做一次末尾校验并抛出
   * IllegalArgumentException。只有数据库中的最终路径已与本次映射目标完全一致时，才把这次已完成的更新 恢复为成功，避免调用方收到与实际提交结果相反的错误。
   */
  private static Integer recoverCommittedRedirectedMediaUpdate(
      android.content.ContentProvider provider,
      Object[] actualArgs,
      int callerUid,
      String mutationMethod,
      Throwable error) {
    if (!"update".equals(mutationMethod) || !isPrivateFileValidationFailure(error)) return null;
    int uriIndex = findMutationUriIndex(actualArgs);
    if (uriIndex < 0 || !(actualArgs[uriIndex] instanceof android.net.Uri)) return null;
    android.net.Uri uri = (android.net.Uri) actualArgs[uriIndex];
    String expectedPath;
    synchronized (REDIRECTED_MEDIA_TARGETS) {
      expectedPath = REDIRECTED_MEDIA_TARGETS.get(callerResourceKey(uri));
    }
    if (expectedPath == null || expectedPath.length() == 0) return null;
    String committedPath = queryDataPath(provider, uri);
    String expectedDisplay = normalizeStorageDisplayPath(expectedPath, callerUid);
    String committedDisplay = normalizeStorageDisplayPath(committedPath, callerUid);
    if (expectedDisplay == null || !expectedDisplay.equals(committedDisplay)) return null;
    logInfo("media pending update recovered uri=" + uri + " committed=" + committedDisplay);
    return Integer.valueOf(1);
  }

  private static boolean isPrivateFileValidationFailure(Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (!(current instanceof IllegalArgumentException)) continue;
      String message = current.getMessage();
      if (message != null && message.startsWith("Inserting private file:")) return true;
    }
    return false;
  }

  private static int findMutationUriIndex(Object[] actualArgs) {
    if (actualArgs == null) return -1;
    for (int i = 0; i < actualArgs.length; i++) {
      if (actualArgs[i] instanceof android.net.Uri) return i;
    }
    return -1;
  }

  private static boolean isInsertLikeMutation(String methodName) {
    return "insert".equals(methodName);
  }

  private static String mergeRequestedMediaCollection(String current, String next) {
    if (next == null || next.length() == 0) return current;
    if (current == null || current.length() == 0 || current.equals(next)) return next;
    return null;
  }

  private static android.net.Uri rewriteMutationCollectionUri(
      android.net.Uri uri, String mediaCollection) {
    if (uri == null || mediaCollection == null || mediaCollection.length() == 0) return null;
    try {
      String value = uri.toString();
      if (!isDownloadsCollectionUri(uri)) return null;
      String replacement = "/" + mediaCollectionUriPath(mediaCollection);
      int query = value.indexOf('?');
      String base = query >= 0 ? value.substring(0, query) : value;
      String suffix = query >= 0 ? value.substring(query) : "";
      if (base.endsWith(replacement)) return null;
      if (base.endsWith("/downloads")) {
        return android.net.Uri.parse(
            base.substring(0, base.length() - "/downloads".length()) + replacement + suffix);
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static String mediaCollectionUriPath(String mediaCollection) {
    if ("video".equals(mediaCollection)) return "video/media";
    return "images/media";
  }

  private static void forceDirectMediaStoreWrite(ContentValues values) {
    if (values == null) return;
    values.put("is_pending", Integer.valueOf(0));
    values.remove("date_expires");
  }

  private static ContentValues patchPendingDirectMediaUpdate(
      ContentValues current, ContentValues original, android.net.Uri uri) {
    PendingDirectMediaWrite pending = peekPendingDirectMediaWrite(uri);
    if (pending == null || pending.bytes <= 0) return null;
    boolean hasSize = original.containsKey("size");
    boolean hasDataSize = original.containsKey("_size");
    if (!hasSize && !hasDataSize) return null;
    ContentValues patched = copyIfNeeded(current, original);
    Long size = Long.valueOf(pending.bytes);
    if (hasSize) patched.put("size", size);
    if (hasDataSize) patched.put("_size", size);
    return patched;
  }

  private static DownloadMediaPathPatch rewriteDownloadPlaceholderPath(
      String originalPath, ContentValues values, int callerUid, android.net.Uri mutationUri)
      throws FileNotFoundException {
    if (!isDownloadsCollectionUri(mutationUri) || !isLikelyDownloadMediaPlaceholder(values))
      return null;
    DownloadPathParts parts = parseDownloadPathParts(originalPath, callerUid);
    if (parts == null || parts.bucket.length() == 0 || parts.fileName.length() == 0) return null;
    String collection = preferredMediaCollection(values);
    String mappedPath =
        resolveDownloadPlaceholderSafe(
            originalPath, null, parts.fileName, "video".equals(collection), callerUid);
    throwIfReadOnlyDownloadDenied(mappedPath);
    if (mappedPath == null || mappedPath.length() == 0) return null;
    String mappedRelative = relativePathFromStoragePath(mappedPath, callerUid);
    if (mappedRelative == null || mappedRelative.length() == 0) return null;
    String mimeType = normalizedMediaMimeType(values, "video".equals(collection));
    logDownloadMediaPathPatch(originalPath, mappedPath, mappedRelative, collection, callerUid);
    return new DownloadMediaPathPatch(mappedPath, mappedRelative, mimeType, collection);
  }

  private static DownloadMediaPathPatch rewriteDownloadPlaceholderRelative(
      String relativePath,
      String displayName,
      ContentValues values,
      int callerUid,
      android.net.Uri mutationUri)
      throws FileNotFoundException {
    if (!isDownloadsCollectionUri(mutationUri) || !isLikelyDownloadMediaPlaceholder(values))
      return null;
    DownloadPathParts parts = parseDownloadRelativePathParts(relativePath, displayName, callerUid);
    if (parts == null || parts.bucket.length() == 0 || parts.fileName.length() == 0) return null;
    String collection = preferredMediaCollection(values);
    String mappedPath =
        resolveDownloadPlaceholderSafe(
            null, relativePath, parts.fileName, "video".equals(collection), callerUid);
    throwIfReadOnlyDownloadDenied(mappedPath);
    if (mappedPath == null || mappedPath.length() == 0) return null;
    String mappedRelative = relativePathFromStoragePath(mappedPath, callerUid);
    if (mappedRelative == null || mappedRelative.length() == 0) return null;
    String mimeType = normalizedMediaMimeType(values, "video".equals(collection));
    logDownloadMediaPathPatch(
        "relative:" + relativePath, mappedPath, mappedRelative, collection, callerUid);
    return new DownloadMediaPathPatch(mappedPath, mappedRelative, mimeType, collection);
  }

  private static String resolveDownloadPlaceholderSafe(
      String originalPath, String relativePath, String displayName, boolean video, int callerUid) {
    try {
      return resolveDownloadPlaceholder(originalPath, relativePath, displayName, video, callerUid);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void throwIfReadOnlyDownloadDenied(String path) throws FileNotFoundException {
    if (path == null || !path.startsWith(READ_ONLY_DENIED_SENTINEL_PREFIX)) return;
    String deniedPath = path.substring(READ_ONLY_DENIED_SENTINEL_PREFIX.length());
    throw readOnlyOpenException(deniedPath);
  }

  private static boolean isDownloadsCollectionUri(android.net.Uri uri) {
    if (uri == null) return false;
    try {
      String value = uri.toString().toLowerCase(Locale.ROOT);
      int query = value.indexOf('?');
      if (query >= 0) value = value.substring(0, query);
      return value.endsWith("/downloads") || value.indexOf("/downloads/") >= 0;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean isLikelyDownloadMediaPlaceholder(ContentValues values) {
    if (values == null) return false;
    String displayName = firstString(values, "_display_name", "display_name");
    String mimeType = values.getAsString("mime_type");
    if (mimeType != null) {
      String lower = mimeType.toLowerCase(Locale.ROOT);
      if (lower.startsWith("image/") || lower.startsWith("video/")) return true;
      // application/octet-stream 只有在文件名也未定型时才算占位符。下载器常以该 MIME
      // 加无扩展名的临时名建占位记录，改写到图片或视频集合可让成品在相册中可见；但
      // 请求方若已给出带扩展名的文件名（如 .bin），说明类型已定，此时改写集合会让
      // MediaProvider 按图片 MIME 再追加一次扩展名，落盘变成 .bin.jpg。
      if ("application/octet-stream".equals(lower)) {
        return displayName == null || displayName.length() == 0 || !hasFileExtension(displayName);
      }
      return false;
    }
    if (displayName == null || displayName.length() == 0) return true;
    return !hasFileExtension(displayName);
  }

  private static String preferredMediaCollection(ContentValues values) {
    String mimeType = values == null ? null : values.getAsString("mime_type");
    if (mimeType != null && mimeType.toLowerCase(Locale.ROOT).startsWith("video/")) return "video";
    return "images";
  }

  private static String normalizedMediaMimeType(ContentValues values, boolean video) {
    String mimeType = values == null ? null : values.getAsString("mime_type");
    if (mimeType != null) {
      String lower = mimeType.toLowerCase(Locale.ROOT);
      if (lower.startsWith("image/") || lower.startsWith("video/")) return mimeType;
    }
    return video ? "video/mp4" : "image/jpeg";
  }

  private static DownloadPathParts parseDownloadPathParts(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    String value = path.startsWith("file://") ? path.substring("file://".length()) : path;
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String prefix = "/storage/emulated/" + userId + "/";
    String dataPrefix = "/data/media/" + userId + "/";
    if (value.startsWith(dataPrefix)) {
      value = prefix + value.substring(dataPrefix.length());
    }
    if (!value.startsWith(prefix)) return null;
    String relative = value.substring(prefix.length());
    String downloadPrefix = "Download/";
    if (!relative.startsWith(downloadPrefix)) return null;
    String rest = relative.substring(downloadPrefix.length());
    int slash = rest.lastIndexOf('/');
    if (slash <= 0 || slash >= rest.length() - 1) return null;
    String bucket = normalizeRelativePathValue(rest.substring(0, slash));
    String fileName = rest.substring(slash + 1);
    if (bucket.length() == 0
        || hasUnsafeRelativePathSegment(bucket)
        || fileName.length() == 0
        || fileName.indexOf('\\') >= 0) return null;
    return new DownloadPathParts(prefix, bucket, fileName);
  }

  private static DownloadPathParts parseDownloadRelativePathParts(
      String relativePath, String displayName, int callerUid) {
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String relative = normalizeRelativePathValue(relativePath);
    String downloadPrefix = "Download/";
    if (!relative.startsWith(downloadPrefix)) return null;
    String bucket = normalizeRelativePathValue(relative.substring(downloadPrefix.length()));
    if (bucket.length() == 0 || hasUnsafeRelativePathSegment(bucket)) return null;
    String fileName = displayName;
    if (fileName == null || fileName.length() == 0) fileName = ".srx_media";
    if (fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0) return null;
    return new DownloadPathParts("/storage/emulated/" + userId + "/", bucket, fileName);
  }

  private static boolean hasUnsafeRelativePathSegment(String relativePath) {
    if (relativePath == null) return true;
    String normalized = normalizeRelativePathValue(relativePath);
    if (normalized.length() == 0) return true;
    String[] parts = normalized.split("/");
    for (String part : parts) {
      if (part.length() == 0 || ".".equals(part) || "..".equals(part)) return true;
    }
    return false;
  }

  private static String normalizeStorageDisplayPath(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    String value = path.startsWith("file://") ? path.substring("file://".length()) : path;
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return value;
    String dataRoot = "/data/media/" + userId + "/";
    if (value.startsWith(dataRoot)) {
      value = "/storage/emulated/" + userId + "/" + value.substring(dataRoot.length());
    }
    while (value.endsWith("/") && value.length() > 1)
      value = value.substring(0, value.length() - 1);
    return value;
  }

  private static boolean hasFileExtension(String name) {
    if (name == null) return false;
    int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
    int dot = name.lastIndexOf('.');
    return dot > slash + 1 && dot < name.length() - 1;
  }

  private static void logDownloadMediaPathPatch(
      String originalPath,
      String mappedPath,
      String relativePath,
      String collection,
      int callerUid) {
    if (!shouldLog()) return;
    if (DOWNLOAD_MEDIA_PATCH_LOG_COUNT >= 64) return;
    DOWNLOAD_MEDIA_PATCH_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java media downloads placeholder patch caller_uid="
              + callerUid
              + " from="
              + originalPath
              + " mapped="
              + mappedPath
              + " relative="
              + relativePath
              + " collection="
              + collection
              + " n="
              + DOWNLOAD_MEDIA_PATCH_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static final class ContentValuesPatch {
    final ContentValues values;
    final String mediaCollection;
    final boolean directWriteRequested;

    ContentValuesPatch(ContentValues values, String mediaCollection, boolean directWriteRequested) {
      this.values = values;
      this.mediaCollection = mediaCollection;
      this.directWriteRequested = directWriteRequested;
    }
  }

  private static final class MutationPatchResult {
    final boolean patchedAny;
    final boolean directWriteRequested;

    MutationPatchResult(boolean patchedAny, boolean directWriteRequested) {
      this.patchedAny = patchedAny;
      this.directWriteRequested = directWriteRequested;
    }
  }

  private static final class DownloadMediaPathPatch {
    final String mappedPath;
    final String relativePath;
    final String mimeType;
    final String mediaCollection;

    DownloadMediaPathPatch(
        String mappedPath, String relativePath, String mimeType, String mediaCollection) {
      this.mappedPath = mappedPath;
      this.relativePath = relativePath;
      this.mimeType = mimeType;
      this.mediaCollection = mediaCollection;
    }
  }

  private static final class DownloadPathParts {
    final String prefix;
    final String bucket;
    final String fileName;

    DownloadPathParts(String prefix, String bucket, String fileName) {
      this.prefix = prefix;
      this.bucket = bucket;
      this.fileName = fileName;
    }
  }

  private static void captureMediaSourceFileDescriptor(
      Hooker hooker, Object[] actualArgs, int callerUid) {
    try {
      if (!(hooker != null && hooker.target instanceof Method)) return;
      Method method = (Method) hooker.target;
      if (!isOriginalFileDescriptorRequest(method, actualArgs)) return;
      ParcelFileDescriptor source = originalFileDescriptorArgument(actualArgs);
      if (source == null) return;
      ParcelFileDescriptor dup = dupOriginalFileDescriptor(source);
      if (dup == null) return;
      long size = statFileDescriptorSize(dup);
      if (size <= 0) {
        closeQuietly(dup);
        return;
      }
      SourceFdCapture capture =
          new SourceFdCapture(
              dup, sourceFileDescriptorPath(dup), size, android.os.SystemClock.elapsedRealtime());
      CallerIdentity identity = currentCallerIdentity();
      if (identity == null || identity.uid != callerUid) {
        closeQuietly(capture);
        return;
      }
      closeQuietly(identity.sourceFd);
      identity.sourceFd = capture;
      logMediaSourceCapture(callerUid, capture);
    } catch (Throwable ignored) {
    }
  }

  private static void registerDirectWriteAfterInsert(
      Object[] rawArgs,
      Object result,
      int callerUid,
      String mutationMethod,
      boolean directWriteRequested) {
    try {
      if (!directWriteRequested
          || !"insert".equals(mutationMethod)
          || !(result instanceof android.net.Uri)) return;
      Object receiver = rawArgs != null && rawArgs.length > 0 ? rawArgs[0] : null;
      String path = null;
      if (receiver instanceof android.content.ContentProvider) {
        path = queryDataPath((android.content.ContentProvider) receiver, (android.net.Uri) result);
      }
      if (packageNameForUid(callerUid).isEmpty()) return;
      PendingDirectMediaWrite pending =
          new PendingDirectMediaWrite(path, callerUid, android.os.SystemClock.elapsedRealtime());
      synchronized (PENDING_DIRECT_MEDIA_WRITES) {
        // 插入时顺带清理已过期条目：过期判定原先只在条目被查询时执行，
        // 从未被查询的条目会永久驻留。
        long nowMs = android.os.SystemClock.elapsedRealtime();
        Iterator<PendingDirectMediaWrite> stale = PENDING_DIRECT_MEDIA_WRITES.values().iterator();
        while (stale.hasNext()) {
          if (nowMs - stale.next().elapsedMs > PENDING_DIRECT_MEDIA_WRITE_TTL_MS) {
            stale.remove();
          }
        }
        // 清理后仍超容量时逐条淘汰最旧记录，保证表大小有上限。
        while (PENDING_DIRECT_MEDIA_WRITES.size() >= PENDING_DIRECT_MEDIA_WRITE_LIMIT) {
          Iterator<String> oldest = PENDING_DIRECT_MEDIA_WRITES.keySet().iterator();
          if (!oldest.hasNext()) break;
          oldest.next();
          oldest.remove();
        }
        PENDING_DIRECT_MEDIA_WRITES.put(callerResourceKey(result), pending);
      }
      logDirectMediaWrite("register", callerUid, String.valueOf(result), path, 0, null);
    } catch (Throwable ignored) {
    }
  }

  private static void completeDirectMediaWriteFromSource(
      Hooker hooker, Object[] rawArgs, Object[] actualArgs, Object result, int callerUid)
      throws FileNotFoundException {
    SourceFdCapture source = null;
    try {
      if (!(hooker != null && hooker.target instanceof Method)) return;
      Method method = (Method) hooker.target;
      if (!isProviderOpenMethodName(method.getName())) return;
      OpenRequest request = parseOpenRequest(method.getName(), actualArgs);
      if (request == null || !isWriteMode(request.mode)) return;
      PendingDirectMediaWrite pending = peekPendingDirectMediaWrite(request.uri);
      if (pending == null || pending.callerUid != callerUid) return;
      Object receiver = rawArgs != null && rawArgs.length > 0 ? rawArgs[0] : null;
      String path = pending.path;
      if ((path == null || path.length() == 0)
          && receiver instanceof android.content.ContentProvider) {
        path = queryDataPath((android.content.ContentProvider) receiver, request.uri);
        pending.path = path;
      }
      if (path == null || path.length() == 0) {
        logDirectMediaWrite("no_path", callerUid, String.valueOf(request.uri), null, 0, null);
        return;
      }
      FuseReadOnlyRequest readOnlyRequest =
          buildProviderOpenReadOnlyRequest(method.getName(), request, path, callerUid);
      if (recordReadOnlyProviderOpenIfNeeded(readOnlyRequest)) {
        logProviderOpenReadOnlyDeny(readOnlyRequest);
        logDirectMediaWrite("readonly", callerUid, String.valueOf(request.uri), path, 0, null);
        closeQuietly(result);
        throw readOnlyOpenException(path);
      }
      source = takeRecentMediaSourceFd(callerUid);
      if (source == null) {
        logDirectMediaWrite("no_source", callerUid, String.valueOf(request.uri), path, 0, null);
        return;
      }
      long bytes = copySourceToPath(source, path);
      pending.bytes = bytes;
      pending.sourcePath = source.path;
      logDirectMediaWrite(
          bytes > 0 ? "copied" : "empty",
          callerUid,
          String.valueOf(request.uri),
          path,
          bytes,
          source.path);
    } catch (FileNotFoundException denied) {
      throw denied;
    } catch (Throwable t) {
      logDirectMediaWrite(
          "failed:" + t.getClass().getName(),
          callerUid,
          null,
          null,
          0,
          source == null ? null : source.path);
    } finally {
      closeQuietly(source);
    }
  }

  private static void finishDirectMediaWriteAfterUpdate(
      Object[] actualArgs, Object result, String mutationMethod) {
    try {
      if (!"update".equals(mutationMethod) || actualArgs == null) return;
      int uriIndex = findMutationUriIndex(actualArgs);
      if (uriIndex < 0) return;
      PendingDirectMediaWrite pending =
          peekPendingDirectMediaWrite((android.net.Uri) actualArgs[uriIndex]);
      if (pending == null || pending.bytes <= 0) return;
      synchronized (PENDING_DIRECT_MEDIA_WRITES) {
        PENDING_DIRECT_MEDIA_WRITES.remove(callerResourceKey(actualArgs[uriIndex]));
      }
    } catch (Throwable ignored) {
    }
  }

  /**
   * 记录被重定向的 MediaStore 写入目标。
   *
   * <p>insert 阶段已算出该次写入实际落盘的沙箱路径，此处按返回的 URI 存下来。提交阶段无法 再从数据库查到 {@code _data}（实测在 provider 内部调用中查询返回
   * null），因此必须在 insert 时把路径带过去。
   */
  private static void rememberRedirectedMediaTarget(
      Object[] actualArgs,
      Object result,
      int callerUid,
      String mutationMethod,
      boolean redirectEnabled,
      boolean wasRedirected) {
    try {
      // 外层参数可能保持公共显示路径，FileColumn 层仍会重定向实际创建路径。
      // 登记以当前调用方的原生路径解析为准；仅显式改写过的参数允许回退到 _data。
      if (!"insert".equals(mutationMethod)
          || !(result instanceof android.net.Uri)
          || !redirectEnabled) return;
      if (callerUid < ANDROID_APP_UID_START || actualArgs == null) return;
      ContentValues values = findContentValues(actualArgs);
      if (values == null) return;
      String relativePath = values.getAsString("relative_path");
      if (relativePath == null || relativePath.length() == 0) {
        relativePath = relativePathFromDirectoryColumns(values);
      }
      if (relativePath == null || relativePath.length() == 0) return;
      String displayName = firstString(values, "_display_name", "display_name");
      if (displayName == null || displayName.length() == 0) return;
      String probePath = buildMediaStoreProbePath(relativePath, displayName, callerUid);
      if (probePath == null) return;
      // 映射目标的物理落点是公共目录（MediaProvider 自己把 pending 改名到映射目标），
      // 登记值必须是与物理位置一致的公共显示路径；相册按 _data 扫描该路径即可见，
      // 钉钉则经映射视图把它显示为 DCIM/Camera。此前把这里转成应用沙箱路径，
      // 与 MediaProvider 的实际 rename 目标不一致，导致 _data 指向不存在的文件。
      String targetPath = probePath;
      try {
        String rewrittenPath = rewriteMediaStorePath(probePath, callerUid);
        if (rewrittenPath != null && rewrittenPath.length() > 0) targetPath = rewrittenPath;
      } catch (Throwable ignored) {
      }
      String targetDisplay = mediaStoreDisplayPath(targetPath, callerUid);
      if (targetDisplay == null) targetDisplay = targetPath;
      String sandboxPath = targetDisplay;
      {
        // Provider 回填的 _data 可能仍是 pending 临时名，登记必须保存最终显示名。
        File pendingFile = new File(sandboxPath);
        if (isPendingFileOf(pendingFile.getName(), displayName)
            && pendingFile.getParentFile() != null) {
          sandboxPath = new File(pendingFile.getParentFile(), displayName).getPath();
        }
      }
      if (sandboxPath == null || sandboxPath.length() == 0) return;
      if (!wasRedirected
          && normalizeStorageDisplayPath(probePath, callerUid)
              .equals(normalizeStorageDisplayPath(sandboxPath, callerUid))) return;
      if (packageNameForUid(callerUid).isEmpty()) return;
      String resourceKey = callerResourceKey(result);
      synchronized (REDIRECTED_MEDIA_TARGETS) {
        // 逐条淘汰最旧记录，不整表清空：批量导入时后到的写入不应清掉尚未提交的改名记录。
        while (REDIRECTED_MEDIA_TARGETS.size() >= REDIRECTED_MEDIA_TARGET_LIMIT) {
          Iterator<String> oldest = REDIRECTED_MEDIA_TARGETS.keySet().iterator();
          if (!oldest.hasNext()) break;
          oldest.next();
          oldest.remove();
        }
        REDIRECTED_MEDIA_TARGETS.put(resourceKey, sandboxPath);
      }
      logInfo(
          "media redirect target uri="
              + result
              + " sandbox="
              + sandboxPath
              + " key="
              + resourceKey);
    } catch (Throwable ignored) {
    }
  }

  /**
   * 在 MediaStore 提交阶段补齐被重定向文件的改名。
   *
   * <p>应用经 MediaStore 写入时，MediaProvider 先以 {@code .pending-<id>-<名称>} 临时名创建
   * 文件、提交时再改名为最终名。写入被重定向到沙箱后，MediaProvider 在 update 提交阶段 不会对沙箱内的文件再发起改名（实测全程只有 insert
   * 阶段一次针对公共路径的预清理）， 因此文件会永久停留在 pending 名——数据完整但在相册与文件管理器中不可见。
   *
   * <p>只处理确实存在 pending 文件、且最终名尚不存在的情况，因此对未重定向的写入以及已由 MediaProvider 自行改名的写入都不产生影响。
   */
  private static void commitRedirectedPendingFile(
      Object[] actualArgs, Object result, String mutationMethod) {
    try {
      if (!"update".equals(mutationMethod) || actualArgs == null) return;
      ContentValues values = findContentValues(actualArgs);
      Integer pending = values == null ? null : values.getAsInteger("is_pending");
      // 元数据更新、继续写入 pending 或更新未命中时保留登记，等待实际发布成功。
      if (pending == null
          || pending.intValue() != 0
          || !(result instanceof Number)
          || ((Number) result).intValue() <= 0) return;
      int uriIndex = findMutationUriIndex(actualArgs);
      if (uriIndex < 0) return;
      Object uriValue = actualArgs[uriIndex];
      if (uriValue == null) return;
      String sandboxPath;
      synchronized (REDIRECTED_MEDIA_TARGETS) {
        sandboxPath = REDIRECTED_MEDIA_TARGETS.remove(callerResourceKey(uriValue));
      }
      if (sandboxPath == null || sandboxPath.length() == 0) return;

      java.io.File finalFile = new java.io.File(sandboxPath);
      if (finalFile.exists()) return;
      java.io.File parent = finalFile.getParentFile();
      if (parent == null) return;
      java.io.File[] children = parent.listFiles();
      String name = finalFile.getName();
      java.io.File candidate = findPendingMediaFile(children, name);
      // MediaProvider 的 pending 文件先创建在公共显示目录；目标沙箱只在提交阶段接收最终文件。
      if (candidate == null) {
        java.io.File publicParent = publicMediaParentForSandbox(finalFile);
        if (publicParent != null) {
          candidate = findPendingMediaFile(publicParent.listFiles(), name);
        }
      }
      if (candidate == null) {
        logInfo("media pending commit no candidate target=" + sandboxPath);
        return;
      }
      if (!parent.exists() && !parent.mkdirs()) {
        logInfo("media pending commit mkdir failed parent=" + parent.getAbsolutePath());
        return;
      }
      boolean renamed = candidate.renameTo(finalFile);
      logInfo(
          "media pending commit renamed="
              + renamed
              + " from="
              + candidate.getAbsolutePath()
              + " to="
              + sandboxPath);
    } catch (Throwable t) {
      logWarn("media pending commit failed", t);
    }
  }

  /** 取出参数中的第一个 {@link ContentValues}，与 patchMediaStoreValues 的遍历方式一致。 */
  private static ContentValues findContentValues(Object[] actualArgs) {
    if (actualArgs == null) return null;
    for (Object arg : actualArgs) {
      if (arg instanceof ContentValues) return (ContentValues) arg;
    }
    return null;
  }

  private static java.io.File findPendingMediaFile(java.io.File[] children, String displayName) {
    if (children == null) return null;
    java.io.File finalCandidate = null;
    for (java.io.File child : children) {
      if (isPendingFileOf(child.getName(), displayName)) return child;
      // Android 16 可能已在 update 前把公共 pending 文件改成最终文件名。
      if (displayName.equals(child.getName())) finalCandidate = child;
    }
    return finalCandidate;
  }

  private static java.io.File publicMediaParentForSandbox(java.io.File sandboxFile) {
    if (sandboxFile == null) return null;
    String path = sandboxFile.getPath();
    String marker = "/Android/data/";
    int markerStart = path.indexOf(marker);
    if (markerStart < 0) return null;
    int packageStart = markerStart + marker.length();
    int sdcard = path.indexOf("/sdcard/", packageStart);
    if (sdcard < 0) return null;
    String physicalRoot = path.substring(0, markerStart);
    String relative = path.substring(sdcard + "/sdcard/".length());
    int slash = relative.lastIndexOf('/');
    if (slash <= 0) return null;
    return new java.io.File(physicalRoot + "/" + relative.substring(0, slash));
  }

  /** 判断 {@code fileName} 是否为 {@code displayName} 的 {@code .pending-<id>-<名称>} 中间态。 */
  static boolean isPendingFileOf(String fileName, String displayName) {
    if (fileName == null || displayName == null || displayName.length() == 0) return false;
    if (!fileName.startsWith(".pending-")) return false;
    int idStart = ".pending-".length();
    int dash = fileName.indexOf('-', idStart);
    if (dash < 0 || dash == idStart) return false;
    for (int i = idStart; i < dash; i++) {
      char ch = fileName.charAt(i);
      if (ch < '0' || ch > '9') return false;
    }
    return fileName.substring(dash + 1).equals(displayName);
  }

  private static PendingDirectMediaWrite peekPendingDirectMediaWrite(android.net.Uri uri) {
    if (uri == null) return null;
    synchronized (PENDING_DIRECT_MEDIA_WRITES) {
      PendingDirectMediaWrite pending = PENDING_DIRECT_MEDIA_WRITES.get(callerResourceKey(uri));
      if (pending == null) return null;
      long age = android.os.SystemClock.elapsedRealtime() - pending.elapsedMs;
      if (age > PENDING_DIRECT_MEDIA_WRITE_TTL_MS) {
        PENDING_DIRECT_MEDIA_WRITES.remove(callerResourceKey(uri));
        return null;
      }
      return pending;
    }
  }

  private static SourceFdCapture takeRecentMediaSourceFd(int callerUid) {
    CallerIdentity identity = currentCallerIdentity();
    if (identity == null || identity.uid != callerUid) return null;
    SourceFdCapture source = identity.sourceFd;
    identity.sourceFd = null;
    if (source == null) return null;
    long age = android.os.SystemClock.elapsedRealtime() - source.elapsedMs;
    if (age > 30000L) {
      closeQuietly(source);
      return null;
    }
    return source;
  }

  private static long copySourceToPath(SourceFdCapture source, String destPath) throws Exception {
    if (source == null || source.pfd == null || destPath == null || destPath.length() == 0)
      return 0;
    File dest = new File(destPath);
    if (dest.exists() && dest.length() > 0) return dest.length();
    File parent = dest.getParentFile();
    if (parent != null && !parent.exists()) parent.mkdirs();
    try {
      android.system.Os.lseek(
          source.pfd.getFileDescriptor(), 0, android.system.OsConstants.SEEK_SET);
    } catch (Throwable ignored) {
    }
    long total = 0;
    java.io.FileInputStream in = new java.io.FileInputStream(source.pfd.getFileDescriptor());
    java.io.FileOutputStream out = new java.io.FileOutputStream(dest, false);
    try {
      byte[] buffer = new byte[64 * 1024];
      while (true) {
        int n = in.read(buffer);
        if (n <= 0) break;
        out.write(buffer, 0, n);
        total += n;
      }
      out.getFD().sync();
    } finally {
      try {
        out.close();
      } catch (Throwable ignored) {
      }
      try {
        in.close();
      } catch (Throwable ignored) {
      }
    }
    return total;
  }

  private static long statFileDescriptorSize(ParcelFileDescriptor pfd) {
    if (pfd == null) return -1;
    try {
      long size = pfd.getStatSize();
      if (size > 0) return size;
    } catch (Throwable ignored) {
    }
    try {
      return android.system.Os.fstat(pfd.getFileDescriptor()).st_size;
    } catch (Throwable ignored) {
      return -1;
    }
  }

  private static String sourceFileDescriptorPath(ParcelFileDescriptor pfd) {
    if (pfd == null) return null;
    try {
      return new File("/proc/self/fd/" + pfd.getFd()).getCanonicalPath();
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void closeQuietly(SourceFdCapture capture) {
    if (capture != null) closeQuietly(capture.pfd);
  }

  private static void closeQuietly(Object value) {
    if (value instanceof ParcelFileDescriptor) {
      closeQuietly((ParcelFileDescriptor) value);
      return;
    }
    if (value instanceof AssetFileDescriptor) {
      try {
        ((AssetFileDescriptor) value).close();
      } catch (Throwable ignored) {
      }
    }
  }

  private static void closeQuietly(ParcelFileDescriptor pfd) {
    if (pfd == null) return;
    try {
      pfd.close();
    } catch (Throwable ignored) {
    }
  }

  private static void logMediaSourceCapture(int callerUid, SourceFdCapture capture) {
    if (!shouldLog()) return;
    if (MEDIA_SOURCE_CAPTURE_LOG_COUNT >= 96) return;
    MEDIA_SOURCE_CAPTURE_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java media source capture caller_uid="
              + callerUid
              + " size="
              + (capture == null ? 0 : capture.size)
              + " path="
              + (capture == null ? null : capture.path)
              + " n="
              + MEDIA_SOURCE_CAPTURE_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logDirectMediaWrite(
      String stage, int callerUid, String uri, String path, long bytes, String sourcePath) {
    if (!shouldLog()) return;
    if (DIRECT_MEDIA_WRITE_LOG_COUNT >= 96) return;
    DIRECT_MEDIA_WRITE_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java media direct write stage="
              + stage
              + " caller_uid="
              + callerUid
              + " uri="
              + uri
              + " path="
              + path
              + " bytes="
              + bytes
              + " source="
              + sourcePath
              + " n="
              + DIRECT_MEDIA_WRITE_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static final class SourceFdCapture {
    final ParcelFileDescriptor pfd;
    final String path;
    final long size;
    final long elapsedMs;

    SourceFdCapture(ParcelFileDescriptor pfd, String path, long size, long elapsedMs) {
      this.pfd = pfd;
      this.path = path;
      this.size = size;
      this.elapsedMs = elapsedMs;
    }
  }

  private static final class PendingDirectMediaWrite {
    String path;
    final int callerUid;
    final long elapsedMs;
    long bytes;
    String sourcePath;

    PendingDirectMediaWrite(String path, int callerUid, long elapsedMs) {
      this.path = path;
      this.callerUid = callerUid;
      this.elapsedMs = elapsedMs;
    }
  }

  private static final class DirectoryCallerHint {
    final CallerIdentity identity;
    final long elapsedMs;

    DirectoryCallerHint(CallerIdentity identity, long elapsedMs) {
      this.identity = identity;
      this.elapsedMs = elapsedMs;
    }
  }

  private static final class MediaFileBuildContext {
    final String publicPath;

    MediaFileBuildContext(String publicPath) {
      this.publicPath = publicPath;
    }
  }

  private static ContentValues copyIfNeeded(ContentValues current, ContentValues original) {
    return current != null ? current : new ContentValues(original);
  }

  private static void replaceActualArg(
      Object[] rawArgs, Object[] actualArgs, int index, Object value) {
    actualArgs[index] = value;
    if (rawArgs == null) return;
    if (rawArgs.length == 1 && rawArgs[0] instanceof Object[]) {
      ((Object[]) rawArgs[0])[index] = value;
      return;
    }
    int rawIndex = index + 1;
    if (rawIndex < rawArgs.length) {
      rawArgs[rawIndex] = value;
    } else if (index < rawArgs.length) {
      rawArgs[index] = value;
    }
  }

  private static String rewriteStoragePathForValues(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    boolean enteredScope = enterDirectoryCallerScope(path);
    try {
      String rewritten = null;
      try {
        rewritten = rewriteMediaStorePath(path, callerUid);
      } catch (Throwable ignored) {
      }
      if (rewritten != null) {
        if (rewritten.equals(path)) {
          String unchangedFallback = mediaStoreDisplayPath(path, callerUid);
          if (unchangedFallback == null)
            unchangedFallback = normalizeRelativeDataPath(path, callerUid);
          if (unchangedFallback != null && !unchangedFallback.equals(path)) {
            logDebug("rwVals unchanged_native path=" + path + " fallback=" + unchangedFallback);
            return unchangedFallback;
          }
        }
        ensureSandboxParentDir(rewritten);
        String displayPath = mediaStoreDisplayPath(rewritten, callerUid);
        String result = displayPath != null ? displayPath : rewritten;
        logDebug(
            "rwVals sandbox_in="
                + path
                + " rewritten="
                + rewritten
                + " displayPath="
                + displayPath
                + " result="
                + result);
        return result;
      }
      String fallback = mediaStoreDisplayPath(path, callerUid);
      if (fallback == null) fallback = normalizeRelativeDataPath(path, callerUid);
      logDebug("rwVals no_native path=" + path + " fallback=" + fallback);
      return fallback;
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  private static String resolveMediaStoreDirectPathForValues(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    boolean enteredScope = enterDirectoryCallerScope(path);
    try {
      String directPath = resolveMediaStoreDirectPath(path, callerUid);
      if (directPath == null || directPath.length() == 0) {
        // native 重写只在路径实际进入沙箱或映射目标时返回结果。公共 real 路径也不能
        // 让 MediaProvider 在 /storage/emulated 上创建目录：该进程看到的是系统 FUSE，
        // 目录创建可能因 owner/namespace 校验失败而返回 null。对经过安全校验的公共
        // MediaStore 路径回退到对应的 /data/media 物理路径，保留相同的相对落点和数据库
        // 显示路径，同时绕开 MediaProvider 自身的 FUSE 表面。
        directPath = mediaStorePublicPhysicalFallback(path, callerUid);
      }
      if (directPath == null || directPath.length() == 0) return null;
      if (directPath.equals(path)) {
        String physicalPath = mediaStorePublicPhysicalFallback(path, callerUid);
        if (physicalPath == null || physicalPath.equals(path)) return null;
        logDebug("media direct physical fallback from=" + path + " to=" + physicalPath);
        return physicalPath;
      }
      if (!isSafePublicMediaValuePath(directPath)
          && !isSrxSandboxFallbackPath(directPath, callerUid)) return null;
      String physicalPath = mediaStorePhysicalPath(directPath, callerUid);
      return physicalPath == null ? directPath : physicalPath;
    } catch (Throwable ignored) {
      return null;
    } finally {
      if (enteredScope) exitCallerScope();
    }
  }

  /**
   * 公共 MediaStore 显示路径对应的物理落点是否在应用的私有沙箱内。
   *
   * <p>native 重写只在路径实际进入沙箱或映射目标时返回结果，所以 {@link #resolveMediaStoreDirectPathForValues} 给出公共 {@code
   * /data/media/<user>/...} 形态时， 说明该写入留在真实后端（例如命中了 {@code allowed_real_paths} 放行规则）；只有落到 {@code
   * Android/data/<包名>/sdcard/} 下才算真的被重定向。判断复用 {@link
   * #isSrxSandboxFallbackPath}，避免沙箱前缀在这种关键判据上出现第二份写法。
   */
  private static boolean mediaStoreValueLandsInSandbox(String path, int callerUid) {
    String directPath = resolveMediaStoreDirectPathForValues(path, callerUid);
    return isSrxSandboxFallbackPath(directPath, callerUid);
  }

  /**
   * 公共 MediaStore 值没有 native 目标时的物理回退路径。
   *
   * <p>回退必须先跟随父目录的重定向目标。MediaProvider 在 insert 期间会用 `File.getParentFile()` 和 `.pending-<随机>-<文件名>`
   * 临时名构造结果文件，native 路径重写未必为这个临时名返回目标；若此时 直接回退到公共物理目录，后续 mkdir 仍会被 native 改写进沙箱，公共目录本身并不存在
   * （errno=ENOENT），MediaProvider 在它下面创建 pending 文件就会失败并让 insert 返回 null。 普通的最终文件名同样可能没有 native
   * 目标，同样需要跟随父目标才能落在沙箱。
   *
   * <p>先跟随父目录目标可以让临时文件与最终文件落到同一棵子树，同时保留“允许写入真实公共路径” 场景下回退到 `/data/media/<user>` 公共物理路径的原行为。
   */
  private static String mediaStorePublicPhysicalFallback(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    if (!isRedirectEnabledForCallerUid(callerUid) || !isSafePublicMediaValuePath(path)) return null;
    boolean hasFileScheme = path.startsWith("file://");
    String value = hasFileScheme ? path.substring("file://".length()) : path;
    String candidate = value;
    int end = value.lastIndexOf('/');
    // 这里必须对**所有**没有 native 目标的公共值跟随父目录目标，不能只对系统生成的 pending
    // 名称跟随：MediaProvider 的 insert 对最终文件名同样会走到这条回退，此时 native 重写也可以
    // 没有结果；若只跟随 pending 名称，普通 insert 会直接回退到公共物理目录，文件落在公共路径
    // 而不是沙箱。放行目录不能被未放行的祖先沙箱目标覆盖，这件事由祖先 mkdir 的路由判定负责
    // （见 Rust 侧放行祖先与作用域检查），不靠限制这里的跟随范围来处理。
    if (end > 0 && end + 1 < value.length()) {
      String parent = value.substring(0, end);
      String parentTarget = null;
      try {
        parentTarget = resolveMediaStoreDirectPath(parent, callerUid);
      } catch (Throwable ignored) {
        parentTarget = null;
      }
      if (parentTarget != null
          && parentTarget.length() > 0
          && !parentTarget.equals(parent)
          && isSrxSandboxFallbackPath(parentTarget, callerUid)) {
        candidate = parentTarget + "/" + value.substring(end + 1);
      }
    }
    String physical = mediaStorePhysicalPath(candidate, callerUid);
    if (physical == null) return null;
    return hasFileScheme ? "file://" + physical : physical;
  }

  private static String mediaStorePhysicalRoot(int callerUid) {
    int userId = userIdFromUid(callerUid);
    return userId < 0 ? null : "/data/media/" + userId;
  }

  private static String mediaStorePhysicalPath(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    boolean hasFileScheme = path.startsWith("file://");
    String value = hasFileScheme ? path.substring("file://".length()) : path;
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String displayRoot = "/storage/emulated/" + userId + "/";
    if (value.startsWith(displayRoot)) {
      String physical = "/data/media/" + userId + "/" + value.substring(displayRoot.length());
      return hasFileScheme ? "file://" + physical : physical;
    }
    String physicalRoot = "/data/media/" + userId + "/";
    if (value.startsWith(physicalRoot)) return path;
    return null;
  }

  /**
   * 去掉相对路径的尾斜杠，供目录是否相同的比较使用。
   *
   * <p>RELATIVE_PATH 的尾斜杠形态并不统一：调用方通常传 DCIM/Camera，而 MediaProvider 内部算出的值带尾斜杠
   * DCIM/Camera/。直接比较会把同一个目录判成两个，令本应放行的 真实写入误入重定向分支，_data 被改写成物理形态后按 URI 查不到对应行，调用方保存失败。
   */
  private static String trimRelativePathSlash(String path) {
    if (path == null) return "";
    int end = path.length();
    while (end > 1 && path.charAt(end - 1) == '/') end--;
    return path.substring(0, end);
  }

  private static String physicalRelativePath(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    if (path.startsWith("file://")) path = path.substring("file://".length());
    String root = mediaStorePhysicalRoot(callerUid);
    if (root == null || !path.startsWith(root + "/")) return null;
    int lastSlash = path.lastIndexOf('/');
    if (lastSlash <= root.length() || lastSlash + 1 >= path.length()) return null;
    return path.substring(root.length() + 1, lastSlash + 1);
  }

  private static void ensureSandboxParentDir(String sandboxPath) {
    try {
      java.io.File file = new java.io.File(sandboxPath);
      java.io.File parent = file.getParentFile();
      if (parent != null) {
        boolean existed = parent.exists();
        logDebug("ensureSandbox parent=" + parent.getPath() + " exists=" + existed);
        if (!existed) {
          boolean created = parent.mkdirs();
          logDebug("ensureSandbox mkdirs result=" + created + " path=" + parent.getPath());
        }
      }
    } catch (Throwable ignored) {
      logDebug("ensureSandbox failed: " + ignored.getMessage());
    }
  }

  private static String mediaStoreDisplayPath(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    boolean hasFileScheme = path.startsWith("file://");
    String value = hasFileScheme ? path.substring("file://".length()) : path;
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String dataRoot = "/data/media/" + userId + "/";
    if (!value.startsWith(dataRoot)) return null;

    String relative = value.substring(dataRoot.length());
    String androidDataRoot = "Android/data/";
    if (relative.startsWith(androidDataRoot)) {
      int packageEnd = relative.indexOf('/', androidDataRoot.length());
      if (packageEnd >= 0) {
        String rest = relative.substring(packageEnd + 1);
        if ("sdcard".equals(rest)) {
          relative = "";
        } else if (rest.startsWith("sdcard/")) {
          relative = rest.substring("sdcard/".length());
        }
      }
    }

    String displayPath = "/storage/emulated/" + userId;
    if (relative.length() > 0) displayPath = displayPath + "/" + relative;
    return hasFileScheme ? "file://" + displayPath : displayPath;
  }

  private static String normalizeRelativeDataPath(String path, int callerUid) {
    if (path == null || path.length() == 0 || path.startsWith("file://") || path.indexOf('\\') >= 0)
      return null;
    String relative = path.startsWith("/") ? path.substring(1) : path;
    if (relative.length() == 0 || relative.startsWith("/")) return null;
    String[] segments = relative.split("/", -1);
    for (int i = 0; i < segments.length; i++) {
      String segment = segments[i];
      if (segment.length() == 0 || ".".equals(segment) || "..".equals(segment)) return null;
    }
    if (segments.length < 2 || !isPublicMediaRoot(segments[0])) {
      return normalizeOwnPrivateRelativeDataPath(segments, callerUid);
    }
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    return "/storage/emulated/" + userId + "/" + relative;
  }

  /**
   * 调用方自有 Android/{data,media,obb}/<pkg>/... 的相对 _data 归一为绝对显示路径。 MediaStore
   * 的卷内校验只接受挂载点下的绝对形态；自有私有目录保持真实落点，不进沙箱、不改写目录。 他人应用的私有目录仍然拒绝归一，让 MediaProvider 自身的私有路径校验按原样拦截。
   */
  private static String normalizeOwnPrivateRelativeDataPath(String[] segments, int callerUid) {
    if (segments == null || segments.length < 4 || !"Android".equals(segments[0])) return null;
    String kind = segments[1];
    if (!"data".equals(kind) && !"media".equals(kind) && !"obb".equals(kind)) return null;
    String callerPackage = packageNameForUid(callerUid);
    if (callerPackage == null
        || callerPackage.length() == 0
        || !callerPackage.equals(segments[2])) {
      return null;
    }
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    StringBuilder builder =
        new StringBuilder("/storage/emulated/")
            .append(userId)
            .append("/Android/")
            .append(kind)
            .append('/')
            .append(callerPackage);
    for (int i = 3; i < segments.length; i++) {
      builder.append('/').append(segments[i]);
    }
    return builder.toString();
  }

  private static boolean isSafePublicMediaValuePath(String path) {
    if (path == null || path.length() == 0 || path.startsWith("file://") || path.indexOf('\\') >= 0)
      return false;
    String relative = null;
    if (path.startsWith("/storage/emulated/")) {
      String rest = path.substring("/storage/emulated/".length());
      int slash = rest.indexOf('/');
      if (slash > 0 && slash < rest.length() - 1) relative = rest.substring(slash + 1);
    } else if (path.startsWith("/data/media/")) {
      String rest = path.substring("/data/media/".length());
      int slash = rest.indexOf('/');
      if (slash > 0 && slash < rest.length() - 1) relative = rest.substring(slash + 1);
    } else {
      relative = path.startsWith("/") ? path.substring(1) : path;
    }
    return isSafePublicMediaRelativePath(relative);
  }

  private static boolean isSafePublicMediaRelativePath(String relativePath) {
    if (relativePath == null || relativePath.length() == 0 || relativePath.indexOf('\\') >= 0)
      return false;
    String relative = relativePath.startsWith("/") ? relativePath.substring(1) : relativePath;
    while (relative.endsWith("/") && relative.length() > 0) {
      relative = relative.substring(0, relative.length() - 1);
    }
    if (relative.length() == 0 || relative.startsWith("/")) return false;
    String[] segments = relative.split("/", -1);
    if (segments.length < 1 || !isPublicMediaRoot(segments[0])) return false;
    for (int i = 0; i < segments.length; i++) {
      String segment = segments[i];
      if (segment.length() == 0 || ".".equals(segment) || "..".equals(segment)) return false;
    }
    return true;
  }

  private static boolean isPublicMediaRoot(String root) {
    if (root == null) return false;
    for (int i = 0; i < PUBLIC_MEDIA_ROOTS.length; i++) {
      if (PUBLIC_MEDIA_ROOTS[i].equals(root)) return true;
    }
    return false;
  }

  private static String buildMediaStoreProbePath(
      String relativePath, String displayName, int callerUid) {
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String relative = normalizeRelativePathValue(relativePath);
    if (relative.length() == 0) return null;
    String absoluteRoot = "storage/emulated/" + userId + "/";
    if (relative.startsWith(absoluteRoot)) relative = relative.substring(absoluteRoot.length());
    else if (relative.startsWith("/" + absoluteRoot))
      relative = relative.substring(absoluteRoot.length() + 1);
    String name = displayName != null && displayName.length() > 0 ? displayName : ".srx_probe";
    return "/storage/emulated/" + userId + "/" + relative + "/" + name;
  }

  private static String relativePathFromStoragePath(String path, int callerUid) {
    if (path == null || path.length() == 0) return null;
    if (path.startsWith("file://")) path = path.substring("file://".length());
    int userId = userIdFromUid(callerUid);
    if (userId < 0) return null;
    String root = "/storage/emulated/" + userId + "/";
    if (!path.startsWith(root)) return null;
    int slash = path.lastIndexOf('/');
    if (slash < root.length()) return null;
    String relative = normalizeRelativePathValue(path.substring(root.length(), slash));
    return relative.length() == 0 ? null : relative + "/";
  }

  private static void patchDirectoryColumns(ContentValues values, String relativePath) {
    String relative = normalizeRelativePathValue(relativePath);
    if (relative.length() == 0) return;
    int slash = relative.indexOf('/');
    String primary = slash >= 0 ? relative.substring(0, slash) : relative;
    String secondary = slash >= 0 ? relative.substring(slash + 1) : null;
    if (values.containsKey("primary_directory")) values.put("primary_directory", primary);
    if (values.containsKey("secondary_directory")) values.put("secondary_directory", secondary);
  }

  private static void patchRelativePathFromDataIfMissing(
      ContentValues values, String dataPath, int callerUid) {
    if (values == null || dataPath == null || dataPath.length() == 0) return;
    String current = values.getAsString("relative_path");
    if (current != null && current.length() > 0) return;
    String relative = relativePathFromStoragePath(dataPath, callerUid);
    if (relative == null || relative.length() == 0) return;
    values.put("relative_path", relative);
    patchDirectoryColumns(values, relative);
  }

  private static String relativePathFromDirectoryColumns(ContentValues values) {
    if (values == null) return null;
    String primary = normalizeRelativePathValue(values.getAsString("primary_directory"));
    if (primary.length() == 0 || hasUnsafeRelativePathSegment(primary)) return null;
    String secondary = normalizeRelativePathValue(values.getAsString("secondary_directory"));
    if (secondary.length() > 0) {
      if (hasUnsafeRelativePathSegment(secondary)) return null;
      primary = primary + "/" + secondary;
    }
    return primary + "/";
  }

  private static String firstString(ContentValues values, String firstKey, String secondKey) {
    String value = values.getAsString(firstKey);
    if (value != null) return value;
    return values.getAsString(secondKey);
  }

  private static String normalizeRelativePathValue(String relativePath) {
    String value = relativePath == null ? "" : relativePath.trim();
    while (value.startsWith("/")) value = value.substring(1);
    while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
    return value;
  }

  private static int userIdFromUid(int uid) {
    if (uid < 0) return -1;
    return uid / ANDROID_USER_ID_OFFSET;
  }

  private boolean isStaticTarget() {
    return target instanceof Method && Modifier.isStatic(((Method) target).getModifiers());
  }

  private static void logQueryArgs(Hooker hooker, Object[] args, int callerUid) {
    if (!shouldLog()) return;
    if (callerUid == android.os.Process.myUid()) return;
    if (QUERY_LOG_COUNT >= 64) return;
    QUERY_LOG_COUNT++;
    try {
      String targetSig =
          hooker != null && hooker.target instanceof Method
              ? describeMethod((Method) hooker.target)
              : "unknown";
      android.util.Log.i(
          "SRX",
          "java query"
              + " target="
              + targetSig
              + " caller_uid="
              + callerUid
              + " caller_pid="
              + android.os.Binder.getCallingPid()
              + " args="
              + describeQueryArgs(args));
    } catch (Throwable ignored) {
    }
  }

  private static void logInternalQueryBypass(Hooker hooker) {
    if (!shouldLog()) return;
    if (INTERNAL_QUERY_LOG_COUNT >= 16) return;
    INTERNAL_QUERY_LOG_COUNT++;
    try {
      String targetSig =
          hooker != null && hooker.target instanceof Method
              ? describeMethod((Method) hooker.target)
              : "unknown";
      android.util.Log.i(
          "SRX",
          "java query internal passthrough target=" + targetSig + " n=" + INTERNAL_QUERY_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logQueryResult(Object result) {
    if (!shouldLog()) return;
    if (CURSOR_LOG_COUNT >= 64) return;
    CURSOR_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX", "java query result=" + (result == null ? "null" : result.getClass().getName()));
    } catch (Throwable ignored) {
    }
  }

  private static void logQueryInvocationShape(Object[] actualArgs, int callerUid, Object result) {
    if (!shouldLog()) return;
    if (QUERY_LOG_COUNT >= 64) return;
    try {
      StringBuilder shape = new StringBuilder();
      shape.append("java query shape caller_uid=").append(callerUid);
      shape.append(" result=");
      shape.append(result == null ? "null" : result.getClass().getName());
      shape.append(" args=").append(describeQueryArgs(actualArgs));
      if (actualArgs != null) {
        for (Object arg : actualArgs) {
          if (arg instanceof android.os.Bundle) {
            android.os.Bundle bundle = (android.os.Bundle) arg;
            shape.append(" bundle_keys=").append(describeBundle(bundle));
            break;
          }
        }
      }
      android.util.Log.i("SRX", shape.toString());
    } catch (Throwable ignored) {
    }
  }

  private static Cursor emptyQueryCursorIfSafe(
      Object[] actualArgs, ProjectionPatch projectionPatch, int callerUid) {
    NullQueryDecision decision = shouldConvertNullMediaQueryToEmpty(actualArgs, callerUid);
    if (!decision.shouldConvert) {
      logNullQuerySkip(decision.reason, callerUid, actualArgs);
      return null;
    }
    String[] columns = null;
    if (projectionPatch != null && projectionPatch.visibleColumns != null) {
      columns = projectionPatch.visibleColumns;
    } else if (actualArgs != null && actualArgs.length > 1 && actualArgs[1] instanceof String[]) {
      columns = (String[]) actualArgs[1];
    }
    if (columns == null || columns.length == 0) columns = new String[] {"_id"};
    logEmptyQueryCursor(columns, callerUid, actualArgs);
    return new MatrixCursor(columns, 0);
  }

  private static NullQueryDecision shouldConvertNullMediaQueryToEmpty(
      Object[] actualArgs, int callerUid) {
    if (callerUid < ANDROID_APP_UID_START
        || actualArgs == null
        || actualArgs.length < 2
        || !(actualArgs[0] instanceof android.net.Uri)) return NullQueryDecision.skip("shape");
    if (!isRedirectEnabledForCallerUid(callerUid)) return NullQueryDecision.skip("redirect");
    if (isSingleItemQuery(actualArgs)) return NullQueryDecision.skip("single_item");
    String uri = String.valueOf(actualArgs[0]);
    if (!uri.startsWith("content://media/external")) return NullQueryDecision.skip("uri");
    if (!isMediaEnumerationProjection(actualArgs)) return NullQueryDecision.skip("projection");
    return NullQueryDecision.convert();
  }

  private static boolean isMediaEnumerationProjection(Object[] actualArgs) {
    if (actualArgs == null || actualArgs.length < 2 || !(actualArgs[1] instanceof String[]))
      return false;
    String[] projection = (String[]) actualArgs[1];
    if (projection == null || projection.length == 0) return false;
    boolean hasId = false;
    boolean hasMediaColumn = false;
    for (String column : projection) {
      String normalized = normalizeQueryColumn(column);
      if (normalized.length() == 0) continue;
      if ("_id".equals(normalized)) {
        hasId = true;
        continue;
      }
      if (isMediaEnumerationProjectionColumn(normalized)) hasMediaColumn = true;
    }
    return hasId && (hasMediaColumn || projection.length == 1);
  }

  private static boolean isMediaEnumerationProjectionColumn(String column) {
    return "_data".equals(column)
        || "data".equals(column)
        || "relative_path".equals(column)
        || "_display_name".equals(column)
        || "display_name".equals(column)
        || "mime_type".equals(column)
        || "_size".equals(column)
        || "size".equals(column)
        || "bucket_id".equals(column)
        || "bucket_display_name".equals(column)
        || "date_added".equals(column)
        || "date_modified".equals(column)
        || "orientation".equals(column)
        || "width".equals(column)
        || "height".equals(column)
        || "duration".equals(column)
        || "media_type".equals(column)
        || "is_pending".equals(column)
        || "date_expires".equals(column)
        || "volume_name".equals(column)
        || "primary_directory".equals(column)
        || "secondary_directory".equals(column)
        || "artist".equals(column)
        || "album".equals(column)
        || "title".equals(column);
  }

  private static String normalizeQueryColumn(String column) {
    if (column == null) return "";
    return column.trim().toLowerCase(Locale.ROOT);
  }

  private static void logEmptyQueryCursor(String[] columns, int callerUid, Object[] actualArgs) {
    if (!shouldLog()) return;
    if (QUERY_NULL_EMPTY_LOG_COUNT >= 32) return;
    QUERY_NULL_EMPTY_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java query null_to_empty caller_uid="
              + callerUid
              + " columns="
              + Arrays.toString(columns)
              + " args="
              + describeQueryArgs(actualArgs)
              + " n="
              + QUERY_NULL_EMPTY_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logNullQuerySkip(String reason, int callerUid, Object[] actualArgs) {
    if (!shouldLog()) return;
    if (QUERY_NULL_EMPTY_LOG_COUNT >= 32) return;
    QUERY_NULL_EMPTY_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java query null_to_empty skip reason="
              + reason
              + " caller_uid="
              + callerUid
              + " args="
              + describeQueryArgs(actualArgs)
              + " n="
              + QUERY_NULL_EMPTY_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static final class NullQueryDecision {
    final boolean shouldConvert;
    final String reason;

    private NullQueryDecision(boolean shouldConvert, String reason) {
      this.shouldConvert = shouldConvert;
      this.reason = reason;
    }

    static NullQueryDecision convert() {
      return new NullQueryDecision(true, "");
    }

    static NullQueryDecision skip(String reason) {
      return new NullQueryDecision(false, reason);
    }
  }

  private static void logOpenArgs(
      Hooker hooker, Object[] args, int callerUid, int callerPid, boolean redirectEnabled) {
    if (!shouldLog()) return;
    try {
      Method method =
          hooker != null && hooker.target instanceof Method ? (Method) hooker.target : null;
      boolean original = isOriginalFileDescriptorRequest(method, args);
      if (original) {
        if (ORIGINAL_REQUEST_LOG.next(android.os.SystemClock.elapsedRealtime()) == 0) return;
      } else if (OPEN_LOG_COUNT >= 96) {
        return;
      } else {
        OPEN_LOG_COUNT++;
      }
      String targetSig = method != null ? describeMethod(method) : "unknown";
      android.util.Log.i(
          "SRX",
          "java open target="
              + targetSig
              + " caller_uid="
              + callerUid
              + " caller_pid="
              + callerPid
              + " redirect_enabled="
              + redirectEnabled
              + " args="
              + (original ? "[uri=" + args[0] + ", ...]" : describeQueryArgs(args)));
    } catch (Throwable ignored) {
    }
  }

  private static void logOpenResult(String source, Object result) {
    if (!shouldLog()) return;
    if (OPEN_RESULT_LOG_COUNT >= 96) return;
    OPEN_RESULT_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java open result source="
              + source
              + " class="
              + (result == null ? "null" : result.getClass().getName())
              + describeOpenResultDetail(result)
              + " n="
              + OPEN_RESULT_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  /**
   * 给出 open 结果的关键观测量：fd 号、声明长度与起始偏移。
   *
   * <p>排查图片加载失败时，只有 class 名无法区分「fd 从未产出」（open 阶段就失败） 与「fd 已产出但后续读取/解码失败」（open 正常，问题在数据面）。 长度异常（0
   * 或远小于图片体积）还能暴露 fd 指向了错误文件或被截断的文件。
   */
  private static String describeOpenResultDetail(Object result) {
    try {
      if (result instanceof ParcelFileDescriptor) {
        ParcelFileDescriptor pfd = (ParcelFileDescriptor) result;
        return " fd=" + pfd.getFd() + " len=" + pfd.getStatSize();
      }
      if (result instanceof AssetFileDescriptor) {
        AssetFileDescriptor afd = (AssetFileDescriptor) result;
        ParcelFileDescriptor pfd = afd.getParcelFileDescriptor();
        return " fd="
            + (pfd == null ? -1 : pfd.getFd())
            + " len="
            + afd.getLength()
            + " start="
            + afd.getStartOffset();
      }
    } catch (Throwable ignored) {
    }
    return "";
  }

  /**
   * 记录「原始 open 没有产出结果」。`failure == null` 表示原始调用返回了 null 而不是抛异常。
   *
   * <p>这条日志刻意不受 OPEN_RESULT_LOG_COUNT 之类的上限约束：它只在失败路径上产生，量很小；而一旦被
   * 上限截断就再也看不到失败原因——真机上排查时正是如此，普通请求在场景早期就把上限用完了。
   *
   * <p>同样刻意不受 shouldLog()（verbose 调试开关）约束：开关是进程内 AtomicBool， boot 早期 specialize 的进程可能因配置不可读而永久停在
   * false（实测反馈设备上 MediaProvider 进程整个生命周期静默，open 失败完全不可见）。失败日志是排查
   * 「图片加载不了」类问题的唯一线索，量又小（仅失败路径），必须始终落盘。
   */
  /**
   * 记录「映射 open 的准备工作抛异常」。这条日志不受 {@link #shouldLog()} 与任何计数上限约束：
   *
   * <p>它只在失败路径产生（量小），而一旦被吞掉，调用方只会看到「创建/打开媒体失败」，现场 没有任何指向真正原因的信息——真机排查时整条链路只剩一条 ENOENT。
   */
  private static void logMappedOpenPrepFailure(int callerUid, Throwable failure) {
    try {
      android.util.Log.w(
          "SRX",
          "java mapped open prep failed caller_uid="
              + callerUid
              + " kind="
              + describeFailure(failure));
    } catch (Throwable ignored) {
    }
  }

  private static void logOpenBackupFailure(int callerUid, Throwable failure) {
    try {
      android.util.Log.w(
          "SRX",
          "java open backup failure caller_uid="
              + callerUid
              + " kind="
              + (failure == null ? "null_result" : describeFailure(failure)));
    } catch (Throwable ignored) {
    }
  }

  private static void logOpenDelegate(String reason, String path, String mappedPath) {
    if (!shouldLog()) return;
    try {
      int count;
      if ("collection_uri_passthrough".equals(reason)) {
        count = COLLECTION_DELEGATE_LOG.next(android.os.SystemClock.elapsedRealtime());
        if (count == 0) return;
      } else {
        if (OPEN_DELEGATE_LOG_COUNT >= 96) return;
        count = ++OPEN_DELEGATE_LOG_COUNT;
      }
      android.util.Log.i(
          "SRX",
          "java open delegate reason="
              + reason
              + " from="
              + path
              + " to="
              + mappedPath
              + " n="
              + count);
    } catch (Throwable ignored) {
    }
  }

  private static void logMutationArgs(
      Hooker hooker,
      Object[] args,
      int callerUid,
      int callerPid,
      boolean patched,
      String pendingPath) {
    if (!shouldLog()) return;
    if (callerUid == android.os.Process.myUid()) return;
    if (MUTATION_LOG_COUNT >= 96) return;
    MUTATION_LOG_COUNT++;
    try {
      String targetSig =
          hooker != null && hooker.target instanceof Method
              ? describeMethod((Method) hooker.target)
              : "unknown";
      int uriIndex = pendingPath == null ? -1 : findMutationUriIndex(args);
      String decision =
          pendingPath == null
              ? ""
              : " pending_path="
                  + pendingPath
                  + (uriIndex < 0 ? "" : " key=" + callerResourceKey(args[uriIndex]));
      android.util.Log.i(
          "SRX",
          "java media mutation target="
              + targetSig
              + " caller_uid="
              + callerUid
              + " caller_pid="
              + callerPid
              + " patched="
              + patched
              + decision
              + " args="
              + describeQueryArgs(args));
    } catch (Throwable ignored) {
    }
  }

  /**
   * insert 之后立刻回读该行，确认它真的落进了 MediaStore。
   *
   * <p>背景：真机上「被 allowed_real_paths 放行的路径」做 MediaStore 创建时会失败，调用方只看到 `openFileDescriptor` 抛出 `No
   * item at &lt;uri&gt;`——也就是说紧随其后的那次回读找不到刚插入的行， 而插入侧原本没有任何检查，于是排查时只能看到下游的 open
   * 失败。这里只在**回读不到**时记一条： 量很小，也不设日志条数上限（上限在场景早期就会被普通请求用完）。
   */
  private static void probeInsertedMediaRow(
      android.content.ContentProvider provider, Object result, String mutationMethod) {
    if (!"insert".equals(mutationMethod)) return;
    if (!(result instanceof android.net.Uri)) return;
    android.net.Uri uri = (android.net.Uri) result;
    if (!String.valueOf(uri).startsWith("content://media/")) return;
    if (!isSingleItemMediaUri(uri)) return;
    String data = queryDataPath(provider, uri);
    if (data != null && data.length() > 0) return;
    if (!shouldLog()) return;
    try {
      // 再按「集合 + 显示名」查一次：单条 URI 查不到可能只是被可见性规则过滤，
      // 而集合查询能区分「行真的没落库」与「行在库里但这条调用方看不到」。
      android.util.Log.w(
          "SRX",
          "java media insert row unreadable uri="
              + uri
              + " collection="
              + describeCollectionRow(provider, uri));
    } catch (Throwable ignored) {
    }
  }

  /**
   * 在集合 URI 上按显示名反查该行，返回 `found`/`absent`/`error:<原因>`。
   *
   * <p>只服务上面的失败诊断：单条查询失败有两种截然不同的成因——行没落库，或行落库了但按当前 调用身份不可见，处置方式完全不同，必须能一眼分开。
   */
  private static String describeCollectionRow(
      android.content.ContentProvider provider, android.net.Uri uri) {
    if (provider == null || uri == null) return "no_provider";
    java.util.List<String> segments = uri.getPathSegments();
    if (segments.size() < 2) return "no_segments";
    // 去掉末尾的 item id，剩下的才是集合 URI（如 external/images/media）。
    StringBuilder collection = new StringBuilder("content://" + uri.getAuthority());
    for (int index = 0; index < segments.size() - 1; index++) {
      collection.append('/').append(segments.get(index));
    }
    android.database.Cursor cursor = null;
    try {
      cursor =
          provider.query(
              android.net.Uri.parse(collection.toString()),
              new String[] {"_id", "_display_name"},
              null,
              null,
              null);
      if (cursor == null) return "cursor_null";
      int count = cursor.getCount();
      return count > 0 ? ("found rows=" + count) : "absent rows=0";
    } catch (Throwable failure) {
      return "error:" + describeFailure(failure);
    } finally {
      if (cursor != null) {
        try {
          cursor.close();
        } catch (Throwable ignored) {
        }
      }
    }
  }

  private static void logMutationResult(Hooker hooker, Object result) {
    if (!shouldLog()) return;
    if (MUTATION_RESULT_LOG_COUNT >= 96) return;
    MUTATION_RESULT_LOG_COUNT++;
    try {
      String targetSig =
          hooker != null && hooker.target instanceof Method
              ? describeMethod((Method) hooker.target)
              : "unknown";
      android.util.Log.i(
          "SRX",
          "java media mutation result target="
              + targetSig
              + " result="
              + String.valueOf(result)
              + " class="
              + (result == null ? "null" : result.getClass().getName())
              + " n="
              + MUTATION_RESULT_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static void logMutationFailure(
      Hooker hooker, int callerUid, int callerPid, Throwable error) {
    if (!shouldLog()) return;
    if (MUTATION_FAILURE_LOG_COUNT >= 96) return;
    MUTATION_FAILURE_LOG_COUNT++;
    try {
      String targetSig =
          hooker != null && hooker.target instanceof Method
              ? describeMethod((Method) hooker.target)
              : "unknown";
      StringBuilder causeChain = new StringBuilder();
      java.util.IdentityHashMap<Throwable, Boolean> seen = new java.util.IdentityHashMap<>();
      Throwable cause = error;
      int depth = 0;
      while (cause != null && depth < 16 && !seen.containsKey(cause)) {
        seen.put(cause, Boolean.TRUE);
        if (depth > 0) causeChain.append(" <- ");
        causeChain
            .append(depth)
            .append(':')
            .append(cause.getClass().getName())
            .append('(')
            .append(String.valueOf(cause.getMessage()))
            .append(')');
        cause = cause.getCause();
        depth++;
      }
      if (cause != null) {
        causeChain.append(seen.containsKey(cause) ? " <- cycle" : " <- truncated");
      }
      android.util.Log.w(
          "SRX",
          "java media mutation failure target="
              + targetSig
              + " caller_uid="
              + callerUid
              + " caller_pid="
              + callerPid
              + " causes="
              + causeChain
              + " n="
              + MUTATION_FAILURE_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static Object[] unwrapArgs(Object[] args) {
    if (args == null || args.length == 0) return args;
    if (args.length == 1 && args[0] instanceof Object[]) return (Object[]) args[0];
    Object[] actual = new Object[args.length - 1];
    System.arraycopy(args, 1, actual, 0, actual.length);
    return actual;
  }

  private static final class ProjectionPatch {
    static final ProjectionPatch NONE = new ProjectionPatch(null);
    private static final Pattern FILE_ITEM_PATH =
        Pattern.compile("/[^/]+/(?:file|downloads|(?:images|audio|video)/media)/[0-9]+");
    private static final Pattern COLUMN_NAME = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");
    final String[] visibleColumns;

    private ProjectionPatch(String[] visibleColumns) {
      this.visibleColumns = visibleColumns;
    }

    static ProjectionPatch apply(Object[] rawArgs, Object[] actualArgs) {
      try {
        if (actualArgs == null || actualArgs.length < 2 || !(actualArgs[1] instanceof String[]))
          return NONE;
        String[] projection = (String[]) actualArgs[1];
        if (projection.length == 0
            || hasPathColumn(projection)
            || (!hasIdColumn(projection) && !isFileItemMetadata(actualArgs[0], projection))) {
          return NONE;
        }
        String[] patched = Arrays.copyOf(projection, projection.length + 1);
        patched[projection.length] = "_data";
        replaceActualArg(rawArgs, actualArgs, 1, patched);
        return new ProjectionPatch(projection);
      } catch (Throwable ignored) {
        return NONE;
      }
    }

    private static boolean isFileItemMetadata(Object target, String[] columns) {
      if (!(target instanceof android.net.Uri)) return false;
      android.net.Uri uri = (android.net.Uri) target;
      String path = uri.getEncodedPath();
      if (!"media".equals(uri.getAuthority())
          || path == null
          || !FILE_ITEM_PATH.matcher(path).matches()) {
        return false;
      }
      for (String column : columns) {
        if (column == null || !COLUMN_NAME.matcher(column).matches()) return false;
      }
      return true;
    }

    private static boolean hasPathColumn(String[] columns) {
      for (String column : columns) {
        if ("_data".equals(column) || "data".equalsIgnoreCase(column)) return true;
      }
      return false;
    }

    private static boolean hasIdColumn(String[] columns) {
      for (String column : columns) {
        if ("_id".equals(column)) return true;
      }
      return false;
    }
  }

  private static final class SelectionPatch {
    static void apply(Object[] rawArgs, Object[] actualArgs, int callerUid) {
      if (actualArgs == null) return;
      patchLegacySelection(rawArgs, actualArgs, callerUid);
      patchBundleSelection(rawArgs, actualArgs, callerUid);
    }

    private static void patchLegacySelection(Object[] rawArgs, Object[] actualArgs, int callerUid) {
      if (actualArgs.length < 4
          || !(actualArgs[2] instanceof String)
          || !(actualArgs[3] instanceof String[])) return;
      String selection = (String) actualArgs[2];
      String[] selectionArgs = (String[]) actualArgs[3];
      String[] patched = patchSelectionArgs(selection, selectionArgs, callerUid);
      String patchedSelection = patchInlineBucketIds(selection, callerUid);
      if (patched == selectionArgs && patchedSelection == selection) return;
      logSelectionPatch("legacy", callerUid, selection);
      if (patchedSelection != selection) {
        actualArgs[2] = patchedSelection;
        replaceActualArg(rawArgs, actualArgs, 2, patchedSelection);
      }
      if (patched != selectionArgs) {
        actualArgs[3] = patched;
        replaceActualArg(rawArgs, actualArgs, 3, patched);
      }
    }

    private static void patchBundleSelection(Object[] rawArgs, Object[] actualArgs, int callerUid) {
      for (int i = 0; i < actualArgs.length; i++) {
        Object arg = actualArgs[i];
        if (!(arg instanceof android.os.Bundle)) continue;
        android.os.Bundle bundle = (android.os.Bundle) arg;
        String selection = bundle.getString("android:query-arg-sql-selection");
        String[] selectionArgs = bundle.getStringArray("android:query-arg-sql-selection-args");
        String[] patched = patchSelectionArgs(selection, selectionArgs, callerUid);
        String patchedSelection = patchInlineBucketIds(selection, callerUid);
        if (patched == selectionArgs && patchedSelection == selection) continue;
        logSelectionPatch("bundle", callerUid, selection);
        android.os.Bundle clone = new android.os.Bundle(bundle);
        if (patchedSelection != selection)
          clone.putString("android:query-arg-sql-selection", patchedSelection);
        if (patched != selectionArgs)
          clone.putStringArray("android:query-arg-sql-selection-args", patched);
        actualArgs[i] = clone;
        replaceActualArg(rawArgs, actualArgs, i, clone);
      }
    }

    private static String patchInlineBucketIds(String selection, int callerUid) {
      if (selection == null
          || selection.length() == 0
          || !containsColumn(selection.toLowerCase(Locale.ROOT), "bucket_id")) return selection;
      String patched = patchInlineBucketIdEquals(selection, callerUid);
      patched = patchInlineBucketIdIn(patched, callerUid);
      return patched.equals(selection) ? selection : patched;
    }

    private static String patchInlineBucketIdEquals(String selection, int callerUid) {
      Matcher matcher = INLINE_BUCKET_ID_EQUALS.matcher(selection);
      StringBuffer out = null;
      while (matcher.find()) {
        String replacement = rewriteBucketIdValue(matcher.group(3), callerUid);
        if (replacement == null || replacement.equals(matcher.group(3))) continue;
        if (out == null) out = new StringBuffer(selection.length());
        matcher.appendReplacement(
            out,
            Matcher.quoteReplacement(
                matcher.group(1)
                    + nullToEmpty(matcher.group(2))
                    + replacement
                    + nullToEmpty(matcher.group(4))));
      }
      if (out == null) return selection;
      matcher.appendTail(out);
      return out.toString();
    }

    private static String patchInlineBucketIdIn(String selection, int callerUid) {
      Matcher matcher = INLINE_BUCKET_ID_IN.matcher(selection);
      StringBuffer out = null;
      while (matcher.find()) {
        String values = matcher.group(2);
        String patchedValues = patchInlineBucketIdList(values, callerUid);
        if (patchedValues == null || patchedValues.equals(values)) continue;
        if (out == null) out = new StringBuffer(selection.length());
        matcher.appendReplacement(
            out, Matcher.quoteReplacement(matcher.group(1) + patchedValues + matcher.group(3)));
      }
      if (out == null) return selection;
      matcher.appendTail(out);
      return out.toString();
    }

    private static String patchInlineBucketIdList(String values, int callerUid) {
      String[] parts = values.split(",", -1);
      String[] patched = null;
      for (int i = 0; i < parts.length; i++) {
        String raw = parts[i];
        String trimmed = raw.trim();
        String quote = "";
        String numeric = trimmed;
        if (trimmed.length() >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
          quote = "'";
          numeric = trimmed.substring(1, trimmed.length() - 1);
        }
        if (!isInteger(numeric)) continue;
        String replacement = rewriteBucketIdValue(numeric, callerUid);
        if (replacement == null || replacement.equals(numeric)) continue;
        if (patched == null) patched = parts.clone();
        int start = raw.indexOf(trimmed);
        String prefix = start > 0 ? raw.substring(0, start) : "";
        String suffix = start >= 0 ? raw.substring(start + trimmed.length()) : "";
        patched[i] = prefix + quote + replacement + quote + suffix;
      }
      if (patched == null) return values;
      StringBuilder sb = new StringBuilder(values.length());
      for (int i = 0; i < patched.length; i++) {
        if (i > 0) sb.append(',');
        sb.append(patched[i]);
      }
      return sb.toString();
    }

    private static String nullToEmpty(String value) {
      return value == null ? "" : value;
    }

    private static String[] patchSelectionArgs(
        String selection, String[] selectionArgs, int callerUid) {
      if (selection == null || selectionArgs == null || selectionArgs.length == 0)
        return selectionArgs;
      String normalized = selection.toLowerCase(Locale.ROOT);
      if (!mayReferenceMappedMediaPath(normalized)) return selectionArgs;
      ArrayList<String> columns = placeholderColumns(normalized, selectionArgs.length);
      String[] patched = null;
      patched = patchDirectorySelectionArgs(selectionArgs, columns, callerUid, patched);
      for (int i = 0; i < selectionArgs.length; i++) {
        String value = selectionArgs[i];
        String column = i < columns.size() ? columns.get(i) : null;
        String replacement = patchSelectionArg(normalized, column, value, callerUid);
        if (replacement == null || replacement.equals(value)) continue;
        if (patched == null) patched = selectionArgs.clone();
        patched[i] = replacement;
      }
      return patched == null ? selectionArgs : patched;
    }

    private static boolean mayReferenceMappedMediaPath(String selection) {
      return containsColumn(selection, "_data")
          || containsColumn(selection, "data")
          || containsColumn(selection, "relative_path")
          || containsColumn(selection, "primary_directory")
          || containsColumn(selection, "secondary_directory")
          || containsColumn(selection, "bucket_id");
    }

    private static String patchSelectionArg(
        String selection, String column, String value, int callerUid) {
      if (value == null || value.length() == 0) return null;
      if (("bucket_id".equals(column) || (column == null && selection.indexOf("bucket_id") >= 0))
          && isInteger(value)) {
        String mappedBucket = rewriteBucketIdValue(value, callerUid);
        if (mappedBucket != null) return mappedBucket;
      }
      if ("relative_path".equals(column) || (column == null && looksLikeRelativePath(value))) {
        String mappedRelative = rewriteRelativePathValue(value, callerUid);
        if (mappedRelative != null) return mappedRelative;
      }
      if (column != null && !"data".equals(column) && !"_data".equals(column)) return null;
      String mappedPath = rewriteStoragePathForValues(value, callerUid);
      return mappedPath != null && !mappedPath.equals(value) ? mappedPath : null;
    }

    private static ArrayList<String> placeholderColumns(String selection, int argCount) {
      ArrayList<String> columns = new ArrayList<>();
      int cursor = 0;
      while (columns.size() < argCount) {
        int question = selection.indexOf('?', cursor);
        if (question < 0) break;
        columns.add(nearestSelectionColumn(selection, question));
        cursor = question + 1;
      }
      return columns;
    }

    private static String nearestSelectionColumn(String selection, int questionIndex) {
      String[] candidates = {
        "relative_path", "primary_directory", "secondary_directory",
        "bucket_id", "_data", "data"
      };
      int clauseStart = selectionClauseStart(selection, questionIndex);
      String best = null;
      int bestIndex = -1;
      for (String candidate : candidates) {
        int idx = lastColumnIndexBefore(selection, candidate, questionIndex);
        if (idx >= clauseStart && idx > bestIndex) {
          best = candidate;
          bestIndex = idx;
        }
      }
      return best;
    }

    private static int selectionClauseStart(String selection, int questionIndex) {
      int start =
          Math.max(
              Math.max(
                  selection.lastIndexOf(" and ", questionIndex),
                  selection.lastIndexOf(" or ", questionIndex)),
              Math.max(
                  selection.lastIndexOf('(', questionIndex),
                  selection.lastIndexOf(',', questionIndex)));
      return start < 0 ? 0 : start + 1;
    }

    private static boolean containsColumn(String selection, String column) {
      return lastColumnIndexBefore(selection, column, selection.length()) >= 0;
    }

    private static int lastColumnIndexBefore(String selection, String column, int beforeIndex) {
      int searchFrom = Math.min(beforeIndex, selection.length());
      while (searchFrom >= 0) {
        int idx = selection.lastIndexOf(column, searchFrom);
        if (idx < 0) return -1;
        int end = idx + column.length();
        if (isColumnBoundary(selection, idx - 1) && isColumnBoundary(selection, end)) return idx;
        searchFrom = idx - 1;
      }
      return -1;
    }

    private static boolean isColumnBoundary(String value, int index) {
      if (index < 0 || index >= value.length()) return true;
      char c = value.charAt(index);
      return !(c == '_' || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'));
    }

    private static String[] patchDirectorySelectionArgs(
        String[] selectionArgs, ArrayList<String> columns, int callerUid, String[] patched) {
      int primaryIndex = -1;
      int secondaryIndex = -1;
      for (int i = 0; i < columns.size() && i < selectionArgs.length; i++) {
        String column = columns.get(i);
        if ("primary_directory".equals(column)) primaryIndex = i;
        else if ("secondary_directory".equals(column)) secondaryIndex = i;
      }
      if (primaryIndex < 0 || secondaryIndex < 0) return patched;
      String primary = selectionArgs[primaryIndex];
      String secondary = selectionArgs[secondaryIndex];
      if (primary == null || primary.length() == 0 || secondary == null || secondary.length() == 0)
        return patched;
      String mappedRelative = rewriteRelativePathValue(primary + "/" + secondary + "/", callerUid);
      if (mappedRelative == null) return patched;
      String normalized = normalizeRelativePathValue(mappedRelative);
      int slash = normalized.indexOf('/');
      if (slash < 0) return patched;
      String mappedPrimary = normalized.substring(0, slash);
      String mappedSecondary = normalized.substring(slash + 1);
      if (mappedPrimary.equals(primary) && mappedSecondary.equals(secondary)) return patched;
      if (patched == null) patched = selectionArgs.clone();
      patched[primaryIndex] = mappedPrimary;
      patched[secondaryIndex] = mappedSecondary;
      return patched;
    }

    private static boolean isInteger(String value) {
      int start = value.startsWith("-") ? 1 : 0;
      if (start >= value.length()) return false;
      for (int i = start; i < value.length(); i++) {
        char c = value.charAt(i);
        if (c < '0' || c > '9') return false;
      }
      return true;
    }

    private static boolean looksLikeRelativePath(String value) {
      if (value.indexOf('/') < 0) return false;
      if (value.startsWith("/storage/")
          || value.startsWith("/mnt/")
          || value.startsWith("/data/")
          || value.startsWith("file://")) return false;
      return true;
    }

    private static String rewriteRelativePathValue(String value, int callerUid) {
      String normalized = normalizeRelativePathValue(value);
      if (normalized.length() == 0) return null;
      String probePath = buildMediaStoreProbePath(normalized, ".srx_probe", callerUid);
      String mappedPath = rewriteStoragePathForValues(probePath, callerUid);
      String mappedRelative = relativePathFromStoragePath(mappedPath, callerUid);
      if (mappedRelative == null) return null;
      if (normalizeRelativePathValue(mappedRelative).equals(normalized)) return null;
      return mappedRelative;
    }

    private static String rewriteBucketIdValue(String value, int callerUid) {
      String recent = lookupRecentBucketIdRewrite(callerUid, value);
      if (recent != null) return recent;
      try {
        String mapped = rewriteMediaStoreBucketId(value, callerUid);
        rememberBucketIdRewrite(callerUid, value, mapped);
        return mapped;
      } catch (Throwable ignored) {
        return null;
      }
    }

    private static void logSelectionPatch(String kind, int callerUid, String selection) {
      if (!shouldLog()) return;
      try {
        android.util.Log.i(
            "SRX",
            "java query selection patch kind="
                + kind
                + " caller_uid="
                + callerUid
                + " selection="
                + selection);
      } catch (Throwable ignored) {
      }
    }
  }

  private static void rememberBucketIdRewrite(
      int callerUid, String displayBucketId, String realBucketId) {
    if (callerUid < 0 || displayBucketId == null || realBucketId == null) return;
    displayBucketId = displayBucketId.trim();
    realBucketId = realBucketId.trim();
    if (displayBucketId.length() == 0
        || realBucketId.length() == 0
        || displayBucketId.equals(realBucketId)) return;
    String key = bucketIdRewriteKey(callerUid, displayBucketId);
    synchronized (RECENT_BUCKET_ID_REWRITES) {
      // 逐条淘汰最旧记录，不整表清空：清空会让此前已改写的相册分组键全部失效，
      // 相册分组会突然回退到真实目录桶。
      while (RECENT_BUCKET_ID_REWRITES.size() >= MAX_RECENT_BUCKET_ID_REWRITES
          && !RECENT_BUCKET_ID_REWRITES.containsKey(key)) {
        Iterator<String> oldest = RECENT_BUCKET_ID_REWRITES.keySet().iterator();
        if (!oldest.hasNext()) break;
        oldest.next();
        oldest.remove();
      }
      RECENT_BUCKET_ID_REWRITES.put(key, realBucketId);
    }
    logBucketIdRewrite("remember", callerUid, displayBucketId, realBucketId);
  }

  private static String lookupRecentBucketIdRewrite(int callerUid, String displayBucketId) {
    if (callerUid < 0 || displayBucketId == null) return null;
    displayBucketId = displayBucketId.trim();
    if (displayBucketId.length() == 0) return null;
    String realBucketId;
    synchronized (RECENT_BUCKET_ID_REWRITES) {
      realBucketId = RECENT_BUCKET_ID_REWRITES.get(bucketIdRewriteKey(callerUid, displayBucketId));
    }
    if (realBucketId != null) logBucketIdRewrite("hit", callerUid, displayBucketId, realBucketId);
    return realBucketId;
  }

  private static String bucketIdRewriteKey(int callerUid, String displayBucketId) {
    return callerUid + ":" + displayBucketId;
  }

  private static void logBucketIdRewrite(
      String stage, int callerUid, String displayBucketId, String realBucketId) {
    if (!shouldLog()) return;
    if (callerUid == android.os.Process.myUid()) return;
    if (BUCKET_ID_REWRITE_LOG_COUNT >= 96) return;
    BUCKET_ID_REWRITE_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java bucket_id_rewrite "
              + stage
              + " caller_uid="
              + callerUid
              + " display="
              + displayBucketId
              + " real="
              + realBucketId
              + " n="
              + BUCKET_ID_REWRITE_LOG_COUNT);
    } catch (Throwable ignored) {
    }
  }

  private static boolean isSingleItemQuery(Object[] args) {
    try {
      if (args == null || args.length == 0 || !(args[0] instanceof android.net.Uri)) return false;
      android.net.Uri uri = (android.net.Uri) args[0];
      String last = uri.getLastPathSegment();
      if (last != null && last.length() > 0 && isAllDigits(last)) return true;
      return hasSingleIdSelection(args);
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static boolean isSingleItemMediaUri(android.net.Uri uri) {
    if (uri == null) return false;
    String last = uri.getLastPathSegment();
    return last != null && last.length() > 0 && isAllDigits(last);
  }

  private static boolean isAllDigits(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private static boolean hasSingleIdSelection(Object[] args) {
    for (int i = 0; i < args.length; i++) {
      Object arg = args[i];
      if (arg instanceof String && isIdSelection((String) arg)) {
        if (i + 1 >= args.length || args[i + 1] == null) return true;
        if (args[i + 1] instanceof String[]) return isSingleIdSelectionArgs((String[]) args[i + 1]);
      } else if (arg instanceof android.os.Bundle
          && isSingleIdSelectionBundle((android.os.Bundle) arg)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isIdSelection(String selection) {
    if (selection == null) return false;
    String value = compactSqlSelection(selection).toLowerCase(Locale.ROOT);
    return "_id=?".equals(value)
        || "_id=?1".equals(value)
        || (value.startsWith("_id=") && isSingleIdOperand(value.substring(4)))
        || (value.startsWith("_idin(")
            && value.endsWith(")")
            && isSingleIdOperand(value.substring(6, value.length() - 1)));
  }

  private static String compactSqlSelection(String selection) {
    StringBuilder sb = new StringBuilder(selection.length());
    for (int i = 0; i < selection.length(); i++) {
      char c = selection.charAt(i);
      if (!Character.isWhitespace(c)) sb.append(c);
    }
    return sb.toString();
  }

  private static boolean isSingleIdOperand(String value) {
    if (value == null || value.length() == 0 || value.indexOf(',') >= 0) return false;
    if (isIntegerText(value)) return true;
    if (value.charAt(0) != '?') return false;
    if (value.length() == 1) return true;
    for (int i = 1; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private static boolean isIntegerText(String value) {
    int start = value.startsWith("-") ? 1 : 0;
    if (start >= value.length()) return false;
    for (int i = start; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private static boolean isSingleIdSelectionBundle(android.os.Bundle bundle) {
    if (bundle == null) return false;
    String selection = bundle.getString("android:query-arg-sql-selection");
    if (!isIdSelection(selection)) return false;
    String[] args = bundle.getStringArray("android:query-arg-sql-selection-args");
    return isSingleIdSelectionArgs(args);
  }

  private static boolean isSingleIdSelectionArgs(String[] args) {
    if (args == null || args.length == 0) return true;
    if (args.length != 1 || args[0] == null) return false;
    return isSingleIdOperand(compactSqlSelection(args[0]));
  }

  private static String describeQueryArgs(Object[] args) {
    if (args == null) return "null";
    StringBuilder sb = new StringBuilder();
    sb.append('[');
    for (int i = 0; i < args.length; i++) {
      if (i > 0) sb.append(", ");
      Object arg = args[i];
      if (arg instanceof android.net.Uri) {
        sb.append("uri=").append(String.valueOf(arg));
      } else if (arg instanceof String) {
        sb.append("String=").append(String.valueOf(arg));
      } else if (arg instanceof String[]) {
        sb.append("String[]").append(Arrays.toString((String[]) arg));
      } else if (arg instanceof android.os.Bundle) {
        sb.append("Bundle").append(describeBundle((android.os.Bundle) arg));
      } else if (arg instanceof ContentValues) {
        sb.append("ContentValues").append(describeContentValues((ContentValues) arg));
      } else if (arg instanceof ContentValues[]) {
        ContentValues[] values = (ContentValues[]) arg;
        sb.append("ContentValues[](").append(values.length).append(')');
        if (values.length > 0) sb.append(describeContentValues(values[0]));
      } else if (arg == null) {
        sb.append("null");
      } else {
        sb.append(arg.getClass().getName());
      }
    }
    sb.append(']');
    return sb.toString();
  }

  private static String describeContentValues(ContentValues values) {
    if (values == null) return "null";
    StringBuilder sb = new StringBuilder();
    sb.append('{');
    boolean first = true;
    String[] keys = {
      "_data", "data", "relative_path", "_display_name", "display_name",
      "mime_type", "_size", "size", "is_pending", "date_expires",
      "primary_directory", "secondary_directory"
    };
    for (String key : keys) {
      if (!values.containsKey(key)) continue;
      if (!first) sb.append(", ");
      first = false;
      sb.append(key).append('=').append(values.getAsString(key));
    }
    if (!first) sb.append(", ");
    sb.append("size=").append(values.size()).append('}');
    return sb.toString();
  }

  private static String describeBundle(android.os.Bundle bundle) {
    if (bundle == null) return "null";
    StringBuilder sb = new StringBuilder();
    sb.append('{');
    boolean first = true;
    try {
      for (String key : bundle.keySet()) {
        if (!first) sb.append(", ");
        first = false;
        Object value = bundle.get(key);
        sb.append(key).append('=');
        if (value instanceof String[]) {
          sb.append(Arrays.toString((String[]) value));
        } else {
          sb.append(String.valueOf(value));
        }
      }
    } catch (Throwable t) {
      if (!first) sb.append(", ");
      sb.append("error=").append(t.getClass().getName());
    }
    sb.append('}');
    return sb.toString();
  }

  private static int WRAP_TIMING_LOG_COUNT = 0;
  private static int WRAP_SLOW_TIMING_LOG_COUNT = 0;

  private static void logCursor(
      String stage, Cursor cursor, int pathColumn, int before, int after, int callerUid) {
    if (!shouldLog()) return;
    if (callerUid == android.os.Process.myUid()) return;
    if (CURSOR_LOG_COUNT >= 64) return;
    CURSOR_LOG_COUNT++;
    try {
      android.util.Log.i(
          "SRX",
          "java cursor stage="
              + stage
              + " caller_uid="
              + callerUid
              + " class="
              + cursor.getClass().getName()
              + " count="
              + before
              + " after="
              + after
              + " pathColumn="
              + pathColumn
              + " columns="
              + Arrays.toString(cursor.getColumnNames()));
    } catch (Throwable ignored) {
    }
  }

  private static void logFilter(String reason, long id, int callerUid) {
    if (!shouldLog()) return;
    if (callerUid == android.os.Process.myUid()) return;
    if (FILTER_LOG_COUNT >= 64) return;
    FILTER_LOG_COUNT++;
    try {
      android.util.Log.i("SRX", "java cursor " + reason + " caller_uid=" + callerUid + " id=" + id);
    } catch (Throwable ignored) {
    }
  }

  private static final class FilteringCursor extends AbstractCursor {
    private final Cursor base;
    private final int[] rows;
    private final String[] rewrites;
    private final String[] relativeRewrites;
    private final String[] bucketIdRewrites;
    private final int pathColumn;
    private final int relativePathColumn;
    private final int bucketIdColumn;
    private final String[] visibleColumns;
    private final int baseRowCount;

    private FilteringCursor(
        Cursor base,
        int baseRowCount,
        int[] rows,
        String[] rewrites,
        int pathColumn,
        String[] relativeRewrites,
        int relativePathColumn,
        String[] bucketIdRewrites,
        int bucketIdColumn,
        String[] visibleColumns) {
      this.base = base;
      this.rows = rows;
      this.rewrites = rewrites;
      this.relativeRewrites = relativeRewrites;
      this.bucketIdRewrites = bucketIdRewrites;
      this.pathColumn = pathColumn;
      this.relativePathColumn = relativePathColumn;
      this.bucketIdColumn = bucketIdColumn;
      this.visibleColumns = visibleColumns;
      this.baseRowCount = baseRowCount;
    }

    static Cursor wrap(
        Cursor base,
        int callerUid,
        String[] visibleColumns,
        boolean allowMissingMappedTarget,
        Object[] queryArgs) {
      if (base == null || base.isClosed()) return base;
      String[] names = base.getColumnNames();
      int pathColumn = findPathColumn(names);
      int idColumn = names == null ? -1 : Arrays.asList(names).indexOf("_id");
      int relativePathColumn = findColumnIgnoreCase(names, "relative_path");
      int bucketIdColumn = findColumnIgnoreCase(names, "bucket_id");
      int bucketNameColumn = findColumnIgnoreCase(names, "bucket_display_name");
      int count;
      try {
        count = base.getCount();
      } catch (RuntimeException failure) {
        if (visibleColumns == null) return base;
        base.close();
        throw failure;
      }
      logCursor("wrap", base, pathColumn, count, count, callerUid);
      if (count <= 0) {
        if (visibleColumns == null) return base;
        return new FilteringCursor(
            base, count, new int[0], null, -1, null, -1, null, -1, visibleColumns);
      }
      // issue #7：TIM 冷启动选图空屏 3-4 秒——需要把「一次 MediaStore 查询的逐行
      // 过滤总耗时」直接记进日志，与 native 侧 filter_path 的单行均值互相印证。
      // 慢查询（>200ms）必然落一条；快查询按 1/64 采样，避免热路径日志噪声。
      long filterStartedMs = android.os.SystemClock.elapsedRealtime();
      boolean slowQuery = false;
      if (pathColumn < 0 && relativePathColumn < 0 && idColumn < 0 && bucketIdColumn < 0) {
        return wrapOpaqueAggregateIfHidden(base, callerUid, count, visibleColumns);
      }

      int[] visibleRows = null;
      int kept = 0;
      String[] rewrites = null;
      String[] relativeRewrites = null;
      String[] bucketIdRewrites = null;
      boolean hideOpaqueRows =
          pathColumn < 0
              && relativePathColumn < 0
              && bucketIdColumn < 0
              && isAnyPublicMediaRootHidden(callerUid);
      int recordedQueryPaths = 0;
      int oldPosition = base.getPosition();
      try {
        base.moveToPosition(-1);
        while (base.moveToNext()) {
          int row = base.getPosition();
          long id = readId(base, idColumn);
          if (pathColumn >= 0) {
            String path = base.getString(pathColumn);
            // 整行判定收敛到一次原生调用：改写、隐藏判定与两次存在性校验都在
            // 同一次调用里完成，行循环不再逐行跨 JNI 多次。
            String rewritten =
                path == null ? null : cursorRowAction(path, callerUid, allowMissingMappedTarget);
            if ((path == null && visibleColumns != null)
                || (rewritten != null && rewritten.length() == 0)) {
              logFilter("filter", id, callerUid);
              continue;
            }
            if (shouldLog() && path != null) {
              verifyCursorRowAction(path, rewritten, callerUid, allowMissingMappedTarget);
            }
            if (rewritten != null && !rewritten.equals(path)) {
              logFilter("rewrite", id, callerUid);
              logKeptRow("rewrite", id, callerUid, path, rewritten, base, bucketIdColumn);
              if (rewrites == null) rewrites = new String[count];
              rewrites[row] = rewritten;
              if (relativePathColumn >= 0) {
                String relative = relativePathFromStoragePath(rewritten, callerUid);
                if (relative != null) {
                  if (relativeRewrites == null) relativeRewrites = new String[count];
                  relativeRewrites[row] = relative;
                }
              }
              if (bucketIdColumn >= 0) {
                String bucketId = bucketIdFromStoragePath(rewritten, callerUid);
                if (bucketId != null) {
                  if (bucketIdRewrites == null) bucketIdRewrites = new String[count];
                  bucketIdRewrites[row] = bucketId;
                  rememberBucketIdRewrite(callerUid, bucketId, readString(base, bucketIdColumn));
                }
              }
            }
            logKeptRow("plain", id, callerUid, path, rewritten, base, bucketIdColumn);
            recordedQueryPaths =
                recordQueryAccessPaths(path, rewritten, callerUid, recordedQueryPaths);
            visibleRows = appendVisibleRow(visibleRows, count, kept++, row);
            continue;
          }
          if (relativePathColumn >= 0) {
            String probePath = relativePathProbePath(base, relativePathColumn, callerUid);
            if (probePath != null) {
              String rewrittenProbe = filterPath(probePath, callerUid);
              if (HIDDEN_ROW_SENTINEL.equals(rewrittenProbe)
                  || (rewrittenProbe != null && rewrittenProbe.length() == 0)) {
                logFilter("filter_relative", id, callerUid);
                continue;
              }
              if (rewrittenProbe != null && !rewrittenProbe.equals(probePath)) {
                String relative = relativePathFromStoragePath(rewrittenProbe, callerUid);
                if (relative != null) {
                  if (relativeRewrites == null) relativeRewrites = new String[count];
                  relativeRewrites[row] = relative;
                  if (bucketIdColumn >= 0) {
                    String bucketId = bucketIdFromRelativePath(relative, callerUid);
                    if (bucketId != null) {
                      if (bucketIdRewrites == null) bucketIdRewrites = new String[count];
                      bucketIdRewrites[row] = bucketId;
                      rememberBucketIdRewrite(
                          callerUid, bucketId, readString(base, bucketIdColumn));
                    }
                  }
                }
              }
            }
            visibleRows = appendVisibleRow(visibleRows, count, kept++, row);
            continue;
          }
          String aggregateRootPath =
              aggregateProbePath(base, callerUid, bucketIdColumn, bucketNameColumn);
          if ((aggregateRootPath != null && isHiddenPath(aggregateRootPath, callerUid))
              || (aggregateRootPath == null && hideOpaqueRows)) {
            logFilter("filter_opaque", id, callerUid);
            continue;
          }
          if (bucketIdColumn >= 0 && aggregateRootPath != null) {
            String rewrittenProbe = filterPath(aggregateRootPath, callerUid);
            if (rewrittenProbe != null && !rewrittenProbe.equals(aggregateRootPath)) {
              String bucketId = bucketIdFromStoragePath(rewrittenProbe, callerUid);
              if (bucketId != null) {
                if (bucketIdRewrites == null) bucketIdRewrites = new String[count];
                bucketIdRewrites[row] = bucketId;
                rememberBucketIdRewrite(callerUid, bucketId, readString(base, bucketIdColumn));
              }
            }
          }
          visibleRows = appendVisibleRow(visibleRows, count, kept++, row);
        }
      } catch (Throwable failure) {
        if (visibleColumns != null) {
          base.close();
          throw failure;
        }
        return base;
      } finally {
        try {
          base.moveToPosition(oldPosition);
        } catch (Throwable ignored) {
        }
        long filterCostMs = android.os.SystemClock.elapsedRealtime() - filterStartedMs;
        slowQuery = filterCostMs > 200;
        // 慢查询（>200ms）不受 verbose 开关约束，但每进程最多 32 条；常规耗时样本只在
        // verbose 下记录前 64 条。此前慢查询会把常规计数清零，慢查询频繁时日志没有上限。
        boolean logTiming;
        if (slowQuery) {
          logTiming = WRAP_SLOW_TIMING_LOG_COUNT < 32;
          if (logTiming) WRAP_SLOW_TIMING_LOG_COUNT++;
        } else {
          logTiming = WRAP_TIMING_LOG_COUNT < 64 && shouldLog();
          if (logTiming) WRAP_TIMING_LOG_COUNT++;
        }
        if (logTiming) {
          android.util.Log.i(
              "SRX",
              "java cursor timing caller_uid="
                  + callerUid
                  + " rows="
                  + count
                  + " visible="
                  + kept
                  + " cost_ms="
                  + filterCostMs);
        }
      }

      logCursor("scan", base, pathColumn, count, kept, callerUid);
      logQueryKeep(
          queryArgs,
          base,
          callerUid,
          count,
          kept,
          pathColumn,
          relativePathColumn,
          bucketIdColumn,
          idColumn,
          allowMissingMappedTarget);
      if (kept == count
          && rewrites == null
          && relativeRewrites == null
          && bucketIdRewrites == null
          && visibleColumns == null) {
        return base;
      }
      int[] rows = null;
      if (kept != count) {
        if (visibleRows != null) rows = Arrays.copyOf(visibleRows, kept);
        else {
          rows = new int[kept];
          for (int i = 0; i < kept; i++) rows[i] = i;
        }
      }
      return new FilteringCursor(
          base,
          count,
          rows,
          rewrites,
          pathColumn,
          relativeRewrites,
          relativePathColumn,
          bucketIdRewrites,
          bucketIdColumn,
          visibleColumns);
    }

    private static int[] appendVisibleRow(int[] rows, int count, int kept, int row) {
      if (rows == null && kept != row) {
        rows = new int[count];
        for (int i = 0; i < kept; i++) rows[i] = i;
      }
      if (rows != null) rows[kept] = row;
      return rows;
    }

    private static int recordQueryAccessPaths(
        String path, String rewritten, int callerUid, int recorded) {
      if (callerUid == android.os.Process.myUid()) return recorded;
      recorded = recordQueryAccessPathIfNeeded(path, callerUid, recorded);
      if (rewritten != null && !rewritten.equals(path)) {
        recorded = recordQueryAccessPathIfNeeded(rewritten, callerUid, recorded);
      }
      return recorded;
    }

    private static int recordQueryAccessPathIfNeeded(String path, int callerUid, int recorded) {
      if (recorded >= MAX_QUERY_PATH_RECORDS || path == null || path.length() == 0) {
        return recorded;
      }
      try {
        recordQueryAccessPath(path, callerUid);
        return recorded + 1;
      } catch (Throwable ignored) {
        return recorded;
      }
    }

    private static void logQueryKeep(
        Object[] queryArgs,
        Cursor cursor,
        int callerUid,
        int before,
        int after,
        int pathColumn,
        int relativePathColumn,
        int bucketIdColumn,
        int idColumn,
        boolean allowMissingMappedTarget) {
      if (!shouldLog()) return;
      if (callerUid == android.os.Process.myUid()) return;
      if (after <= 0) return;
      if (QUERY_KEEP_LOG_COUNT >= 48) return;
      QUERY_KEEP_LOG_COUNT++;
      try {
        android.util.Log.i(
            "SRX",
            "java query_keep caller_uid="
                + callerUid
                + " before="
                + before
                + " after="
                + after
                + " allow_missing="
                + allowMissingMappedTarget
                + " pathColumn="
                + pathColumn
                + " relativePathColumn="
                + relativePathColumn
                + " bucketIdColumn="
                + bucketIdColumn
                + " idColumn="
                + idColumn
                + " columns="
                + Arrays.toString(cursor.getColumnNames())
                + " args="
                + describeQueryArgs(queryArgs));
      } catch (Throwable ignored) {
      }
    }

    private static void logKeptRow(
        String reason,
        long id,
        int callerUid,
        String path,
        String rewritten,
        Cursor cursor,
        int bucketIdColumn) {
      if (!shouldLog()) return;
      if (callerUid == android.os.Process.myUid()) return;
      if (KEPT_ROW_LOG_COUNT >= 96) return;
      KEPT_ROW_LOG_COUNT++;
      try {
        android.util.Log.i(
            "SRX",
            "java cursor keep_"
                + reason
                + " caller_uid="
                + callerUid
                + " id="
                + id
                + " bucket_id="
                + readString(cursor, bucketIdColumn)
                + " path="
                + path
                + " rewritten="
                + rewritten
                + " n="
                + KEPT_ROW_LOG_COUNT);
      } catch (Throwable ignored) {
      }
    }

    private static int findPathColumn(String[] names) {
      if (names == null) return -1;
      int fallback = -1;
      for (int i = 0; i < names.length; i++) {
        String name = names[i];
        if ("_data".equals(name)) return i;
        if ("data".equalsIgnoreCase(name)) fallback = i;
      }
      return fallback;
    }

    private static int findColumnIgnoreCase(String[] names, String target) {
      if (names == null || target == null) return -1;
      for (int i = 0; i < names.length; i++) {
        if (target.equalsIgnoreCase(names[i])) return i;
      }
      return -1;
    }

    private static Cursor wrapOpaqueAggregateIfHidden(
        Cursor base, int callerUid, int count, String[] visibleColumns) {
      if (visibleColumns == null && !isAnyPublicMediaRootHidden(callerUid)) return base;
      logFilter("filter_opaque_all", -1, callerUid);
      return new FilteringCursor(
          base, count, new int[0], null, -1, null, -1, null, -1, visibleColumns);
    }

    private static String aggregateProbePath(
        Cursor cursor, int callerUid, int bucketIdColumn, int bucketNameColumn) {
      if (bucketIdColumn < 0) return null;
      long bucketId = readLong(cursor, bucketIdColumn, Long.MIN_VALUE);
      String bucketName = readString(cursor, bucketNameColumn);
      if (bucketId == Long.MIN_VALUE) return null;
      String path = bucketProbePath(bucketId, bucketName, callerUid);
      logBucketProbe(bucketId, bucketName, callerUid, path);
      return path;
    }

    private static String bucketProbePath(long bucketId, String bucketName, int callerUid) {
      int userId = userIdFromUid(callerUid);
      if (userId < 0) return null;
      String storageRoot = "/storage/emulated/" + userId;
      ArrayList<String> candidates = bucketProbeCandidates(bucketName, callerUid);
      for (String relative : candidates) {
        String path = storageRoot + "/" + normalizeRelativePath(relative);
        if (path.toLowerCase(Locale.ROOT).hashCode() == (int) bucketId) return path + "/.srx_probe";
      }
      return null;
    }

    private static ArrayList<String> bucketProbeCandidates(String bucketName, int callerUid) {
      ArrayList<String> candidates = new ArrayList<>();
      String normalizedName = normalizeRelativePath(bucketName);
      for (String root : PUBLIC_MEDIA_ROOTS) {
        candidates.add(root);
        if (normalizedName.length() > 0) candidates.add(root + "/" + normalizedName);
      }
      return candidates;
    }

    private static void logBucketProbe(
        long bucketId, String bucketName, int callerUid, String path) {
      if (!shouldLog()) return;
      if (callerUid == android.os.Process.myUid()) return;
      if (BUCKET_PROBE_LOG_COUNT >= 96) return;
      String name = bucketName == null ? "" : bucketName;
      BUCKET_PROBE_LOG_COUNT++;
      try {
        android.util.Log.i(
            "SRX",
            "java bucket probe caller_uid="
                + callerUid
                + " bucket_id="
                + bucketId
                + " bucket_name="
                + name
                + " path="
                + path
                + " n="
                + BUCKET_PROBE_LOG_COUNT);
      } catch (Throwable ignored) {
      }
    }

    private static String relativePathProbePath(
        Cursor cursor, int relativePathColumn, int callerUid) {
      String relativePath = readString(cursor, relativePathColumn);
      if (relativePath == null || relativePath.length() == 0) return null;
      int userId = userIdFromUid(callerUid);
      if (userId < 0) return null;
      return "/storage/emulated/"
          + userId
          + "/"
          + normalizeRelativePath(relativePath)
          + "/.srx_probe";
    }

    private static String bucketIdFromStoragePath(String path, int callerUid) {
      String relative = relativePathFromStoragePath(path, callerUid);
      return bucketIdFromRelativePath(relative, callerUid);
    }

    private static String bucketIdFromRelativePath(String relativePath, int callerUid) {
      if (relativePath == null || relativePath.length() == 0) return null;
      int userId = userIdFromUid(callerUid);
      if (userId < 0) return null;
      String path = "/storage/emulated/" + userId + "/" + normalizeRelativePath(relativePath);
      return String.valueOf(path.toLowerCase(Locale.ROOT).hashCode());
    }

    private static boolean isAnyPublicMediaRootHidden(int callerUid) {
      int userId = userIdFromUid(callerUid);
      if (userId < 0) return false;
      for (String root : PUBLIC_MEDIA_ROOTS) {
        String probePath = "/storage/emulated/" + userId + "/" + root + "/.srx_probe";
        if (isHiddenPath(probePath, callerUid)) return true;
      }
      return false;
    }

    private static boolean isHiddenPath(String path, int callerUid) {
      if (path == null || path.length() == 0) return false;
      String rewritten = filterPath(path, callerUid);
      return HIDDEN_ROW_SENTINEL.equals(rewritten)
          || (rewritten != null && rewritten.length() == 0)
          || ((rewritten == null || rewritten.equals(path))
              && isHiddenByCallerVisibility(path, callerUid));
    }

    private static boolean isHiddenByCallerVisibility(String path, int callerUid) {
      if (path == null || path.length() == 0) return false;
      try {
        return shouldHideCursorPath(path, callerUid);
      } catch (Throwable ignored) {
        return false;
      }
    }

    private static boolean storagePathExists(String path) {
      return pathExistsBySyscall(path);
    }

    private static boolean storagePathExistsForCaller(String path, int callerUid) {
      if (pathExistsForCursorRow(path)) return true;
      try {
        String mappedPath = resolveOpenPath(path, callerUid);
        return mappedPath != null && mappedPath.length() > 0 && storagePathExists(mappedPath);
      } catch (Throwable ignored) {
        return false;
      }
    }

    /** 差分校验：详细日志时用旧序列复核，只记录不参与决策。 */
    private static void verifyCursorRowAction(
        String path, String action, int callerUid, boolean allowMissingMappedTarget) {
      try {
        String legacy = legacyCursorRowAction(path, callerUid, allowMissingMappedTarget);
        boolean same = legacy == null ? action == null : legacy.equals(action);
        if (!same) {
          android.util.Log.w(
              "SRX",
              "cursor row action mismatch path="
                  + path
                  + " native="
                  + action
                  + " legacy="
                  + legacy);
        }
      } catch (Throwable ignored) {
      }
    }

    private static String legacyCursorRowAction(
        String path, int callerUid, boolean allowMissingMappedTarget) {
      String rewritten = filterPath(path, callerUid);
      if (HIDDEN_ROW_SENTINEL.equals(rewritten) || (rewritten != null && rewritten.length() == 0)) {
        return "";
      }
      if ((rewritten == null || rewritten.equals(path))
          && isHiddenByCallerVisibility(path, callerUid)) {
        return "";
      }
      if (!allowMissingMappedTarget
          && !isMediaStorePendingPath(path)
          && !storagePathExistsForCaller(path, callerUid)) {
        return "";
      }
      if (rewritten != null && !rewritten.equals(path)) {
        if (!allowMissingMappedTarget) {
          boolean rewrittenExists = storagePathExistsForCaller(rewritten, callerUid);
          boolean mappingViewRewrite = isMappingViewRewrite(path, rewritten, callerUid);
          if (!rewrittenExists && !mappingViewRewrite && !isMediaStorePendingPath(path)) {
            return "";
          }
        }
        return rewritten;
      }
      return null;
    }

    private static boolean isMappingViewRewrite(
        String originalPath, String rewrittenPath, int callerUid) {
      try {
        String openTarget = resolveOpenPath(rewrittenPath, callerUid);
        return storagePathsEquivalent(openTarget, originalPath, callerUid);
      } catch (Throwable ignored) {
        return false;
      }
    }

    private static boolean storagePathsEquivalent(String left, String right, int callerUid) {
      String normalizedLeft = normalizeComparableStoragePath(left, callerUid);
      String normalizedRight = normalizeComparableStoragePath(right, callerUid);
      return normalizedLeft != null && normalizedLeft.equals(normalizedRight);
    }

    private static boolean isMediaStorePendingPath(String path) {
      if (path == null || path.length() == 0) return false;
      String value = path.startsWith("file://") ? path.substring("file://".length()) : path;
      int slash = value.lastIndexOf('/');
      String name = slash >= 0 ? value.substring(slash + 1) : value;
      return name.startsWith(".pending-");
    }

    private static String normalizeComparableStoragePath(String path, int callerUid) {
      if (path == null || path.length() == 0) return null;
      String value = path.trim();
      if (value.startsWith("file://")) value = value.substring("file://".length());
      int userId = userIdFromUid(callerUid);
      if (userId < 0) return value;
      String dataRoot = "/data/media/" + userId + "/";
      if (value.startsWith(dataRoot)) {
        value = "/storage/emulated/" + userId + "/" + value.substring(dataRoot.length());
      }
      String fuseRoot = "/mnt/user/" + userId + "/primary/";
      if (value.startsWith(fuseRoot)) {
        value = "/storage/emulated/" + userId + "/" + value.substring(fuseRoot.length());
      }
      while (value.endsWith("/") && value.length() > 1)
        value = value.substring(0, value.length() - 1);
      return value;
    }

    private static int userIdFromUid(int uid) {
      if (uid < 0) return -1;
      return uid / ANDROID_USER_ID_OFFSET;
    }

    private static String normalizeRelativePath(String relativePath) {
      String value = relativePath == null ? "" : relativePath.trim();
      while (value.startsWith("/")) value = value.substring(1);
      while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
      return value;
    }

    private static String readString(Cursor cursor, int column) {
      if (column < 0) return null;
      try {
        return cursor.getString(column);
      } catch (Throwable ignored) {
        return null;
      }
    }

    private static long readLong(Cursor cursor, int column, long fallback) {
      if (column < 0) return fallback;
      try {
        return cursor.getLong(column);
      } catch (Throwable ignored) {
        return fallback;
      }
    }

    private static long readId(Cursor cursor, int idColumn) {
      if (idColumn < 0) return -1;
      try {
        return cursor.getLong(idColumn);
      } catch (Throwable ignored) {
        return -1;
      }
    }

    @Override
    public int getCount() {
      return rows == null ? baseRowCount : rows.length;
    }

    @Override
    public String[] getColumnNames() {
      return visibleColumns != null ? visibleColumns : base.getColumnNames();
    }

    private String rewrittenValue(int column) {
      if (column < 0 || (visibleColumns != null && column >= visibleColumns.length)) {
        throw new android.database.CursorIndexOutOfBoundsException(column, getColumnCount());
      }
      int row = currentBaseRow();
      if (row < 0) return null;
      if (column == pathColumn && rewrites != null) return rewrites[row];
      if (column == relativePathColumn && relativeRewrites != null) return relativeRewrites[row];
      if (column == bucketIdColumn && bucketIdRewrites != null) return bucketIdRewrites[row];
      return null;
    }

    @Override
    public short getShort(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getShort(column) : (short) Long.parseLong(value);
    }

    @Override
    public int getInt(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getInt(column) : Integer.parseInt(value);
    }

    @Override
    public long getLong(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getLong(column) : Long.parseLong(value);
    }

    @Override
    public float getFloat(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getFloat(column) : Float.parseFloat(value);
    }

    @Override
    public double getDouble(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getDouble(column) : Double.parseDouble(value);
    }

    @Override
    public String getString(int column) {
      String value = rewrittenValue(column);
      return value == null ? base.getString(column) : value;
    }

    @Override
    public boolean isNull(int column) {
      return rewrittenValue(column) == null && base.isNull(column);
    }

    @Override
    public byte[] getBlob(int column) {
      if (rewrittenValue(column) != null)
        throw new android.database.sqlite.SQLiteException(
            "Cannot convert rewritten column to blob");
      return base.getBlob(column);
    }

    @Override
    public int getType(int column) {
      if (rewrittenValue(column) == null) return base.getType(column);
      if (column == bucketIdColumn && base.getType(column) == Cursor.FIELD_TYPE_INTEGER)
        return Cursor.FIELD_TYPE_INTEGER;
      return Cursor.FIELD_TYPE_STRING;
    }

    @Override
    public android.os.Bundle getExtras() {
      android.os.Bundle extras = new android.os.Bundle(base.getExtras());
      boolean filtered = rows != null && rows.length != baseRowCount;
      if (filtered && extras.containsKey(ContentResolver.EXTRA_TOTAL_COUNT)) {
        extras.putInt(ContentResolver.EXTRA_TOTAL_COUNT, -1);
      }
      String[] honored = extras.getStringArray(ContentResolver.EXTRA_HONORED_ARGS);
      if (honored != null
          && (filtered
              || rewrites != null
              || relativeRewrites != null
              || bucketIdRewrites != null)) {
        ArrayList<String> retained = new ArrayList<>();
        for (String arg : honored) {
          if (filtered
              && (ContentResolver.QUERY_ARG_LIMIT.equals(arg)
                  || ContentResolver.QUERY_ARG_OFFSET.equals(arg)
                  || ContentResolver.QUERY_ARG_SQL_LIMIT.equals(arg))) continue;
          if (rewrites != null || relativeRewrites != null || bucketIdRewrites != null) {
            if (ContentResolver.QUERY_ARG_SORT_COLUMNS.equals(arg)
                || ContentResolver.QUERY_ARG_SORT_DIRECTION.equals(arg)
                || ContentResolver.QUERY_ARG_SORT_COLLATION.equals(arg)
                || ContentResolver.QUERY_ARG_SQL_SORT_ORDER.equals(arg)
                || ContentResolver.QUERY_ARG_GROUP_COLUMNS.equals(arg)
                || ContentResolver.QUERY_ARG_SQL_GROUP_BY.equals(arg)) continue;
          }
          retained.add(arg);
        }
        extras.putStringArray(ContentResolver.EXTRA_HONORED_ARGS, retained.toArray(new String[0]));
      }
      return extras;
    }

    @Override
    public void registerContentObserver(android.database.ContentObserver observer) {
      base.registerContentObserver(observer);
    }

    @Override
    public void unregisterContentObserver(android.database.ContentObserver observer) {
      base.unregisterContentObserver(observer);
    }

    @Override
    public android.net.Uri getNotificationUri() {
      return base.getNotificationUri();
    }

    @Override
    public java.util.List<android.net.Uri> getNotificationUris() {
      return base.getNotificationUris();
    }

    @Override
    public boolean requery() {
      return false;
    }

    @Override
    public boolean onMove(int oldPosition, int newPosition) {
      return base.moveToPosition(rows == null ? newPosition : rows[newPosition]);
    }

    @Override
    public void close() {
      base.close();
      super.close();
    }

    private int currentBaseRow() {
      if (mPos < 0 || mPos >= getCount()) return -1;
      return rows == null ? mPos : rows[mPos];
    }
  }
}
