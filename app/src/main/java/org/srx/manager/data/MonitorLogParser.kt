package org.srx.manager.data

import org.srx.manager.root.isSafePackageName

internal fun parseMonitorLogEntries(
    raw: String,
    filters: FileMonitorFilters? = null,
    callerUidResolver: (Int) -> String? = { null },
    labelResolver: (String) -> String = { it },
): List<LogEntry> {
  val labelCache = mutableMapOf<String, String>()
  val compiledFilters = filters?.let(::compileMonitorFilters)
  return raw.lineSequence()
      .filter { it.isNotBlank() }
      .mapNotNull { parseMonitorLogLine(it, labelCache, labelResolver, callerUidResolver) }
      .filterNot { it.path.substringAfterLast('/').matches(TempJsLogPathRegex) }
      .filterNot { it.isMediaStorePendingIntermediateRecord() }
      .filterNot { compiledFilters != null && it.matchesMonitorFilters(compiledFilters) }
      .toList()
      .coalesceMonitorLogEntries()
      .dropRequestsCoveredByAppExportRegistration()
      .asReversed()
}

private fun parseMonitorLogLine(
    line: String,
    labelCache: MutableMap<String, String>,
    labelResolver: (String) -> String,
    callerUidResolver: (Int) -> String?,
): LogEntry? {
  val rawParts = line.split('|')
  if (rawParts.size < 5) return null
  val rawExtras = mutableMapOf<String, String>()
  var ambiguous = false
  for (field in rawParts.drop(5)) {
    val index = field.indexOf('=')
    if (index <= 0) continue
    val key = field.substring(0, index)
    if (rawExtras.containsKey(key)) ambiguous = true
    else rawExtras[key] = field.substring(index + 1)
  }
  ambiguous = ambiguous || rawExtras["record_integrity"] == "ambiguous"
  val encoded = rawExtras["field_encoding"] == "percent"
  val parts = if (encoded) rawParts.map(::decodeMonitorLogField) else rawParts
  val extras = if (encoded) rawExtras.mapValues { decodeMonitorLogField(it.value) } else rawExtras
  if (extras["op"] == "monitor_watch") return null
  val ret = extras["ret"]?.toIntOrNull()
  val ok = !ambiguous && (ret?.let { it >= 0 } ?: !line.contains("error", true))
  val resultGroup = if (ambiguous) "unknown:log_fields" else monitorResultGroup(ok, extras)
  val processPkg = parts.getOrNull(1).orEmpty()
  val callerPkg = if (ambiguous) "-" else parts.getOrNull(2).orEmpty()
  val watchPkg = extras["watch_package"].orEmpty()
  val identifyMethod = if (ambiguous) "unknown" else extras["identify_method"].orEmpty()
  val identifyReliability = if (ambiguous) "none" else extras["identify_reliability"].orEmpty()
  val callerBoundary = if (ambiguous) "unverified" else extras["caller_boundary"].orEmpty()
  val isExecutor = callerBoundary.isNotBlank() || identifyMethod == "executor"
  // 早期选择器记录以 save_group 标记返回的目标，原生 Provider 的实际打开没有该标记。
  val pickerResult = identifyMethod == "saf_provider" && extras.containsKey("save_group")
  val rawOperation =
      if (pickerResult) "saf_select" else extras["op"] ?: parts.getOrNull(3).orEmpty()
  val eventRole =
      if (rawOperation == "saf_select") "selection"
      else inferMonitorEventRole(extras["event_role"], identifyMethod, rawOperation)
  val correlationId = extras["correlation_id"].orEmpty()
  val observerPackage = extras["observer_package"].orEmpty()
  val source = extras["source"].orEmpty()
  val decision = extras["action"].orEmpty()
  val filterOperation = if (pickerResult) rawOperation else extras["op_filter"] ?: rawOperation
  val operationIntent = monitorOperationIntent(filterOperation)
  val landingPath = normalizeMonitorLogPath(parts.getOrNull(4).orEmpty())
  val isModuleExport = !ambiguous && isModuleExportRecord(extras, processPkg, callerPkg, watchPkg)
  val pkg =
      if (isModuleExport) ModulePackageName
      else if (isExecutor || identifyMethod == "shared_uid") callerPkg
      else selectMonitorDisplayPackage(processPkg, callerPkg, watchPkg, identifyMethod)
  // 无点原生身份且记录带 caller_uid 时，uid 是内核层面的发起方证据：按 uid 反查
  // 单包名补齐显示（旧记录没有 native 侧的 caller_uid 反查补强，这里兜底）。
  // 反查结果落到中间层或共享组（多包）时维持原身份。
  val refinedPkg =
      if (!isModuleExport && !isExecutor && identifyMethod != "shared_uid" && !pkg.contains('.')) {
        extras["caller_uid"]
            ?.toIntOrNull()
            ?.takeIf { it >= 10_000 }
            ?.let(callerUidResolver)
            ?.takeIf { resolved -> resolved.contains('.') && !resolved.isIntermediateLogPackage() }
            ?: pkg
      } else {
        pkg
      }
  // 归因不可靠、展示包又落在系统代写中间层时，不再把中间层应用当成来源。
  // 监视记录的落盘进程是 MediaProvider / 相册选择器这类代写进程：直接显示它的
  // 标签会让用户以为文件是那个系统应用写出来的（issue #2 反馈“显示为媒体选择工具”），
  // 而实际调用方是当时在场、无法归因的第三方应用。这类记录统一标注来源未知，
  // 中间层进程仍通过详情里的“进程”字段保留。
  val unattributedIntermediateSource =
      !isModuleExport &&
          refinedPkg.isIntermediateLogPackage() &&
          (identifyMethod == "unknown" || identifyReliability == "none")
  val operation =
      if (isModuleExport) "export"
      else formatMonitorLogOperationBadge(rawOperation.ifBlank { filterOperation })
  return LogEntry(
      timestamp = parts[0],
      timeText = parts[0].takeIf { it.length >= 16 }?.substring(11, 16) ?: "--:--",
      processPackage = processPkg,
      callerPackage = callerPkg,
      packageName = refinedPkg,
      label =
          when {
            ambiguous -> UnattributedSourceLabel
            isModuleExport -> ModuleDisplayLabel
            unattributedIntermediateSource -> UnattributedSourceLabel
            isExecutor || identifyMethod == "shared_uid" -> refinedPkg
            else -> resolveCachedLabel(refinedPkg, labelCache, labelResolver)
          },
      operation = operation,
      action =
          if (isModuleExport) describeModuleExportOperation(extras)
          else describeMonitorOperation(filterOperation),
      path = landingPath,
      ok = ok,
      errorText =
          if (ambiguous) "结果未知：日志字段冲突" else if (ok) "" else describeMonitorFailure(ret, extras),
      fromPath = extras["from"].orEmpty(),
      backendPath = extras["backend"].orEmpty(),
      landingPath = landingPath,
      watchPackage = watchPkg,
      identifyMethod = identifyMethod,
      identifyReliability = identifyReliability,
      callerUid = extras["caller_uid"]?.toIntOrNull(),
      callerPid = extras["caller_pid"]?.toIntOrNull(),
      callerStartTime = extras["caller_start_time"]?.toLongOrNull(),
      callerContext = extras["caller_context"].orEmpty(),
      callerBoundary = callerBoundary,
      nativeIdentity = extras["native"].orEmpty(),
      eventRole = eventRole,
      correlationId = correlationId,
      observerPackage = observerPackage,
      source = source,
      resultGroup = resultGroup,
      filterOperation = filterOperation,
      operationIntent = operationIntent,
      decision = decision,
      isModuleExportRecord = isModuleExport,
  )
}

