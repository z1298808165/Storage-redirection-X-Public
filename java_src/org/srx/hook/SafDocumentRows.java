package org.srx.hook;

import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Pair;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;

/** ExternalStorageProvider 文件行的 document ID 与按列需求选择的元数据适配。 */
final class SafDocumentRows {
  static final String PROVIDER = "com.android.externalstorage.ExternalStorageProvider";
  static final String BASE = "com.android.internal.content.FileSystemProvider";

  static Boolean primaryRestrictionOverride(String rootId, String canonicalPath, File root) {
    if (!"primary".equalsIgnoreCase(rootId)) return null;
    try {
      return isRestrictedCanonicalPath(root, canonicalPath);
    } catch (java.io.IOException | SecurityException | java.nio.file.InvalidPathException e) {
      return true;
    }
  }

  private static boolean isRestrictedCanonicalPath(File root, String canonicalPath)
      throws java.io.IOException {
    Path volume = root.toPath().toRealPath();
    if (new File(canonicalPath).isAbsolute()) return true;
    Path target = volume.resolve(canonicalPath).toRealPath();
    if (!target.startsWith(volume)) return true;
    Path android = volume.resolve("Android");
    for (String name : new String[] {"data", "obb", "sandbox"}) {
      Path restricted = android.resolve(name);
      if (Files.notExists(restricted)) continue;
      for (Path ancestor = target; ; ancestor = ancestor.getParent()) {
        if (Files.isSameFile(restricted, ancestor)) return true;
        if (ancestor.equals(volume)) break;
      }
    }
    return false;
  }

  static Method instanceMethod(Class<?> owner, String name, Class<?> result, Class<?>... parameters)
      throws NoSuchMethodException {
    Method method = owner.getDeclaredMethod(name, parameters);
    if (Modifier.isStatic(method.getModifiers()) || method.getReturnType() != result) {
      throw new NoSuchMethodException(method.toString());
    }
    return method;
  }

  // 复用 provider 自己的卷匹配和锁；卷可在两次查询之间卸载，不缓存根或文档 ID。
  static final class IdResolver {
    private final Method resolve;
    private final Field id, internalPath, visiblePath;

    IdResolver(Class<?> provider, Class<?> root) throws ReflectiveOperationException {
      Method pair;
      try {
        pair = provider.getDeclaredMethod("getRootAndRelativePath", String.class);
      } catch (NoSuchMethodException e) {
        pair = null;
      }
      if (pair != null
          && (pair.getReturnType() != Pair.class || Modifier.isStatic(pair.getModifiers()))) {
        throw new NoSuchMethodException(pair.toString());
      }
      id = field(root, "rootId", String.class);
      if (pair == null) {
        resolve =
            instanceMethod(
                provider, "getMostSpecificRootForPath", root, String.class, boolean.class);
        internalPath = field(root, "path", File.class);
        visiblePath = field(root, "visiblePath", File.class);
      } else {
        resolve = pair;
        internalPath = visiblePath = null;
      }
      resolve.setAccessible(true);
    }

    private static Field field(Class<?> owner, String name, Class<?> type)
        throws NoSuchFieldException {
      Field f = owner.getDeclaredField(name);
      if (f.getType() != type || Modifier.isStatic(f.getModifiers()))
        throw new NoSuchFieldException(name);
      f.setAccessible(true);
      return f;
    }

    String documentId(Object provider, File file) throws Throwable {
      if (provider.getClass() != resolve.getDeclaringClass()) return null;
      String path = file.getAbsolutePath();
      try {
        if (internalPath == null) {
          Pair<?, ?> pair = (Pair<?, ?>) resolve.invoke(provider, path);
          if (pair == null
              || !id.getDeclaringClass().isInstance(pair.first)
              || !(pair.second instanceof String)) return null;
          return id.get(pair.first) + ":" + pair.second;
        }
        Object root = resolve.invoke(provider, path, false);
        Field selected = internalPath;
        if (root == null) {
          root = resolve.invoke(provider, path, true);
          selected = visiblePath;
        }
        if (root == null)
          throw new FileNotFoundException("Failed to find root that contains " + path);
        File directory = (File) selected.get(root);
        if (directory == null) return null;
        String prefix = directory.getAbsolutePath();
        String relative =
            prefix.equals(path)
                ? ""
                : path.substring(prefix.length() + (prefix.endsWith("/") ? 0 : 1));
        return id.get(root) + ":" + relative;
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    }
  }

  /** 按请求列决定是否省略 MIME 类型查询，以及是否复用单次 stat 的结果。 */
  enum Projection {
    ORIGINAL(false, false),
    SKIP_MIME(true, false),
    SHARE_STAT(false, true),
    SKIP_MIME_AND_SHARE_STAT(true, true);
    final boolean skipMime, snapshot;

    Projection(boolean skipMime, boolean snapshot) {
      this.skipMime = skipMime;
      this.snapshot = snapshot;
    }

    static Projection forColumns(String[] columns) {
      boolean type = false, size = false, modified = false;
      for (String column : columns) {
        if (Document.COLUMN_SIZE.equals(column)) size = true;
        else if (Document.COLUMN_LAST_MODIFIED.equals(column)) modified = true;
        else if (!Document.COLUMN_DOCUMENT_ID.equals(column)
            && !Document.COLUMN_DISPLAY_NAME.equals(column)) type = true;
        if (type && (size || modified)) return SHARE_STAT;
      }
      if (type) return ORIGINAL;
      return size && modified ? SKIP_MIME_AND_SHARE_STAT : SKIP_MIME;
    }

    File wrap(File file) {
      return this != ORIGINAL && file != null && file.getClass() == File.class
          ? new RowFile(file, this)
          : file;
    }
  }

  static final class RowFile extends File {
    final boolean skipMime;
    private final StructStat stat;

    RowFile(File file, Projection projection) {
      super(file.getPath());
      skipMime = projection.skipMime;
      StructStat value = null;
      if (projection.snapshot) {
        try {
          value = Os.stat(getPath());
        } catch (ErrnoException ignored) {
          // 枚举后条目可能消失，各字段仍按 File 原有约定返回。
        }
      }
      stat = value;
    }

    @Override
    public boolean isDirectory() {
      return stat == null ? super.isDirectory() : OsConstants.S_ISDIR(stat.st_mode);
    }

    @Override
    public long length() {
      return stat == null ? super.length() : stat.st_size;
    }

    @Override
    public long lastModified() {
      return stat == null
          ? super.lastModified()
          : stat.st_mtim.tv_sec * 1000L + stat.st_mtim.tv_nsec / 1000000L;
    }
  }

  // queryDocument 只传 docId。原方法先校验并解析 File，再将其交给当前行。
  static final class PendingFile {
    final Object provider;
    final String id;
    final Projection projection;

    PendingFile(Object provider, String id, Projection projection) {
      this.provider = provider;
      this.id = id;
      this.projection = projection;
    }
  }

  static final ThreadLocal<PendingFile> pending = new ThreadLocal<>();
}
