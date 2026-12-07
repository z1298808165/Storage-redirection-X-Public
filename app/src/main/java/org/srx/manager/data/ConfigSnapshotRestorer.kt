package org.srx.manager.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.srx.manager.root.isSafePackageName

/**
 * 配置快照恢复边界。
 *
 * 先准备四项新内容，再由设备侧事务逐项发布；活动目录内的快照只由事务脚本回收。
 */
internal class ConfigSnapshotRestorer(
    private val context: Context,
    private val fileStore: RootFileStore,
    private val moduleController: RootModuleController,
    private val json: Json,
    private val invalidateConfiguredAppsCache: suspend () -> Unit,
) {
  suspend fun restore(data: BackupData): Boolean {
    val normalizedData = SrxConfigNormalizer.normalizeBackupData(data)
    val token = java.util.UUID.randomUUID()
    val stage = "/data/local/tmp/srx_restore_stage_$token"
    val stageApps = "$stage/apps"
    try {
      if (!fileStore.prepareCleanDir(stageApps)) return false
      val stagedFiles = buildMap {
        put("global.json", json.encodeToString(normalizedData.global) + "\n")
        put(
            "templates.json",
            json.encodeToString(ConfigTemplateStore(normalizedData.templates)) + "\n",
        )
        put(
            "file_monitor_filters.json",
            json.encodeToString(normalizedData.monitorFilters) + "\n",
        )
        normalizedData.apps.filterKeys(::isSafePackageName).toSortedMap().forEach {
            (packageName, config) ->
          put("apps/$packageName.json", json.encodeToString(config) + "\n")
        }
      }
      if (!fileStore.writeStagedFiles(stage, stagedFiles)) return false
      val result = fileStore.restoreConfigStage(stage)
      if (result) {
        try {
          check(moduleController.reconcileRunningApps()) { "配置已还原，但运行中的应用未确认新配置" }
          invalidateConfiguredAppsCache()
          normalizedData.ui?.let { PreferencesRepository(context).restoreBackupUiPreferences(it) }
          check(moduleController.ensureLogCollectors()) { "日志采集器未就绪" }
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          throw java.io.IOException("配置已还原，但后续刷新未完成：${error.message}", error)
        }
      }
      return result
    } finally {
      fileStore.removeTree(stage)
    }
  }
}