internal fun encodeMonitorLogField(value: String): String =
    value.replace("%", "%25").replace("|", "%7C").replace("\r", "%0D").replace("\n", "%0A")

private fun decodeMonitorLogField(value: String): String =
    value.replace("%7C", "|").replace("%0D", "\r").replace("%0A", "\n").replace("%25", "%")

private fun inferMonitorEventRole(
    explicitRole: String?,
    identifyMethod: String,
    rawOperation: String,
): String {
  if (explicitRole == "request" || explicitRole == "observation") return explicitRole
  if (
      identifyMethod == "media_provider_fallback" ||
          identifyMethod == "daemon_inotify" ||
          rawOperation == "inotify"
  ) {
    return "observation"
  }
  if (
      identifyMethod == "caller" ||
          identifyMethod == "provider_open" ||
          identifyMethod == "provider_mkdir" ||
          identifyMethod == "saf_provider" ||
          rawOperation.startsWith("provider_open")
  ) {
    return "request"
  }
  return "request"
}

private fun resolveCachedLabel(
    packageName: String,
    cache: MutableMap<String, String>,
    labelResolver: (String) -> String,
): String {
  if (packageName.isBlank() || packageName == "-") return packageName
  if (packageName == ModulePackageName) return ModuleDisplayLabel
  return cache.getOrPut(packageName) { labelResolver(packageName) }
}

