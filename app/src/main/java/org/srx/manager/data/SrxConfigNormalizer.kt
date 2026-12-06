package org.srx.manager.data

import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.srx.manager.root.isSafePackageName
import org.srx.manager.root.isSafeUserId

internal object SrxConfigNormalizer {
  /** 合并配置文件时使用的 JSON 实例，输出格式与 SrxRepository 的写入格式保持一致。 */
  private val MergeJson = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
  }

  private val LegacyDefaultMonitorOperations = listOf("open:read", "rename*", "unlink*", "delete*")
  private val LegacyFullDefaultMonitorOperations =
      listOf(
          "open:read",
          "open*:read",
          "rename*",
          "unlink*",
          "delete*",
          "rmdir*",
          "link*",
          "symlink*",
          "truncate*",
          "ftruncate*",
          "chmod*",
          "fchmod*",
          "utimens*",
          "futimens*",
          "attrib*",
      )
  private const val MaxPathMappingDepth = 10

  fun normalizeGlobalConfig(config: GlobalConfig): GlobalConfig =
      config.copy(
          storageBackendMode = "auto",
          // 与 daemon 侧 parse_monitor_backend 同判据：只认 inotify/ebpf，其余按没设过回落 inotify。
          monitorBackend = if (config.monitorBackend == "ebpf") "ebpf" else "inotify",
          autoEnableNewAppsTemplateId =
              config.autoEnableNewAppsTemplateId.trim().takeIf(::isSafeTemplateId).orEmpty(),
      )

  /**
   * 把待写入的 JSON 与磁盘上的原始 JSON 做顶层浅合并，保留 App 未覆盖的键。
   *
   * 读取配置时 `ignoreUnknownKeys` 会丢弃 App 不认识的键，写入时又整文件重建， 因此模块新增的配置字段会在用户改任意一个开关后被静默清空并回落默认值。
   *
   * 只做顶层浅合并：嵌套对象（如 `users`）由 App 完整建模并整体负责，深合并反而会 让用户删除的条目无法真正删除。任一侧解析失败时按原样返回 [incoming]，
   * 避免因为磁盘内容损坏而阻断正常保存。
   */
  fun mergeUnknownTopLevelKeys(incoming: String, existing: String): String {
    if (existing.isBlank()) return incoming
    return runCatching {
          val incomingObject = MergeJson.parseToJsonElement(incoming).jsonObject
          val existingObject = MergeJson.parseToJsonElement(existing).jsonObject
          val preserved =
              existingObject.filterKeys {
                it !in incomingObject && it != "fuse_daemon_redirect_enabled"
              }
          if (preserved.isEmpty()) {
            return@runCatching incoming
          }
          MergeJson.encodeToString(JsonObject(incomingObject + preserved)) + "\n"
        }
        .getOrElse { incoming }
  }

  fun normalizeAppConfig(config: AppConfig): AppConfig {
    return config.copy(
        users =
            config.users
                .filterKeys(::isSafeUserId)
                .toSortedMap(
                    compareBy<String> { it.toLongOrNull() ?: Long.MAX_VALUE }.thenBy { it }
                )
                .mapValues { (_, profile) -> normalizeUserProfile(profile) },
    )
  }

  fun normalizeBackupData(data: BackupData): BackupData =
      BackupData(
          global = normalizeGlobalConfig(data.global),
          apps =
              data.apps.filterKeys(::isSafePackageName).toSortedMap().mapValues { (_, config) ->
                normalizeAppConfig(config)
              },
          templates = normalizeTemplates(data.templates),
          monitorFilters = normalizeFileMonitorFilters(data.monitorFilters),
          ui = data.ui,
      )

  fun normalizeTemplateStore(store: ConfigTemplateStore): ConfigTemplateStore =
      ConfigTemplateStore(normalizeTemplates(store.templates))

  fun normalizeTemplates(templates: List<ConfigTemplate>): List<ConfigTemplate> {
    val seen = linkedSetOf<String>()
    return templates
        .mapNotNull { template ->
          val id = template.id.trim().takeIf(::isSafeTemplateId) ?: return@mapNotNull null
          val name =
              template.name.trim().take(48).takeIf { it.isNotBlank() } ?: return@mapNotNull null
          if (!seen.add(id)) return@mapNotNull null
          ConfigTemplate(id = id, name = name, config = normalizeAppConfig(template.config))
        }
        .sortedWith(compareBy<ConfigTemplate> { it.name.lowercase() }.thenBy { it.id })
  }

  fun normalizeFileMonitorFilters(filters: FileMonitorFilters): FileMonitorFilters =
      FileMonitorFilters(
          excludedPaths = normalizeMonitorFilterPathList(filters.excludedPaths),
          excludedOperations = normalizeMonitorFilterOperations(filters.excludedOperations),
      )

  fun stableJson(
      json: Json,
      data: BackupData,
      includeAutoEnableNewApps: Boolean = true,
      includeAutoEnableNewAppsTemplateId: Boolean = true,
      includeVerboseLogging: Boolean = true,
      includeUiPreferences: Boolean = true,
      includeTemplates: Boolean = true,
      includeMonitorFilters: Boolean = true,
  ): String =
      stableJson(
          json,
          stripBackupCompatibilityFields(
              json.parseToJsonElement(json.encodeToString(data)),
              includeAutoEnableNewApps,
              includeAutoEnableNewAppsTemplateId,
              includeVerboseLogging,
              includeUiPreferences,
              includeTemplates,
              includeMonitorFilters,
          ),
      )

  /**
   * 直接对备份里 `data` 对象求摘要。
   *
   * 写备份时摘要覆盖的就是"当时那份 data 的规范化 JSON"，所以这个值对**任何历史版本**的备份都成立： App
   * 后来新增/删除了偏好字段时，按当前模型重算会算出另一个串（被删字段已不在模型里）， 这就是老备份"校验失败、文件可能被改动"的来源。校验时把这一项也作为候选即可。
   */
  fun dataElementDigest(json: Json, element: JsonElement): String =
      sha256Hex(stableJson(json, element))

  fun backupDigestCandidates(json: Json, data: BackupData): Set<String> = buildSet {
    backupDigestDataVariants(data).forEach { candidate ->
      listOf(true, false).forEach { includeTemplates ->
        listOf(true, false).forEach { includeMonitorFilters ->
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeVerboseLogging = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeVerboseLogging = false,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewAppsTemplateId = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewAppsTemplateId = false,
                      includeVerboseLogging = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewAppsTemplateId = false,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewAppsTemplateId = false,
                      includeVerboseLogging = false,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewApps = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewApps = false,
                      includeVerboseLogging = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewApps = false,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
          add(
              sha256Hex(
                  stableJson(
                      json,
                      candidate,
                      includeAutoEnableNewApps = false,
                      includeVerboseLogging = false,
                      includeUiPreferences = false,
                      includeTemplates = includeTemplates,
                      includeMonitorFilters = includeMonitorFilters,
                  )
              )
          )
        }
      }
    }
  }

  private fun backupDigestDataVariants(data: BackupData): List<BackupData> {
    val variants = mutableListOf(data)
    if (data.monitorFilters.excludedOperations == FileMonitorFilters().excludedOperations) {
      variants +=
          data.copy(
              monitorFilters =
                  data.monitorFilters.copy(excludedOperations = LegacyDefaultMonitorOperations),
          )
      variants +=
          data.copy(
              monitorFilters =
                  data.monitorFilters.copy(excludedOperations = LegacyFullDefaultMonitorOperations),
          )
    }
    return variants.distinct()
  }

  fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
  }

  fun isSafeTemplateId(value: String): Boolean = Regex("^[A-Za-z0-9_.-]{1,80}$").matches(value)

  fun sanitizeEditablePath(
      raw: String,
      allowRuleSyntax: Boolean,
      allowWildcards: Boolean = allowRuleSyntax,
  ): String = sanitizeConfigPath(raw, allowRuleSyntax, allowWildcards).orEmpty()

  /** 映射字段同时支持旧的存储相对路径和新的任意绝对路径。 */
  fun sanitizeEditableMappingPath(
      raw: String,
      rejectApplicationPrivateRoot: Boolean = true,
  ): String = sanitizeMappingPath(raw, rejectApplicationPrivateRoot).orEmpty()

  fun editableMappingPathError(
      raw: String,
      rejectApplicationPrivateRoot: Boolean = true,
  ): String? {
    if (rejectApplicationPrivateRoot && isApplicationPrivateRootPath(raw)) {
      return "不能直接映射应用私有目录根路径，请填写其下的子路径"
    }
    return if (sanitizeMappingPath(raw, rejectApplicationPrivateRoot) == null) {
      "映射路径无效"
    } else {
      null
    }
  }

  fun sanitizeMonitorFilterPath(raw: String, allowLegacyAbsolute: Boolean = true): String =
      sanitizeMonitorFilterPathOrNull(raw, allowLegacyAbsolute).orEmpty()

  private fun stripBackupCompatibilityFields(
      element: JsonElement,
      includeAutoEnableNewApps: Boolean,
      includeAutoEnableNewAppsTemplateId: Boolean,
      includeVerboseLogging: Boolean,
      includeUiPreferences: Boolean,
      includeTemplates: Boolean,
      includeMonitorFilters: Boolean,
  ): JsonElement =
      when (element) {
        is JsonObject ->
            JsonObject(
                element.entries
                    .mapNotNull { (key, value) ->
                      if (!includeUiPreferences && key == "ui") return@mapNotNull null
                      if (!includeTemplates && key == "templates") return@mapNotNull null
                      if (!includeMonitorFilters && key == "monitor_filters") return@mapNotNull null
                      val nextValue =
                          if (
                              (!includeAutoEnableNewApps ||
                                  !includeAutoEnableNewAppsTemplateId ||
                                  !includeVerboseLogging) && key == "global" && value is JsonObject
                          ) {
                            JsonObject(
                                value.filterKeys {
                                  if (
                                      !includeAutoEnableNewApps &&
                                          it == "auto_enable_redirect_for_new_apps"
                                  )
                                      return@filterKeys false
                                  if (
                                      (!includeAutoEnableNewApps ||
                                          !includeAutoEnableNewAppsTemplateId) &&
                                          it == "auto_enable_new_apps_template_id"
                                  )
                                      return@filterKeys false
                                  if (!includeVerboseLogging && it == "verbose_logging_enabled")
                                      return@filterKeys false
                                  true
                                },
                            )
                          } else {
                            stripBackupCompatibilityFields(
                                value,
                                includeAutoEnableNewApps,
                                includeAutoEnableNewAppsTemplateId,
                                includeVerboseLogging,
                                includeUiPreferences,
                                includeTemplates,
                                includeMonitorFilters,
                            )
                          }
                      key to nextValue
                    }
                    .toMap(),
            )
        is JsonArray ->
            JsonArray(
                element.map {
                  stripBackupCompatibilityFields(
                      it,
                      includeAutoEnableNewApps,
                      includeAutoEnableNewAppsTemplateId,
                      includeVerboseLogging,
                      includeUiPreferences,
                      includeTemplates,
                      includeMonitorFilters,
                  )
                }
            )
        else -> element
      }

  /**
   * 备份摘要使用的规范化形式：键递归排序、元素间用 `", "` 分隔（joinToString 的默认分隔符）、字符串按下标转义。
   *
   * 这个格式就是**线上格式**——摘要覆盖的是它，改动它等于让所有历史备份校验失败。测试里有一条黄金串钉住。
   */
  internal fun stableJson(json: Json, element: JsonElement): String =
      when (element) {
        is JsonObject ->
            element.entries
                .sortedBy { it.key }
                .joinToString(prefix = "{", postfix = "}") { (key, value) ->
                  json.encodeToString(key) + ":" + stableJson(json, value)
                }
        is JsonArray -> element.joinToString(prefix = "[", postfix = "]") { stableJson(json, it) }
        is JsonPrimitive -> element.toString()
      }

  private fun normalizeMonitorFilterList(values: List<String>): List<String> =
      values
          .map { it.trim() }
          .filter { it.isNotBlank() && '\u0000' !in it && it.length <= 512 }
          .distinct()
          .take(200)
          .sortedWith(compareBy<String> { it.lowercase() }.thenBy { it })

  private fun normalizeMonitorFilterOperations(values: List<String>): List<String> {
    val normalized = normalizeMonitorFilterList(values)
    val sorted = normalized.map { it.lowercase() }.sorted()
    return if (
        sorted == LegacyDefaultMonitorOperations.sorted() ||
            sorted == LegacyFullDefaultMonitorOperations.sorted()
    ) {
      FileMonitorFilters().excludedOperations
    } else {
      normalized
    }
  }

  private fun normalizeMonitorFilterPathList(values: List<String>): List<String> =
      values
          .mapNotNull { sanitizeMonitorFilterPathOrNull(it, allowLegacyAbsolute = true) }
          .distinct()
          .take(200)
          .sortedWith(compareBy<String> { it.lowercase() }.thenBy { it })

  private fun sanitizeMonitorFilterPathOrNull(raw: String, allowLegacyAbsolute: Boolean): String? {
    val text = raw.trim().replace('\\', '/').replace(Regex("/+"), "/")
    if (text.isBlank() || text.length > 512 || '\u0000' in text) return null
    if (text.startsWith("!")) return null
    val withoutLeadingSlash = text.trimStart('/')
    if (hasStorageRootPrefix(withoutLeadingSlash)) return null
    if (text.startsWith("/") && !allowLegacyAbsolute) return null
    val path = (if (text.startsWith("/")) withoutLeadingSlash else text).trim('/')
    if (path.isBlank()) return null
    if (path.split('/').any { it == "." || it == ".." }) return null
    if (hasStorageRootPrefix(path)) return null
    val unsafe = Regex("[<>:\"|\\x00-\\x1F]")
    if (unsafe.containsMatchIn(path)) return null
    return path
  }

  private fun hasStorageRootPrefix(path: String): Boolean {
    val lower = path.lowercase()
    return lower == "sdcard" ||
        lower.startsWith("sdcard/") ||
        lower == "storage/emulated" ||
        lower.startsWith("storage/emulated/") ||
        lower == "storage/self/primary" ||
        lower.startsWith("storage/self/primary/") ||
        lower == "data/media" ||
        lower.startsWith("data/media/")
  }

  private fun mergeAllowedRules(allowed: List<String>, excluded: List<String>): List<String> {
    val merged = linkedSetOf<String>()
    allowed.forEach { if (it.isNotBlank()) merged += it.trim() }
    excluded.forEach {
      val value = it.trim()
      if (value.isNotBlank()) merged += if (value.startsWith("!")) value else "!$value"
    }
    return merged.toList()
  }

  private fun normalizeUserProfile(profile: UserProfile): UserProfile {
    val readOnlyPaths =
        sortPathRules(
            profile.readOnlyPaths,
            allowRuleSyntax = true,
            allowWildcards = true,
        )
    val mergedPaths =
        sortPathRules(
            mergeAllowedRules(profile.allowedRealPaths, profile.excludedRealPaths),
            allowRuleSyntax = true,
            allowWildcards = true,
        )
    val conflicts = detectPathRuleConflicts(mergedPaths)
    val cleanedPaths =
        if (conflicts.isEmpty()) {
          mergedPaths
        } else {
          mergedPaths.filterNot { path -> !path.startsWith("!") && path in conflicts }
        }
    val cleanedReadOnlyPaths =
        readOnlyPaths.filter { path -> path.startsWith("!") || "!$path" !in cleanedPaths }

    return profile.copy(
        allowedRealPaths = cleanedPaths,
        excludedRealPaths = emptyList(),
        sandboxedPaths =
            sortPathRules(
                profile.sandboxedPaths,
                allowRuleSyntax = true,
                allowWildcards = true,
            ),
        readOnlyPaths = cleanedReadOnlyPaths,
        pathMappings = normalizePathMappings(profile.pathMappings),
    )
  }

  private fun detectPathRuleConflicts(rules: List<String>): Set<String> {
    val allowed = mutableSetOf<String>()
    val excluded = mutableSetOf<String>()

    rules.forEach { rule ->
      if (rule.startsWith("!")) {
        excluded.add(rule.removePrefix("!"))
      } else {
        allowed.add(rule)
      }
    }

    return allowed.intersect(excluded)
  }

  private fun normalizePathMappings(values: Map<String, String>): Map<String, String> {
    val cleaned =
        values
            .mapNotNull { (request, target) ->
              val cleanRequest = sanitizeMappingPath(request, rejectApplicationPrivateRoot = true)
              val cleanTarget = sanitizeMappingPath(target, rejectApplicationPrivateRoot = false)
              if (
                  cleanRequest.isNullOrBlank() ||
                      cleanTarget.isNullOrBlank() ||
                      cleanRequest == cleanTarget
              ) {
                null
              } else {
                cleanRequest to cleanTarget
              }
            }
            .toMap()

    val cycles = detectMappingCycles(cleaned)
    val overDepth = detectMappingDepth(cleaned).filterValues { it > MaxPathMappingDepth }.keys
    val invalidSources = cycles + overDepth
    val validMappings =
        if (invalidSources.isEmpty()) {
          cleaned
        } else {
          cleaned.filterKeys { it !in invalidSources }
        }

    return validMappings.toSortedMap(compareBy<String> { it.lowercase() }.thenBy { it })
  }

  private fun detectMappingCycles(mappings: Map<String, String>): Set<String> {
    val cycles = mutableSetOf<String>()
    val visitState = mutableMapOf<String, Int>()
    val stack = mutableListOf<String>()

    fun visit(path: String) {
      when (visitState[path]) {
        1 -> {
          val index = stack.indexOf(path)
          if (index >= 0) cycles += stack.subList(index, stack.size)
          return
        }
        2 -> return
      }

      visitState[path] = 1
      stack += path
      mappings[path]?.let(::visit)
      stack.removeAt(stack.lastIndex)
      visitState[path] = 2
    }

    mappings.keys.forEach(::visit)

    return cycles
  }

  private fun sanitizeMappingPath(
      raw: String,
      rejectApplicationPrivateRoot: Boolean = true,
  ): String? {
    val text = raw.trim().replace('\\', '/').replace(Regex("/+"), "/")
    if (text.isBlank() || text.length > 512 || '\u0000' in text) return null
    val path = text.trimEnd('/')
    if (path.isBlank() || path == "/" || path.split('/').any { it == "." || it == ".." }) {
      return null
    }
    val absolute = path.startsWith('/')
    var body = path.removePrefix("/")
    val storageAlias = canonicalStorageRelativePath(body)
    if (storageAlias != null) {
      body = storageAlias
      if (body.isBlank() || (rejectApplicationPrivateRoot && isApplicationPrivateRootPath(body))) {
        return null
      }
      if (Regex("[<>:\"|?*\\x00-\\x1F]").containsMatchIn(body)) return null
      return body
    }
    if (absolute && hasForbiddenNamespacePrefix("/$body")) return null
    if (!absolute) {
      if (body.isBlank() || hasStorageRootPrefix(body)) return null
    }
    if (Regex("[<>:\"|?*\\x00-\\x1F]").containsMatchIn(body)) return null
    val normalized = if (absolute) "/$body" else body
    if (rejectApplicationPrivateRoot && isApplicationPrivateRootPath(normalized)) return null
    return normalized
  }

  private fun canonicalStorageRelativePath(body: String): String? {
    val aliases =
        listOf(
            Regex("^storage/emulated/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^storage/emulated/legacy(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^storage/self/primary(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^data/media/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^sdcard(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^mnt/user/\\d+/emulated/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
            Regex(
                "^mnt/runtime/(default|read|write|full)/emulated/\\d+(?:/|$)",
                RegexOption.IGNORE_CASE,
            ),
            Regex("^mnt/installer(?:/\\d+)?/emulated/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^mnt/androidwritable(?:/\\d+)?/emulated/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
            Regex("^mnt/pass_through(?:/\\d+)?/emulated/\\d+(?:/|$)", RegexOption.IGNORE_CASE),
        )
    aliases
        .firstNotNullOfOrNull { alias ->
          if (alias.containsMatchIn(body)) alias.replaceFirst(body, "").trim('/') else null
        }
        ?.let {
          return it
        }
    return null
  }

  private fun isApplicationPrivateRootPath(raw: String): Boolean {
    val normalized = raw.trim().replace('\\', '/').replace(Regex("/+"), "/").trimEnd('/')
    if (normalized.isBlank()) return false

    val storageRelative = canonicalStorageRelativePath(normalized.removePrefix("/"))
    val body = storageRelative ?: normalized.removePrefix("/")
    val parts = body.split('/').filter(String::isNotBlank)
    if (
        parts.size == 3 &&
            parts[0].equals("Android", ignoreCase = true) &&
            parts[1].lowercase() in setOf("data", "media", "obb")
    ) {
      return isApplicationPackageSegment(parts[2])
    }

    return when {
      parts.size == 3 && parts[0] == "data" && parts[1] == "data" ->
          isApplicationPackageSegment(parts[2])
      parts.size == 4 && parts[0] == "data" && parts[1] in setOf("user", "user_de") ->
          parts[2].all(Char::isDigit) && isApplicationPackageSegment(parts[3])
      else -> false
    }
  }

  private fun isApplicationPackageSegment(value: String): Boolean =
      value.contains('.') && isSafePackageName(value)

  private fun hasForbiddenNamespacePrefix(path: String): Boolean =
      path == "/proc" ||
          path.startsWith("/proc/") ||
          path == "/sys" ||
          path.startsWith("/sys/") ||
          path == "/dev" ||
          path.startsWith("/dev/") ||
          path == "/data/adb" ||
          path.startsWith("/data/adb/")

  private fun detectMappingDepth(mappings: Map<String, String>): Map<String, Int> {
    val depths = mutableMapOf<String, Int>()

    fun computeDepth(path: String, visited: Set<String> = emptySet()): Int {
      if (path in visited) return MaxPathMappingDepth + 1
      depths[path]?.let {
        return it
      }

      val target = mappings[path] ?: return 0
      val depth = 1 + computeDepth(target, visited + path)
      depths[path] = depth
      return depth
    }

    mappings.keys.forEach { path ->
      if (!depths.containsKey(path)) {
        computeDepth(path)
      }
    }

    return depths
  }

  private fun sortPathRules(
      values: List<String>,
      allowRuleSyntax: Boolean,
      allowWildcards: Boolean = allowRuleSyntax,
  ): List<String> =
      values
          .mapNotNull { sanitizeConfigPath(it, allowRuleSyntax, allowWildcards) }
          .distinct()
          .sortedWith(compareBy({ it.removePrefix("!").lowercase() }, { it }))

  private fun sanitizeConfigPath(
      raw: String,
      allowRuleSyntax: Boolean,
      allowWildcards: Boolean,
  ): String? {
    val text = raw.trim().replace('\\', '/').replace(Regex("/+"), "/")
    if (text.isBlank() || text.length > 512 || '\u0000' in text) return null
    if (!allowRuleSyntax && text.startsWith("!")) return null
    val excluded = allowRuleSyntax && text.startsWith("!")
    var path = if (excluded) text.removePrefix("!").trim() else text
    path =
        path
            .trimStart('/')
            .replace(Regex("^storage/emulated/\\d+/?"), "")
            .replace(Regex("^data/media/\\d+/?"), "")
            .removePrefix("sdcard/")
            .trim('/')
    if (path.isBlank()) return null
    if (path.length > 512) return null
    if (hasStorageRootPrefix(path)) return null
    if (path.split('/').any { it == "." || it == ".." }) return null
    val unsafe =
        if (allowWildcards) {
          Regex("[<>:\"|\\x00-\\x1F]")
        } else {
          Regex("[<>:\"|?*\\x00-\\x1F]")
        }
    if (unsafe.containsMatchIn(path)) return null
    return if (excluded) "!$path" else path
  }
}
