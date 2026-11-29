package org.srx.manager.data

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.srx.manager.root.isSafePackageName
import org.srx.manager.root.isSafeUserId

/** v3 将快照绑定到 Android 用户 serial；旧格式不满足该身份校验。 */
private const val AppListSnapshotVersion = 3

/**
 * 应用列表首屏快照。
 *
 * 只保存列表展示与配置字段，不把 PackageManager 返回的 `ApplicationInfo` 写入磁盘快照；读回后由完整清单刷新补齐，刷新前可用占位图显示图标。
 */
@Serializable
internal data class AppListSnapshot(
    val version: Int,
    val user: String = "0",
    val serial: Long,
    val savedAt: Long = 0L,
    val apps: List<Entry> = emptyList(),
) {
  @Serializable
  internal data class Entry(
      val packageName: String,
      val label: String,
      val system: Boolean = false,
      val installed: Boolean = true,
      val configured: Boolean = false,
      val enabled: Boolean = false,
  )
}

/** 快照的编解码与模型映射（纯函数部分，便于单测覆盖跨版本兼容行为）。 */
internal object AppListSnapshotCodec {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
  }

  fun encode(userId: String, serial: Long, apps: List<InstalledApp>, savedAt: Long): String =
      json.encodeToString(
          AppListSnapshot(
              version = AppListSnapshotVersion,
              user = userId,
              serial = serial,
              savedAt = savedAt,
              apps =
                  apps
                      .filter { isSafePackageName(it.packageName) }
                      .map { app ->
                        AppListSnapshot.Entry(
                            packageName = app.packageName,
                            label = app.label,
                            system = app.isSystem,
                            installed = app.isInstalled,
                            configured = app.isConfigured,
                            enabled = app.isEnabled,
                        )
                      },
          )
      )

  /** 解析失败、版本或用户身份不符一律返回 null；快照失效时由调用方走完整加载。 */
  fun decode(userId: String, serial: Long, text: String): List<InstalledApp>? {
    if (!isSafeUserId(userId)) return null
    val snapshot =
        runCatching { json.decodeFromString<AppListSnapshot>(text) }.getOrNull() ?: return null
    if (
        snapshot.version != AppListSnapshotVersion ||
            snapshot.user != userId ||
            snapshot.serial != serial
    )
        return null
    return snapshot.apps.mapNotNull { entry ->
      if (!isSafePackageName(entry.packageName)) return@mapNotNull null
      InstalledApp(
          packageName = entry.packageName,
          label = entry.label.ifBlank { entry.packageName },
          isSystem = entry.system,
          appInfo = null,
          profileEnabled = entry.enabled.takeIf { entry.configured },
          isInstalled = entry.installed,
          userId = userId,
      )
    }
  }
}

/** 按 Android 用户保存应用列表快照，供当前清单加载完成前显示。 */
internal class AppListSnapshotStore(private val context: Context) {
  private fun snapshotFile(userId: String) =
      File(File(context.cacheDir, AppListCacheDirName), "user_$userId.json")

  suspend fun read(userId: String, serial: Long): List<InstalledApp>? =
      withContext(Dispatchers.IO) {
        if (!isSafeUserId(userId)) return@withContext null
        val file = snapshotFile(userId)
        if (!file.isFile || file.length() <= 0L || file.length() > AppListSnapshotMaxBytes) {
          return@withContext null
        }
        val text = runCatching { file.readText() }.getOrNull() ?: return@withContext null
        AppListSnapshotCodec.decode(userId, serial, text)
      }

  suspend fun write(userId: String, serial: Long, apps: List<InstalledApp>) =
      withContext(Dispatchers.IO) {
        if (!isSafeUserId(userId)) return@withContext
        val file = snapshotFile(userId)
        runCatching {
              file.parentFile?.mkdirs()
              val temp = File.createTempFile(file.name, ".tmp", file.parentFile)
              try {
                temp.writeText(
                    AppListSnapshotCodec.encode(userId, serial, apps, System.currentTimeMillis())
                )
                java.nio.file.Files.move(
                    temp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
              } finally {
                temp.delete()
              }
            }
            .onFailure { android.util.Log.w("SrxRepository", "app_list_snapshot_write_failed") }
      }

  private companion object {
    const val AppListCacheDirName = "app_list"
    const val AppListSnapshotMaxBytes = 4L * 1024 * 1024
  }
}