private fun selectMonitorDisplayPackage(
    processPkg: String,
    callerPkg: String,
    watchPkg: String,
    identifyMethod: String,
): String {
  val callerIdentity =
      callerPkg.takeIf {
        it != processPkg && it != "-" && it.isNotBlank() && !it.isIntermediateLogPackage()
      }
  return listOf(
          callerIdentity?.takeIf { it.contains('.') },
          watchPkg.takeIf { identifyMethod == "watch_package" && !it.isIntermediateLogPackage() },
          callerPkg.takeIf { !it.isIntermediateLogPackage() },
          processPkg.takeIf { !it.isIntermediateLogPackage() },
          // 无点原生身份（如 MT 管理器 root 复制时 helper 进程的 basename mtio）：
          // 归因链已经抓到调用方，只是身份是原生 basename。落盘进程又是媒体组件
          // 时不能退回其标签（issue #2：.boot_ok 因此显示成“媒体选择工具”），
          // 保留原身份展示，详情里的 caller_uid / native 字段仍可核查。
          callerIdentity?.takeIf { processPkg.isIntermediateLogPackage() },
          callerPkg,
          processPkg,
      )
      .firstOrNull {
        isSinglePackageName(it.orEmpty()) ||
            // 无点原生身份仅在落盘进程为媒体组件时入选（见上方 callerIdentity 分支）。
            it == callerIdentity && processPkg.isIntermediateLogPackage()
      } ?: processPkg
}

private fun isSinglePackageName(value: String): Boolean =
    isSafePackageName(value) && value.contains('.')

private fun String?.isIntermediateLogPackage(): Boolean {
  val value = this.orEmpty()
  return value == "com.google.android.providers.media.module" ||
      value == "com.android.providers.media.module" ||
      value == "com.android.providers.media" ||
      value == "com.android.providers.downloads" ||
      value == "com.android.providers.downloads.ui" ||
      value == "com.android.externalstorage" ||
      value == "com.android.mtp" ||
      value.contains(".documentsui") ||
      value.contains("photopicker") ||
      value.contains("mediapicker")
}

private fun isModuleExportRecord(
    extras: Map<String, String>,
    processPkg: String,
    callerPkg: String,
    watchPkg: String,
): Boolean =
    extras["identify_method"] == "module_export" ||
        extras["source"] == "webui_export" ||
        extras["source"] == "webui_backup" ||
        listOf(processPkg, callerPkg, watchPkg).any { it == ModulePackageName }

private fun String.isDiagnosticLogArchivePath(): Boolean =
    substringAfterLast('/').matches(DiagnosticLogArchiveRegex)

private fun String?.isManagerAppPackage(): Boolean =
    this == "org.srx.manager" || this == "org.srx.manager.debug"

private fun describeModuleExportOperation(extras: Map<String, String>): String =
    when (extras["export_kind"].orEmpty().lowercase()) {
      "backup" -> "备份导出"
      "diagnostic",
      "logs",
      "log" -> "日志包导出"
      else ->
          when (extras["source"]) {
            "webui_backup" -> "备份导出"
            "webui_export" -> "日志包导出"
            else -> "模块导出"
          }
    }

// 打开类操作必须按 read/write/create 意图分别描述：读取探测和创建落点是不同行为，
// 统一写成创建会把相册、扫描器的目录读取误报成创建。
private fun describeMonitorOperation(op: String): String {
  val value = op.lowercase()
  val intent = monitorOperationIntent(value)
  return when (value.monitorOperationBaseName()) {
    "saf_select" -> "已选择保存位置"
    "provider_open" ->
        when (intent) {
          "read" -> "Provider 读取请求"
          "write" -> "Provider 写入请求"
          "create" -> "Provider 创建请求"
          else -> "Provider 打开请求"
        }
    "open",
    "openat",
    "openat2" ->
        when (intent) {
          "read" -> "文件读取请求"
          "write" -> "文件写入请求"
          "create" -> "带创建意图的文件打开"
          else -> "文件打开请求"
        }
    "mkdir",
    "mkdirat" -> "目录创建请求"
    "mknod",
    "mknodat" -> "文件节点创建请求"
    // eBPF 后端产出的操作名（目录树侧同样会用 delete/rename）。
    "delete",
    "remove",
    "unlink",
    "unlinkat",
    "rmdir" -> "删除请求"
    "rename",
    "renameat",
    "renameat2",
    "move" -> "重命名请求"
    "attrib" -> "属性变更"
    "create",
    "fuse_create",
    "inotify" -> "创建类文件操作"
    else -> if (op.isBlank()) "文件操作记录" else "文件操作：$op"
  }
}

private fun String.monitorOperationBaseName(): String =
    lowercase().removeSuffix(":create").removeSuffix(":write").removeSuffix(":read")

private fun formatMonitorLogOperationBadge(op: String): String {
  val value = op.trim().lowercase()
  if (value.isBlank()) return "unknown"
  return value.monitorOperationBaseName()
}

