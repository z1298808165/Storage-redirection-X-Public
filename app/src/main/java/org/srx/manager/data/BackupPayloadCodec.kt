package org.srx.manager.data

import java.io.IOException
import java.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.srx.manager.root.isSafePackageName

/**
 * 备份载荷编解码边界。
 *
 * 备份文件的 magic、schema、模块标识和完整性摘要都属于同一套格式约定， 集中在这里可以避免备份格式散落到数据层多个入口后各自演化。
 */
internal object BackupPayloadCodec {
  const val Magic = "storage.redirect.x.backup"
  const val SchemaVersion = 2
  const val ModuleId = "storage.redirect.x"

  fun fromSnapshot(json: Json, files: Map<String, String>, ui: BackupUiPreferences?): BackupData {
    val reader = Json(json) { ignoreUnknownKeys = false }
    fun <T> read(path: String, decode: (String) -> T): T =
        try {
          decode(files.getValue(path))
        } catch (error: Exception) {
          throw IOException("无法完整备份 $path：${error.message}", error)
        }
    val apps =
        files.keys
            .filter { it.startsWith("apps/") }
            .sorted()
            .associate { path ->
              val pkg = path.removePrefix("apps/").removeSuffix(".json")
              require(isSafePackageName(pkg)) { "应用配置路径无效：$path" }
              pkg to read(path) { reader.decodeFromString<AppConfig>(it) }
            }
    return SrxConfigNormalizer.normalizeBackupData(
        BackupData(
            global = read("global.json") { reader.decodeFromString<GlobalConfig>(it) },
            apps = apps,
            templates =
                if ("templates.json" in files)
                    read("templates.json") {
                      reader.decodeFromString<ConfigTemplateStore>(it).templates
                    }
                else emptyList(),
            monitorFilters =
                read("file_monitor_filters.json") {
                  reader.decodeFromString<FileMonitorFilters>(it)
                },
            ui = ui,
        )
    )
  }

  fun encode(json: Json, data: BackupData, moduleVersion: String): String {
    val canonical = SrxConfigNormalizer.stableJson(json, data)
    val payload =
        BackupPayload(
            magic = Magic,
            schema = SchemaVersion,
            module = BackupModuleInfo(id = ModuleId, version = moduleVersion),
            createdAt = Instant.now().toString(),
            summary =
                BackupSummary(
                    appCount = data.apps.size,
                    userCount = data.apps.values.sumOf { it.users.size },
                ),
            integrity =
                BackupIntegrity(
                    algorithm = "SHA-256",
                    value = SrxConfigNormalizer.sha256Hex(canonical),
                ),
            data = data,
        )
    return json.encodeToString(payload) + "\n"
  }

  /**
   * 校验摘要：先比对"文件里 data 对象本身"的摘要，再退回按当前模型重算的候选集合。
   *
   * 快路径一个哈希就命中——写备份时摘要覆盖的就是那份 data，本版本写出的文件两者必然一致； 只有历史版本写出的文件（模型里已删字段、或旧默认值不同）才需要枚举候选（最多几十次序列化）。
   */
  private fun digestMatches(
      json: Json,
      root: JsonElement,
      data: BackupData,
      expected: String,
  ): Boolean {
    val fileData = (root as? JsonObject)?.get("data")
    if (fileData != null && SrxConfigNormalizer.dataElementDigest(json, fileData) == expected) {
      return true
    }
    return expected in SrxConfigNormalizer.backupDigestCandidates(json, data)
  }

  fun decode(json: Json, text: String): BackupData {
    if (text.toByteArray(Charsets.UTF_8).size > BackupMaxBytes) {
      throw IllegalArgumentException("备份文件过大")
    }
    // 只解析一次：先解析成 JsonElement，再从它反序列化模型。原来"字符串解析两遍"对大备份是白花一倍时间。
    val root =
        try {
          json.parseToJsonElement(text)
        } catch (_: SerializationException) {
          throw IllegalArgumentException("备份文件不是有效 JSON")
        } catch (_: IllegalArgumentException) {
          throw IllegalArgumentException("备份文件不是有效 JSON")
        }
    val payload =
        try {
          json.decodeFromJsonElement(BackupPayload.serializer(), root)
        } catch (_: SerializationException) {
          throw IllegalArgumentException("备份文件不是有效 JSON")
        } catch (_: IllegalArgumentException) {
          throw IllegalArgumentException("备份文件不是有效 JSON")
        }
    if (payload.magic != Magic) throw IllegalArgumentException("不是 Storage Redirect X 备份")
    if (payload.schema !in 1..SchemaVersion) throw IllegalArgumentException("备份格式版本不支持")
    if (payload.module.id != ModuleId) throw IllegalArgumentException("备份属于其它模块")
    val data = SrxConfigNormalizer.normalizeBackupData(payload.data)
    if (
        !payload.integrity.algorithm.equals("SHA-256", ignoreCase = true) ||
            !digestMatches(json, root, data, payload.integrity.value)
    ) {
      throw IllegalArgumentException("备份校验失败，文件可能被改动")
    }
    return data
  }
}
