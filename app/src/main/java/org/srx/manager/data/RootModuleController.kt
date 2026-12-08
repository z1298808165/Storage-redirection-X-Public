package org.srx.manager.data

import org.srx.manager.root.ShellExecutor
import org.srx.manager.root.isSafePackageName
import org.srx.manager.root.shellQuote

private const val StatusSectionMarker = "__SRX_STATUS__"
private const val VersionSectionMarker = "__SRX_VERSION__"

data class MediaProviderRestartResult(
    val success: Boolean,
    /** srxctl 在失败时输出的 remount_reason 令牌；成功或无法解析时为 null。 */
    val failureReason: String? = null,
)

class RootModuleController(
    private val shell: ShellExecutor,
) {
  suspend fun status(): ModuleStatus = parseStatus(shell.exec(buildStatusCommand()).stdout.trim())

  suspend fun setEnabled(enabled: Boolean): Boolean {
    val result = shell.exec(buildSetEnabledCommand(enabled))
    return result.isSuccess
  }

  suspend fun restartMediaProvider(): MediaProviderRestartResult {
    val result = shell.exec(buildRestartMediaProviderCommand())
    if (result.isSuccess) return MediaProviderRestartResult(success = true)
    return MediaProviderRestartResult(
        success = false,
        failureReason = parseRemountFailReason(result.stdout),
    )
  }

  suspend fun reconcileRunningApps(packageNames: Collection<String>): Boolean {
    val packages = packageNames.filter(::isSafePackageName).distinct().sorted()
    if (packages.isEmpty()) return true
    return when (status()) {
      ModuleStatus.Disabled -> true
      ModuleStatus.RebootRequired -> false
      ModuleStatus.Unknown -> false
      ModuleStatus.Enabled ->
          shell
              .exec(
                  withSrxCtlFallback(
                      "reconcile-app ${shellQuote(packages.joinToString(","))}",
                      "exit 1",
                  )
              )
              .isSuccess
    }
  }

  suspend fun reconcileRunningApps(): Boolean =
      when (status()) {
        ModuleStatus.Disabled -> true
        ModuleStatus.RebootRequired -> false
        ModuleStatus.Enabled ->
            shell.exec(withSrxCtlFallback("reconcile-running", "exit 1")).isSuccess
        ModuleStatus.Unknown -> false
      }

  private fun parseRemountFailReason(stdout: String): String? =
      Regex("remount_reason=([a-z0-9-]+)").find(stdout)?.groupValues?.get(1)

  suspend fun ensureLogCollectors(): Boolean =
      shell.exec(buildEnsureLogCollectorsCommand()).isSuccess

  suspend fun version(): String = shell.exec(readModuleVersionCommand()).stdout.trim()

  /**
   * 一次 root 调用同时读取模块状态与版本。
   *
   * 每次 [ShellExecutor.exec] 都要新建一个 su 进程，这是概览加载里最贵的单项开销。 两条命令各自放进子 shell 并以标记行分隔，因此保持原有语义与输出，只是省掉一次
   * 进程创建。
   */
  suspend fun statusAndVersion(): Pair<ModuleStatus, String> {
    val command =
        "printf '%s\\n' ${shellQuote(StatusSectionMarker)}; " +
            "( ${buildStatusCommand()} ); " +
            "printf '%s\\n' ${shellQuote(VersionSectionMarker)}; " +
            "( ${readModuleVersionCommand()} )"
    val out = shell.exec(command).stdout
    val statusText = sectionText(out, StatusSectionMarker, VersionSectionMarker)
    val versionText = sectionText(out, VersionSectionMarker, null)
    return parseStatus(statusText) to versionText
  }

  private fun sectionText(output: String, startMarker: String, endMarker: String?): String {
    val start = output.indexOf(startMarker)
    if (start < 0) return ""
    val bodyStart = start + startMarker.length
    val end = endMarker?.let { output.indexOf(it, bodyStart) }?.takeIf { it >= 0 } ?: output.length
    return output.substring(bodyStart, end).trim()
  }

  private fun parseStatus(text: String): ModuleStatus =
      when (text) {
        "enabled" -> ModuleStatus.Enabled
        "disabled" -> ModuleStatus.Disabled
        "reboot_required" -> ModuleStatus.RebootRequired
        else -> ModuleStatus.Unknown
      }

  private fun buildStatusCommand(): String =
      "if [ -d ${shellQuote(PendingModuleDir)} ]; then echo reboot_required; else " +
          withSrxCtlFallback(
              "status",
              "boot_id=\$(cat /proc/sys/kernel/random/boot_id 2>/dev/null); " +
                  "boot_ok=\$(cat ${shellQuote("$ModuleDir/.boot_ok")} 2>/dev/null); " +
                  "boot_module_version=\$(cat ${shellQuote(BootModuleVersionPath)} 2>/dev/null); " +
                  "module_version=\$(sed -n 's/^versionCode=//p; s/^version=//p' ${shellQuote("$ModuleDir/module.prop")} 2>/dev/null | tr '\\n' ' '); " +
                  "boot_marker=${shellQuote(LogsDir)}/boot_\${boot_id}.marker; " +
                  "if [ ! -d ${shellQuote(ModuleDir)} ]; then echo unknown; " +
                  "elif [ -f ${shellQuote(RuntimeDisablePath)} ] || [ -f ${shellQuote("$ModuleDir/disable")} ]; then echo disabled; " +
                  "elif [ -n \"\$module_version\" ] && [ \"\$boot_module_version\" != \"\$module_version\" ]; then echo reboot_required; " +
                  "elif [ -n \"\$boot_id\" ] && { [ \"\$boot_ok\" = \"\$boot_id\" ] || [ -f \"\$boot_marker\" ]; }; then echo enabled; " +
                  "else echo reboot_required; fi",
          ) +
          "; fi"

  private fun buildSetEnabledCommand(enabled: Boolean): String {
    val action = if (enabled) "start" else "stop"
    val runtimeDisabled = if (enabled) "false" else "true"
    val fallback =
        if (enabled) {
          "mkdir -p ${shellQuote(ConfigDir)} ${shellQuote(LogsDir)} && rm -f ${shellQuote(RuntimeDisablePath)} ${shellQuote(ModuleDir + "/disable")} && "
        } else {
          "mkdir -p ${shellQuote(ConfigDir)} && touch ${shellQuote(RuntimeDisablePath)} ${shellQuote(ModuleDir + "/disable")} && "
        } +
            "printf '{\"runtime_disabled\":$runtimeDisabled}\\n' > ${shellQuote("$ConfigDir/runtime_state.json")}"
    return withSrxCtlFallback(action, fallback)
  }

  private fun buildRestartMediaProviderCommand(): String =
      withSrxCtlFallback("remount-running", "exit 1")

  private fun buildStorageBackendStatusCommand(): String =
      withSrxCtlFallback("host-status", "echo unknown")

  /** 读取 eBPF 监视后端状态（logs/.ebpf_state 首行）；文件缺失或内容为空时返回 null。 */
  suspend fun monitorBackendState(): EbpfMonitorState? {
    val text =
        shell
            .exec(
                "if [ -r ${shellQuote(EbpfMonitorStatePath)} ]; then head -n 1 " +
                    shellQuote(EbpfMonitorStatePath) +
                    "; fi",
            )
            .stdout
            .trim()
    if (text.isEmpty()) return null
    val reason = parseMonitorBackendReason(text)
    return when (text.substringBefore(' ')) {
      // daemon 侧：ok=全钩子挂载成功；degraded=关键钩子有缺口但会话在跑；
      // unavailable=启动失败已回退；stopped=会话已停（配置切换 / 消费线程退出）。
      "ok" -> EbpfMonitorState(running = true, detail = text)
      "degraded" -> EbpfMonitorState(running = true, degraded = true, detail = text)
      // reason 必须带出去：只有它能区分"内核真不支持 kprobe"与"探针残留 / 特定
      // errno / 正在启动"。早期实现丢掉它，界面就把所有非 running 一律说成
      // "内核不支持 kprobe"（真机实测出现过先报不支持、几秒后又变成生效）。
      "unavailable",
      "stopped" -> EbpfMonitorState(running = false, detail = text, reason = reason)
      else -> EbpfMonitorState(running = false, detail = text)
    }
  }

  /** 读取共享宿主会话状态指示；输出无法识别时返回 null，由调用方按未知处理。 */
  suspend fun storageBackendStatus(): StorageBackendStatus? {
    val status =
        parseStorageBackendStatus(shell.exec(buildStorageBackendStatusCommand()).stdout.trim())
            ?: return null
    if (!status.active) return status
    // 快照仅用于按用户拆分展示；读取失败不影响总数展示，退化为不显示拆分行。
    val userPolicyCounts =
        runCatching {
              parseHostSnapshotUserCounts(
                  shell.exec(buildHostSnapshotCommand()).stdout.trim(),
              )
            }
            .getOrDefault(emptyMap())
    return status.copy(userPolicyCounts = userPolicyCounts)
  }

  private fun buildHostSnapshotCommand(): String =
      "if [ -r ${shellQuote("$ModuleDir/tmp/fuse_host.snapshot")} ]; then cat ${shellQuote("$ModuleDir/tmp/fuse_host.snapshot")}; fi"

  /**
   * 解析共享宿主快照的 policies 行（uid:fingerprint 列表），按 Android 用户 id 分组计数； Android uid = userId * 100000 +
   * appId。快照缺失或内容为空时返回空表。
   */
  private fun parseHostSnapshotUserCounts(text: String): Map<Int, Int> {
    val policiesLine =
        text.lineSequence().firstOrNull { it.startsWith("policies=") } ?: return emptyMap()
    val body = policiesLine.removePrefix("policies=").trim()
    if (body.isEmpty()) return emptyMap()
    return body
        .split(',')
        .mapNotNull { entry ->
          entry.substringBefore(':').trim().toIntOrNull()?.let { it / 100_000 }
        }
        .groupingBy { it }
        .eachCount()
  }

  private fun parseStorageBackendStatus(text: String): StorageBackendStatus? =
      when {
        text == "inactive" -> StorageBackendStatus(active = false)
        else -> {
          val match = Regex("^active pid=(\\d+) policies=(\\d+)$").find(text) ?: return null
          StorageBackendStatus(
              active = true,
              pid = match.groupValues[1].toIntOrNull(),
              policyCount = match.groupValues[2].toIntOrNull(),
          )
        }
      }

  private fun buildEnsureLogCollectorsCommand(): String =
      withSrxCtlFallback(
          "ensure-collectors",
          "if [ -r ${shellQuote(
                "$ModuleDir/service.sh",
            )} ]; then /system/bin/sh ${shellQuote("$ModuleDir/service.sh")} >/dev/null 2>&1 & fi",
      )

  private fun readModuleVersionCommand(): String =
      "sed -n 's/^version=//p' ${shellQuote("$ModuleDir/module.prop")} 2>/dev/null | head -n 1"

  private fun withSrxCtlFallback(
      action: String,
      fallback: String,
  ): String =
      "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} $action; else $fallback; fi"
}

/** 共享宿主会话状态指示；[pid]/[policyCount] 仅在会话活跃时有值，[userPolicyCounts] 为按用户拆分的策略数。 */
data class StorageBackendStatus(
    val active: Boolean,
    val pid: Int? = null,
    val policyCount: Int? = null,
    val userPolicyCounts: Map<Int, Int> = emptyMap(),
)

/** eBPF 监视采集后端运行状态；[detail] 为状态文件原始首行，[reason] 为其中 `reason=` 的短语。 */
data class EbpfMonitorState(
    val running: Boolean,
    val degraded: Boolean = false,
    val detail: String = "",
    val reason: String = "",
)

/**
 * 从 daemon 的状态行里取 `reason=<短语>` 的值；没有该字段时返回空串。
 *
 * daemon 写入的取值：`no_tracefs`（内核无 tracefs）、`stale_probes`（同名探针残留且 规格不一致、删不掉）、`errno_<n>`（挂载失败的具体
 * errno）、`config_switch`（刚被 切到 inotify）、`thread_exit`（消费线程退出后回退）。
 */
internal fun parseMonitorBackendReason(text: String): String =
    text.split(' ').firstOrNull { it.startsWith("reason=") }?.removePrefix("reason=").orEmpty()