private fun monitorOperationIntent(operation: String): String {
  val trimmed = operation.trim()
  Regex(":(read|write|create|delete|rename)$", RegexOption.IGNORE_CASE)
      .find(trimmed)
      ?.groupValues
      ?.get(1)
      ?.lowercase()
      ?.let {
        return it
      }
  // 只有 op、没有 op_filter 的记录（remove/rename/mkdir）按操作名兜底归类，
  // 否则这些记录在「意图」过滤里永远落空。
  return when (trimmed.lowercase()) {
    "remove",
    "unlink",
    "unlinkat",
    "rmdir",
    "delete" -> "delete"
    "rename",
    "renameat",
    "move" -> "rename"
    "mkdir",
    "mkdirat" -> "create"
    // FUSE 层的创建操作，op_filter 里没有 :create 后缀，只能按名字归类。
    "create",
    "fuse_create",
    "fuse_monitor_create",
    "mknod",
    "mknodat" -> "create"
    else -> ""
  }
}

private fun describeMonitorFailure(ret: Int?, extras: Map<String, String>): String {
  if (ret != null && ret >= 0) return ""
  if (extras["deny_reason"] == "read_only_rule") {
    return "失败：命中只读模式规则"
  }
  return describeMonitorErrno(ret, extras["errno"]?.toIntOrNull())
}

private fun describeMonitorErrno(ret: Int?, errno: Int?): String {
  if (ret != null && ret >= 0) return ""
  return when (errno) {
    1 -> "失败：无权限"
    2 -> "失败：路径不存在"
    13 -> "失败：权限被拒绝"
    20 -> "失败：不是目录"
    21 -> "失败：是目录"
    28 -> "失败：空间不足"
    30 -> "失败：只读文件系统"
    107 -> "失败：传输端未连接"
    null,
    0 -> "失败"
    else -> "失败 errno=$errno"
  }
}

private fun normalizeMonitorLogPath(path: String): String {
  val value = path.removePrefix("file://")
  val name = value.substringAfterLast('/')
  return if (name.matches(TempJsLogPathRegex)) {
    value.substringBeforeLast('/', "") + "/" + name.removePrefix(".").removeSuffix(".js")
  } else {
    value
  }
}

private fun List<LogEntry>.coalesceMonitorLogEntries(): List<LogEntry> {
  val groupIndices = HashMap<String, Int>()
  val ordered = mutableListOf<LogEntry>()
  for (entry in this) {
    if (entry.operation == "saf_select") {
      ordered += entry
      continue
    }
    val correlatedIndex =
        if (entry.correlationId.isBlank()) -1
        else ordered.indexOfFirst { mergeCorrelatedObservation(it, entry) != null }
    if (correlatedIndex >= 0) {
      ordered[correlatedIndex] = mergeCorrelatedObservation(ordered[correlatedIndex], entry)!!
      groupIndices[ordered[correlatedIndex].coalesceKey()] = correlatedIndex
      continue
    }
    val createWriteIndex = ordered.indexOfFirst { mergeFuseCreateWriteDuplicate(it, entry) != null }
    if (createWriteIndex >= 0) {
      ordered[createWriteIndex] = mergeFuseCreateWriteDuplicate(ordered[createWriteIndex], entry)!!
      continue
    }
    val key = entry.coalesceKey()
    if (key.isEmpty()) {
      ordered += entry
      continue
    }
    val uncorrelatedIndex =
        ordered.indexOfFirst { mergeUncorrelatedRequestObservation(it, entry) != null }
    if (uncorrelatedIndex >= 0) {
      ordered[uncorrelatedIndex] =
          mergeUncorrelatedRequestObservation(ordered[uncorrelatedIndex], entry)!!
      groupIndices[ordered[uncorrelatedIndex].coalesceKey()] = uncorrelatedIndex
      continue
    }
    val existingIndex = groupIndices[key]
    if (existingIndex == null) {
      groupIndices[key] = ordered.size
      ordered += entry
      continue
    }
    val existing = ordered[existingIndex]
    val correlated = mergeCorrelatedObservation(existing, entry)
    if (correlated != null) {
      ordered[existingIndex] = correlated
      continue
    }
    val uncorrelatedObservation = mergeUncorrelatedRequestObservation(existing, entry)
    if (uncorrelatedObservation != null) {
      ordered[existingIndex] = uncorrelatedObservation
      continue
    }
    val best = preferMonitorLogEntry(existing, entry)
    if (best !== existing) {
      ordered[existingIndex] = best
    }
  }
  return ordered
}

private fun mergeFuseCreateWriteDuplicate(
    existing: LogEntry,
    candidate: LogEntry,
): LogEntry? {
  if (!existing.ok || !candidate.ok) return null
  if (existing.eventRole != "request" || candidate.eventRole != "request") return null
  if (existing.requestIdentityKey() != candidate.requestIdentityKey()) return null
  if (existing.packageName != candidate.packageName) return null
  if (existing.identifyMethod !in setOf("fuse_redirect", "fuse_monitor_only")) return null
  if (candidate.identifyMethod != existing.identifyMethod || candidate.source != existing.source) {
    return null
  }
  if (existing.timestamp.take(19) != candidate.timestamp.take(19)) return null
  val existingBackend = existing.backendPath.normalizedMonitorPath()
  val candidateBackend = candidate.backendPath.normalizedMonitorPath()
  if (existingBackend.isBlank() || existingBackend != candidateBackend) return null
  val existingOperation =
      existing.filterOperation.ifBlank { existing.operation }.normalizedMonitorOperation()
  val candidateOperation =
      candidate.filterOperation.ifBlank { candidate.operation }.normalizedMonitorOperation()
  if (setOf(existingOperation, candidateOperation) != setOf("create", "write")) return null
  val create = if (existingOperation == "create") existing else candidate
  val rawCreateOperation = create.filterOperation.ifBlank { create.operation }.lowercase()
  val action =
      if (rawCreateOperation == "create" || rawCreateOperation == "fuse_create") {
        "创建并写入"
      } else {
        "打开并写入"
      }
  return create.copy(action = action)
}

private fun LogEntry.coalesceKey(): String {
  val finalPath = coalescePathIdentity()
  if (finalPath.isBlank()) return ""
  val isDiagnosticArchive = finalPath.isDiagnosticLogArchivePath()
  val coalescePath = finalPath.diagnosticArchiveCoalescePath().normalizedStoragePathForCoalesce()
  val op =
      if (source == "mount_prep") "mount_prep"
      else if (isDiagnosticArchive) "diagnostic_export"
      else filterOperation.ifBlank { operation }.normalizedMonitorOperation()
  val correlation = correlationId.takeIf { it.isNotBlank() }
  if (correlation != null) {
    // 请求与观察先按相关 ID 配对；未配对的不同请求仍须保留各自任务身份。
    return "correlation|$correlation|${requestIdentityKey()}|${coalesceResultGroup()}"
  }
  return listOf(
          timestamp.take(16),
          coalescePath.replace(Regex("^/storage/emulated/\\d+/"), "/storage/emulated/*/"),
          op,
          coalesceResultGroup(),
          requestIdentityKey(),
      )
      .joinToString("|")
}

private fun LogEntry.requestIdentityKey(): String =
    if (eventRole != "request") "*"
    else
        listOf(
                "request",
                packageName,
                callerUid,
                callerPid,
                callerStartTime,
                callerContext,
                callerBoundary,
                nativeIdentity,
                when (identifyMethod) {
                  "shared_uid",
                  "executor" -> identifyMethod
                  else -> "app"
                },
            )
            .joinToString(":")

private fun LogEntry.coalescePathIdentity(): String {
  val backend = backendPath.normalizedMonitorPath()
  if (backend.isNotBlank()) return backend
  val finalPath = landingPath.ifBlank { path }.normalizedMonitorPath()
  if (finalPath.isBlank()) return ""
  if (fromPath.isNotBlank() && source.isFuseOrMappedCreateSource()) {
    return fromPath.normalizedMonitorPath()
  }
  return finalPath
}

private fun mergeCorrelatedObservation(
    existing: LogEntry,
    candidate: LogEntry,
): LogEntry? {
  if (existing.correlationId.isBlank() || existing.correlationId != candidate.correlationId) {
    return null
  }
  val request =
      when {
        existing.eventRole == "request" && candidate.eventRole == "observation" -> existing
        existing.eventRole == "observation" && candidate.eventRole == "request" -> candidate
        else -> return null
      }
  val observation = if (request === existing) candidate else existing
  return request.copy(
      observerPackage = observation.observerPackage.ifBlank { request.observerPackage },
      observationCount = request.observationCount + maxOf(1, observation.observationCount),
  )
}

private fun mergeUncorrelatedRequestObservation(
    existing: LogEntry,
    candidate: LogEntry,
): LogEntry? {
  val request =
      when {
        existing.eventRole == "request" && candidate.eventRole == "observation" -> existing
        existing.eventRole == "observation" && candidate.eventRole == "request" -> candidate
        else -> return null
      }
  val observation = if (request === existing) candidate else existing
  // 双链独立归属到同一应用的重复（2026-12-05 ishtar）：请求链 caller 归属与观察链
  // provider_open / executor 归属同秒同路径且身份一致时，是同一物理动作的两面。
  // 观察链的 correlation_id 只标注提示链会话号，请求行不带该 id，correlated 合并
  // 够不着这对记录；归属一致即可合并——保留请求行（显示调用方），观察计数 +1。
  // 归属比对用请求行的 native=（eBPF 执行者反查包名，与观察链 packageName 同源）。
  val callerAttributedPair =
      request.correlationId.isBlank() &&
          request.identifyMethod == "caller" &&
          request.identifyReliability == "high" &&
          request.nativeIdentity.isNotBlank() &&
          request.nativeIdentity == observation.packageName &&
          observation.identifyMethod in setOf("provider_open", "provider_mkdir", "executor")
  if (!callerAttributedPair) {
    if (request.correlationId.isNotBlank() || observation.correlationId.isNotBlank()) return null
    if (request.identifyReliability != "high") return null
    val isFuseRequest =
        request.identifyMethod in setOf("fuse_redirect", "fuse_monitor_only") &&
            request.source in
                setOf(
                    "path_mapping",
                    "redirect_root",
                    "sandbox_path",
                    "fuse_redirect",
                    "fuse_monitor_only",
                )
    val isProviderRequest =
        request.identifyMethod in setOf("provider_open", "provider_mkdir", "saf_provider")
    if (!isFuseRequest && !isProviderRequest) return null
    val observationMethods =
        if (isFuseRequest) setOf("daemon_inotify")
        else setOf("media_provider_fallback", "daemon_inotify")
    if (observation.identifyMethod !in observationMethods) return null
  }
  if (request.timestamp.take(19) != observation.timestamp.take(19)) return null
  if (
      request.coalescePathIdentity().normalizedStoragePathForCoalesce().trimEnd('/') !=
          observation.coalescePathIdentity().normalizedStoragePathForCoalesce().trimEnd('/')
  ) {
    return null
  }
  return request.copy(
      observerPackage = observation.observerPackage.ifBlank { request.observerPackage },
      observationCount = request.observationCount + maxOf(1, observation.observationCount),
  )
}

private fun preferMonitorLogEntry(existing: LogEntry, candidate: LogEntry): LogEntry =
    when {
      candidate.shouldPreferRequestPathRecordOver(existing) -> candidate
      existing.shouldPreferRequestPathRecordOver(candidate) -> existing
      candidate.logRank() > existing.logRank() -> candidate
      else -> existing
    }

// SAF 导出的同一动作会落两条记录（2026-12-05 ishtar）：本 app 导出成功后补记的
// 登记行（identify_method=caller/high、source=app_export|app_backup）与 MP 代写
// 产生的请求行（caller_pid 只能命中 com.android.externalstorage 这类 SAF 中间层
// ——App 经 SAF 跨进程发起导出，归属链断在 SAF，MP 看到的直接 caller 是代写执行
// 者而非真实发起者）。登记行才是真实发起者，时间窗内同路径且归属落在中间层的
// 请求行一律并入登记行丢弃；登记行缺席时不丢，中间层仍是当时可得的最准确身份。
// 时间窗按分钟对齐：登记行在导出成功后落盘，与 MP 请求行常跨秒边界
// （2026-12-05 ishtar 180656：MP 行 18:06:32、登记行 18:06:33），按秒精确匹配
// 会漏配；且导出文件名自带秒级时间戳，同分钟同路径不可能是另一次导出。
private fun List<LogEntry>.dropRequestsCoveredByAppExportRegistration(): List<LogEntry> {
  val registrationKeys =
      filter { it.isAppExportRegistrationRecord() }.map { it.exportActionIdentity() }.toSet()
  if (registrationKeys.isEmpty()) return this
  return filterNot {
    it.eventRole == "request" &&
        !it.isAppExportRegistrationRecord() &&
        it.exportAttributionFallsToIntermediate() &&
        it.exportActionIdentity() in registrationKeys
  }
}

private fun LogEntry.isAppExportRegistrationRecord(): Boolean =
    source in setOf("app_export", "app_backup") &&
        identifyMethod == "caller" &&
        identifyReliability == "high" &&
        (processPackage.isManagerAppPackage() || callerPackage.isManagerAppPackage())

private fun LogEntry.exportAttributionFallsToIntermediate(): Boolean =
    processPackage.isIntermediateLogPackage() ||
        callerPackage.isIntermediateLogPackage() ||
        packageName.isIntermediateLogPackage()

private fun LogEntry.exportActionIdentity(): String =
    timestamp.take(16) +
        "|" +
        coalescePathIdentity()
            .diagnosticArchiveCoalescePath()
            .normalizedStoragePathForCoalesce()
            .trimEnd('/')

private fun LogEntry.shouldPreferRequestPathRecordOver(other: LogEntry): Boolean =
    hasRequestPathRecord() && other.isIntermediateCreateOpenRecord()

private fun LogEntry.hasRequestPathRecord(): Boolean =
    fromPath.isNotBlank() &&
        fromPath != (landingPath.ifBlank { path }) &&
        source.isFuseOrMappedCreateSource()

private fun LogEntry.isIntermediateCreateOpenRecord(): Boolean =
    processPackage.isIntermediateLogPackage() &&
        fromPath.isBlank() &&
        filterOperation.ifBlank { operation }.normalizedMonitorOperation() == "create"

private fun LogEntry.isMediaStorePendingIntermediateRecord(): Boolean =
    listOf(path, landingPath, backendPath).any { it.isMediaStorePendingPath() }

private fun String?.isMediaStorePendingPath(): Boolean {
  val name = this.orEmpty().substringAfterLast('/')
  val tail = name.removePrefix(".pending-")
  return tail.length != name.length &&
      tail.indexOf('-').let { index -> index >= 0 && index + 1 < tail.length }
}

private fun String.isFuseOrMappedCreateSource(): Boolean =
    this == "fuse_redirect" ||
        this == "fuse_monitor_only" ||
        this == "path_mapping" ||
        this == "redirect_root" ||
        this == "read_only_path" ||
        this == "sandbox_path"

private fun LogEntry.coalesceResultGroup(): String {
  if (resultGroup.isNotBlank()) return resultGroup
  return if (ok) "ok" else "error:${errorText.ifBlank { "unknown" }}"
}

private fun monitorResultGroup(ok: Boolean, extras: Map<String, String>): String =
    if (ok) {
      "ok"
    } else if (extras["deny_reason"] == "read_only_rule") {
      "deny:read_only_rule"
    } else {
      "error:${extras["errno"].orEmpty().ifBlank { "unknown" }}"
    }

private fun LogEntry.logRank(): Int {
  var score = 0
  if (ok) score += 1000
  if ((landingPath.ifBlank { path }).isDiagnosticLogArchivePath()) {
    if (packageName.isManagerAppPackage() || callerPackage.isManagerAppPackage()) score += 420
    if (isModuleExportRecord) score += 260
  }
  if (fromPath.isNotBlank()) score += 80
  if (source == "path_mapping" && identifyMethod == "daemon_inotify") score += 160
  if (source == "read_only_path" && identifyMethod == "media_provider_fallback") score -= 140
  if (callerPackage.isNotBlank() && callerPackage != "-" && callerPackage != processPackage) {
    score += if (callerPackage.isIntermediateLogPackage()) 30 else 260
  }
  if (
      identifyMethod == "watch_package" &&
          watchPackage.isNotBlank() &&
          watchPackage != "-" &&
          watchPackage != processPackage
  ) {
    score += if (watchPackage.isIntermediateLogPackage()) 20 else 140
  }
  score +=
      when (identifyMethod) {
        "caller" -> 220
        "module_export" -> 220
        "provider_open" -> 210
        "fuse_redirect" -> 205
        "fuse_monitor_only" -> 215
        "recent_private_caller" -> 200
        "recent_private_owner" -> 185
        "recent_caller" -> 180
        "watch_package" -> 170
        "java_stack",
        "stack" -> 150
        "path_config" -> 120
        "daemon_inotify" -> 100
        "media_provider_fallback" -> 70
        "path_owner",
        "owner_uid" -> 60
        "shared_uid" -> 10
        else -> 20
      }
  score +=
      when (identifyReliability) {
        "high" -> 40
        "medium" -> 25
        "fallback" -> 5
        else -> 0
      }
  if (packageName.isIntermediateLogPackage()) score -= 80
  if (
      source == "allowed_real_path" &&
          watchPackage.isNotBlank() &&
          identifyMethod != "watch_package"
  ) {
    score -= 220
  }
  return score
}

private fun String.normalizedMonitorPath(): String =
    normalizeMonitorLogPath(this).replace(Regex("^file://", RegexOption.IGNORE_CASE), "")

private fun String.normalizedStoragePathForCoalesce(): String =
    normalizedMonitorPath().replace(Regex("^/data/media/(\\d+)/")) {
      "/storage/emulated/${it.groupValues[1]}/"
    }

private fun String.diagnosticArchiveCoalescePath(): String =
    if (isDiagnosticLogArchivePath()) {
      "/storage/emulated/*/Download/" + substringAfterLast('/')
    } else {
      this
    }

private fun String.normalizedMonitorOperation(): String =
    lowercase().removeSuffix(":create").removeSuffix(":write").removeSuffix(":read").let {
      if (
          it == "open" ||
              it == "openat" ||
              it == "openat2" ||
              it == "provider_open" ||
              it == "create" ||
              it == "fuse_create" ||
              it == "inotify" ||
              it == "export"
      )
          "create"
      else it
    }

private data class CompiledMonitorFilters(
    val operations: List<String>,
    val paths: List<CompiledMonitorPathRule>,
)

private data class CompiledMonitorPathRule(
    val pattern: String,
    val subtreeBase: String?,
    val hasWildcard: Boolean,
)

private fun compileMonitorFilters(filters: FileMonitorFilters): CompiledMonitorFilters =
    CompiledMonitorFilters(
        operations =
            filters.excludedOperations.mapNotNull { rule ->
              rule.trim().lowercase().takeIf { it.isNotBlank() && '/' !in it }
            },
        paths =
            filters.excludedPaths.mapNotNull { rule ->
              val pattern =
                  SrxConfigNormalizer.sanitizeMonitorFilterPath(rule, allowLegacyAbsolute = true)
              pattern.takeIf(String::isNotBlank)?.let {
                CompiledMonitorPathRule(
                    pattern = it,
                    subtreeBase = it.removeSuffix("/**").takeIf { base -> base != it },
                    hasWildcard = it.hasMonitorWildcard(),
                )
              }
            },
    )

private fun LogEntry.matchesMonitorFilters(filters: CompiledMonitorFilters): Boolean {
  val operation = filterOperation.ifBlank { operation }.trim().lowercase()
  // 意图规则写成 *:read / *:delete 这类通配：remove、rename 的操作名里不带
  // :delete/:rename，只按操作名匹配会让这些规则永远不命中，这里额外用
  // operationIntent（已按操作名兜底归类）再判一次。
  val intent = operationIntent.trim().lowercase()
  val operationMatched =
      operation.isNotBlank() &&
          filters.operations.any { pattern ->
            wildcardMatches(pattern, operation) || (intent.isNotBlank() && pattern == "*:$intent")
          }
  if (operationMatched) return true

  val paths = listOf(path, landingPath, fromPath, backendPath)
  return filters.paths.any { rule -> paths.any { path -> monitorPathFilterMatches(rule, path) } }
}

private fun monitorPathFilterMatches(rule: CompiledMonitorPathRule, path: String): Boolean {
  val relative = monitorFilterRelativePath(path)
  if (relative.isBlank()) return false
  if (!rule.hasWildcard) {
    return relative == rule.pattern || relative.startsWith("${rule.pattern}/")
  }
  if (wildcardMatches(rule.pattern, relative)) return true
  return rule.subtreeBase?.let { base -> wildcardMatches(base, relative) } == true
}

private fun monitorFilterRelativePath(path: String): String {
  var value =
      normalizeMonitorLogPath(path).replace('\\', '/').replace(Regex("/+"), "/").removeSuffix("/")
  if (value.isBlank()) return ""
  value = value.replace(Regex("^/sdcard(?=/|$)"), "/storage/emulated/0")
  value = value.replace(Regex("^/storage/self/primary(?=/|$)"), "/storage/emulated/0")
  value =
      value.replace(Regex("^/data/media/(\\d+)(?=/|$)")) { match ->
        "/storage/emulated/${match.groupValues[1]}"
      }
  val match = Regex("^/storage/emulated/\\d+/(.+)$").find(value) ?: return ""
  val relative = match.groupValues[1].trim('/')
  if (relative.isBlank() || relative.split('/').any { it == "." || it == ".." }) return ""
  return relative
}

private fun String.hasMonitorWildcard(): Boolean = '*' in this || '?' in this

private fun wildcardMatches(pattern: String, value: String): Boolean {
  var patternIndex = 0
  var valueIndex = 0
  var starIndex = -1
  var starValueIndex = -1
  while (valueIndex < value.length) {
    when {
      patternIndex < pattern.length &&
          (pattern[patternIndex] == '?' || pattern[patternIndex] == value[valueIndex]) -> {
        patternIndex += 1
        valueIndex += 1
      }
      patternIndex < pattern.length && pattern[patternIndex] == '*' -> {
        starIndex = patternIndex
        patternIndex += 1
        starValueIndex = valueIndex
      }
      starIndex >= 0 -> {
        patternIndex = starIndex + 1
        starValueIndex += 1
        valueIndex = starValueIndex
      }
      else -> return false
    }
  }
  while (patternIndex < pattern.length && pattern[patternIndex] == '*') patternIndex += 1
  return patternIndex == pattern.length
}

private val TempJsLogPathRegex = Regex("^\\.[^/]+\\.js$", RegexOption.IGNORE_CASE)
private val DiagnosticLogArchiveRegex =
    Regex("^storage-redirect-x-logs-.+\\.tar\\.gz$", RegexOption.IGNORE_CASE)
private const val ModulePackageName = "storage.redirect.x"
private const val ModuleDisplayLabel = "存储重定向X"
private const val UnattributedSourceLabel = "未知来源"
