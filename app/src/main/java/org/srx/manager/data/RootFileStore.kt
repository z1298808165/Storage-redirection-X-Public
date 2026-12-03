package org.srx.manager.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.srx.manager.root.ShellExecutor
import org.srx.manager.root.base64Utf8
import org.srx.manager.root.shellQuote

data class DiagnosticArchiveProgress(
    val percent: Int,
    val phase: String,
    val message: String,
)

class RootFileStore(
    private val shell: ShellExecutor,
) {
  suspend fun read(path: String): String = shell.exec("cat ${shellQuote(path)} 2>/dev/null").stdout

  suspend fun readOptionalConfig(path: String): String? {
    val dir = shellQuote(path.substringBeforeLast('/'))
    val file = shellQuote(path)
    val result =
        shell.exec(
            "[ -d $dir ] && [ -x $dir ] || exit 1; [ -e $file ] || exit 44; [ -f $file ] && [ -r $file ] || exit 1; cat $file"
        )
    if (result.code == 44) return null
    if (!result.isSuccess)
        throw java.io.IOException("读取 $path 失败 (${result.code}) ${result.stderr}")
    return result.stdout
  }

  suspend fun readTail(path: String, lines: Int): String {
    val safeLines = lines.coerceIn(1, MaxTailLines)
    return shell.exec("tail -n $safeLines ${shellQuote(path)} 2>/dev/null").stdout
  }

  suspend fun readAllWithBackups(path: String): String {
    val quotedPath = shellQuote(path)
    return shell
        .exec(
            "base=$quotedPath; " +
                "{ for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
                "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; " +
                "printf '%s\\t%s\\n' \"\$suffix\" \"\$f\"; done | sort -rn | " +
                "while IFS=\"\$(printf '\\t')\" read -r _ f; do cat \"\$f\"; done; " +
                "cat \"\$base\" 2>/dev/null; }"
        )
        .stdout
  }

  suspend fun readTailWithBackups(path: String, lines: Int): String {
    val safeLines = lines.coerceIn(1, MaxTailLines)
    val quotedPath = shellQuote(path)
    return shell
        .exec(
            "base=$quotedPath; " +
                "{ for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
                "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; " +
                "printf '%s\\t%s\\n' \"\$suffix\" \"\$f\"; done | sort -rn | " +
                "while IFS=\"\$(printf '\\t')\" read -r _ f; do cat \"\$f\"; done; " +
                "cat \"\$base\" 2>/dev/null; } | tail -n $safeLines"
        )
        .stdout
  }

  /**
   * 一次性 dump 所有应用配置。
   *
   * 早先的实现对每个配置文件各起一次 `cat`：56 个应用就是 56 次 fork，在这台设备上实测要 1.9～2.0s， 与配置体积无关（输出只有 18KB）。改成单个 awk
   * 进程顺带打印文件边界标记后，同一份数据降到 0.2s 量级， 标记格式与逐文件 `cat` 完全一致，解析端无需改动。
   */
  suspend fun readConfiguredAppConfigDump(): String {
    val result =
        shell.exec(
            "[ -d ${shellQuote(ModuleDir)} ] && [ -r ${shellQuote(ModuleDir)} ] || exit 1; " +
                "[ -d ${shellQuote(ConfigDir)} ] || exit 44; [ -r ${shellQuote(ConfigDir)} ] || exit 1; " +
                "[ -d ${shellQuote(AppsDir)} ] || exit 44; cd ${shellQuote(AppsDir)} || exit 1; " +
                "[ -r . ] && [ -x . ] || exit 1; set -- ./*.json; " +
                "[ -e \"\$1\" ] || exit 0; " +
                "for file do [ -s \"\$file\" ] || { echo \"empty config: \$file\" >&2; exit 1; }; done; " +
                "awk 'FNR == 1 { n = FILENAME; sub(/.*\\//, \"\", n); sub(/\\.json$/, \"\", n); " +
                "printf \"\\n$ConfiguredAppConfigMarker%s\\n\", n } { print }' \"\$@\""
        )
    if (!result.isSuccess) throw java.io.IOException("读取应用配置失败 (${result.code}) ${result.stderr}")
    return result.stdout
  }

  suspend fun write(path: String, content: String, touchAfter: Boolean = false): Boolean {
    if (!isManagedWritePath(path)) return false
    val targetDir = path.substringBeforeLast('/', ConfigDir)
    val encoded = base64Utf8(content)
    val touchCommand = if (touchAfter) " && ${touchConfigCommand()}" else ""
    val result =
        shell.exec(
            "target=${shellQuote(path)}; target_dir=${shellQuote(targetDir)}; apps=${shellQuote(AppsDir)}; " +
                "tmp=\$(mktemp /data/local/tmp/srx_manager.XXXXXX) || exit 1; " +
                "cleanup() { rm -f \"\$tmp\"; }; trap cleanup EXIT; " +
                "mkdir -p \"\$target_dir\" \"\$apps\" && " +
                "printf %s ${shellQuote(encoded)} | base64 -d > \"\$tmp\" && " +
                "chmod 644 \"\$tmp\" && mv \"\$tmp\" \"\$target\"$touchCommand; " +
                "rc=\$?; trap - EXIT; [ \$rc -eq 0 ] || rm -f \"\$tmp\"; exit \$rc"
        )
    return result.isSuccess
  }

  suspend fun writeConfig(path: String, content: String): Boolean =
      write(path, content, touchAfter = true)

  suspend fun deleteConfig(path: String): Boolean {
    if (!isManagedAppConfigPath(path)) return false
    val result =
        shell.exec(
            "mkdir -p ${shellQuote(AppsDir)} && " +
                "rm -f ${shellQuote(path)} && " +
                touchConfigCommand()
        )
    return result.isSuccess
  }

  suspend fun removeFile(path: String) {
    if (!isManagedTempPath(path)) return
    shell.exec("rm -f ${shellQuote(path)}")
  }

  suspend fun removeTree(vararg paths: String) {
    if (paths.isEmpty()) return
    if (paths.any { !isManagedTempPath(it) }) return
    shell.exec("rm -rf ${paths.joinToString(" ") { shellQuote(it) }}")
  }

  /**
   * 清掉上次被中断的还原残留。
   *
   * 还原会把 config 快照写到 `/data/local/tmp/srx_restore_{stage,rollback}_<token>`，正常路径在 finally 里删掉；
   * 但进程被杀时这段不会执行，残留会一直堆着，而且里面是明文配置。前缀是写死的常量、不含任何入参，不存在注入面。
   */
  suspend fun removeStaleRestoreStages() {
    shell.exec(
        "rm -rf /data/local/tmp/srx_restore_stage_* /data/local/tmp/srx_restore_rollback_*",
    )
  }

  suspend fun prepareCleanDir(path: String): Boolean {
    if (!isManagedTempPath(path)) return false
    val result = shell.exec("rm -rf ${shellQuote(path)}; mkdir -p ${shellQuote(path)}")
    return result.isSuccess
  }

  suspend fun writeStagedFiles(stage: String, files: Map<String, String>): Boolean {
    if (!isManagedTempPath(stage) || files.isEmpty()) return false
    val validPath = Regex("(?:apps/)?[A-Za-z0-9._-]+\\.json")
    if (files.keys.any { !validPath.matches(it) }) return false
    val payload =
        buildString {
              files.toSortedMap().forEach { (relativePath, content) ->
                append(relativePath).append('\t').append(base64Utf8(content)).append('\n')
              }
            }
            .toByteArray(Charsets.UTF_8)
    val result =
        shell.exec(
            "stage=${shellQuote(stage)}; mkdir -p \"\$stage\" || exit 1; " +
                "while IFS=\$(printf '\\t') read -r rel encoded; do " +
                "case \"\$rel\" in *.json|apps/*.json) ;; *) exit 2 ;; esac; " +
                "case \"\$rel\" in /*|..|../*|*/..|*/../*|*//*|apps/*/*) exit 2 ;; esac; " +
                "target=\"\$stage/\$rel\"; mkdir -p \"\${target%/*}\" || exit 1; " +
                "printf %s \"\$encoded\" | base64 -d > \"\$target\" || exit 1; " +
                "chmod 644 \"\$target\" || exit 1; done",
            stdin = payload,
        )
    return result.isSuccess
  }

  suspend fun publishStagedAppConfigs(stage: String): Boolean {
    if (!isManagedTempPath(stage)) return false
    val result =
        shell.exec(
            "stage=${shellQuote(stage)}; apps=${shellQuote(AppsDir)}; global=${shellQuote(GlobalConfigPath)}; " +
                "mkdir -p \"\$apps\" || exit 1; " +
                "for f in \"\$stage\"/*.json; do [ -f \"\$f\" ] || continue; cp \"\$f\" \"\$apps/\${f##*/}\" || exit 1; done; " +
                "chmod 755 \"\$apps\" || exit 1; chmod 644 \"\$apps\"/*.json 2>/dev/null || true; " +
                "touch \"\$apps\" \"\$global\" || exit 1; rm -rf \"\$stage\""
        )
    return result.isSuccess
  }

  suspend fun restoreConfigStage(stage: String, rollback: String): Boolean {
    if (!isManagedTempPath(stage) || !isManagedTempPath(rollback)) return false
    val result =
        shell.exec(
            "config=${shellQuote(ConfigDir)}; stage=${shellQuote(stage)}; rollback=${shellQuote(rollback)}; " +
                "restore_prev() { rm -rf \"\$config/apps\"; if [ -d \"\$rollback/apps\" ]; then mv \"\$rollback/apps\" \"\$config/apps\"; else mkdir -p \"\$config/apps\"; fi; rm -f \"\$config/global.json\" \"\$config/templates.json\" \"\$config/file_monitor_filters.json\"; if [ -f \"\$rollback/global.json\" ]; then mv \"\$rollback/global.json\" \"\$config/global.json\"; fi; if [ -f \"\$rollback/templates.json\" ]; then mv \"\$rollback/templates.json\" \"\$config/templates.json\"; fi; if [ -f \"\$rollback/file_monitor_filters.json\" ]; then mv \"\$rollback/file_monitor_filters.json\" \"\$config/file_monitor_filters.json\"; fi; }; " +
                "fail_restore() { rc=\$?; restore_prev; rm -rf \"\$stage\" \"\$rollback\"; exit \$rc; }; " +
                "mkdir -p \"\$config\" \"\$rollback\" || exit 1; " +
                "if [ -d \"\$config/apps\" ]; then mv \"\$config/apps\" \"\$rollback/apps\" || fail_restore; fi; " +
                "if [ -f \"\$config/global.json\" ]; then mv \"\$config/global.json\" \"\$rollback/global.json\" || fail_restore; fi; " +
                "if [ -f \"\$config/templates.json\" ]; then mv \"\$config/templates.json\" \"\$rollback/templates.json\" || fail_restore; fi; " +
                "if [ -f \"\$config/file_monitor_filters.json\" ]; then mv \"\$config/file_monitor_filters.json\" \"\$rollback/file_monitor_filters.json\" || fail_restore; fi; " +
                "mv \"\$stage/apps\" \"\$config/apps\" || fail_restore; mv \"\$stage/global.json\" \"\$config/global.json\" || fail_restore; mv \"\$stage/templates.json\" \"\$config/templates.json\" || fail_restore; mv \"\$stage/file_monitor_filters.json\" \"\$config/file_monitor_filters.json\" || fail_restore; " +
                "chmod 755 \"\$config\" \"\$config/apps\" || fail_restore; chmod 644 \"\$config/global.json\" \"\$config/templates.json\" \"\$config/file_monitor_filters.json\" || fail_restore; chmod 644 \"\$config/apps\"/*.json 2>/dev/null || true; " +
                "touch \"\$config/apps\" \"\$config/global.json\" \"\$config/templates.json\" \"\$config/file_monitor_filters.json\" || fail_restore; rm -rf \"\$rollback\" \"\$stage\""
        )
    return result.isSuccess
  }

  suspend fun clearFileMonitorLog(): Boolean {
    val result =
        shell.exec(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then " +
                "/system/bin/sh ${shellQuote(SrxCtlPath)} clear-monitor || exit 1; " +
                "else mkdir -p ${shellQuote(LogsDir)} && " +
                "base=${shellQuote(FileMonitorLogPath)}; " +
                "for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
                "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; rm -f \"\$f\"; done; " +
                ": > \"\$base\"; fi"
        )
    return result.isSuccess
  }

  suspend fun resetRuntimeStats(): Boolean {
    val result =
        shell.exec(
            "[ -r ${shellQuote(SrxCtlPath)} ] && " +
                "/system/bin/sh ${shellQuote(SrxCtlPath)} reset-stats"
        )
    return result.isSuccess
  }

  suspend fun createDiagnosticArchive(
      onProgress: ((DiagnosticArchiveProgress) -> Unit)? = null
  ): String? {
    val token = "${System.currentTimeMillis()}_${(0..99999).random()}"
    val stage = "/data/local/tmp/srx_diag_$token"
    val archive = "/data/local/tmp/srx_diag_archive_$token.tar.gz"
    if (onProgress != null) {
      return createDiagnosticArchiveWithProgress(token, stage, archive, onProgress)
    }
    val result = shell.exec(buildDiagnosticArchiveCommand(stage, archive), timeoutMs = 180_000L)
    return archive.takeIf { result.isSuccess }
  }

  private suspend fun createDiagnosticArchiveWithProgress(
      token: String,
      stage: String,
      archive: String,
      onProgress: (DiagnosticArchiveProgress) -> Unit,
  ): String? {
    val progress = "/data/local/tmp/srx_diag_progress_$token"
    val done = "$progress.done"
    val runLog = "$progress.log"
    val pid = "$progress.pid"
    val worker = "$progress.worker.sh"
    var keepArchive = false
    try {
      val start =
          shell.exec(
              buildDiagnosticArchiveStartCommand(
                  stage,
                  archive,
                  progress,
                  done,
                  runLog,
                  pid,
                  worker,
              ),
              timeoutMs = 10_000L,
          )
      if (!start.isSuccess) return null

      onProgress(DiagnosticArchiveProgress(1, "start", "正在准备日志包"))
      if (!waitForDiagnosticArchive(done, progress, pid, worker, onProgress)) return null

      onProgress(DiagnosticArchiveProgress(99, "verify", "正在确认日志包"))
      val exists =
          shell
              .exec("[ -s ${shellQuote(archive)} ] && echo 1 || echo 0", timeoutMs = 10_000L)
              .stdout
              .trim() == "1"
      keepArchive = exists
      if (exists) onProgress(DiagnosticArchiveProgress(99, "verify", "日志包已生成，正在准备写入目标文件"))
      return archive.takeIf { exists }
    } finally {
      val cleanupPaths =
          if (keepArchive) {
            arrayOf(stage, progress, "$progress.tmp", done, runLog, pid, worker)
          } else {
            arrayOf(stage, archive, progress, "$progress.tmp", done, runLog, pid, worker)
          }
      withContext(NonCancellable) {
        runCatching {
          shell.exec(
              buildDiagnosticArchiveCleanupCommand(pid, worker, *cleanupPaths),
              timeoutMs = 10_000L,
          )
        }
      }
    }
  }

  private suspend fun waitForDiagnosticArchive(
      done: String,
      progress: String,
      pid: String,
      worker: String,
      onProgress: (DiagnosticArchiveProgress) -> Unit,
  ): Boolean {
    var lastProgressLine = ""
    var doneCode: Int? = null
    val result =
        shell.execStreaming(
            buildDiagnosticArchiveWaitCommand(progress, done, pid, worker),
            timeoutMs = 190_000L,
        ) { line ->
          val pollState = parseDiagnosticArchivePoll(line)
          val progressState = pollState.progress?.asArchiveBuildProgress()
          if (progressState != null && pollState.progressLine != lastProgressLine) {
            lastProgressLine = pollState.progressLine
            onProgress(progressState)
          }
          pollState.doneCode?.let { doneCode = it }
        }
    return result.isSuccess && doneCode == 0
  }

  private fun buildDiagnosticArchiveCommand(
      stage: String,
      archive: String,
      progress: String? = null,
  ): String {
    val stageQ = shellQuote(stage)
    val archiveQ = shellQuote(archive)
    val progressArg = progress?.let { " ${shellQuote(it)}" }.orEmpty()
    val scriptCommand =
        "if [ -r ${shellQuote(SrxCtlPath)} ]; then " +
            "/system/bin/sh ${shellQuote(SrxCtlPath)} diagnostic-archive $stageQ $archiveQ$progressArg; " +
            "rc=\$?; [ \$rc -eq 0 ] && exit 0; " +
            "[ \$rc -eq 2 ] || [ \$rc -eq 127 ] || exit \$rc; fi; " +
            "if [ -r ${shellQuote(DiagnosticArchiveScriptPath)} ]; then " +
            "/system/bin/sh ${shellQuote(DiagnosticArchiveScriptPath)} $stageQ $archiveQ$progressArg; " +
            "rc=\$?; [ \$rc -eq 0 ] && exit 0; fi; "
    return scriptCommand
  }

  private fun buildDiagnosticArchiveStartCommand(
      stage: String,
      archive: String,
      progress: String,
      done: String,
      runLog: String,
      pid: String,
      worker: String,
  ): String {
    val script = shellQuote(DiagnosticArchiveScriptPath)
    return managedTempCleanupCommand(
        stage,
        archive,
        progress,
        "$progress.tmp",
        done,
        runLog,
        pid,
        worker,
    ) +
        "; " +
        "stage=${shellQuote(stage)}; archive=${shellQuote(archive)}; progress=${shellQuote(progress)}; " +
        "done=${shellQuote(done)}; run_log=${shellQuote(runLog)}; pid_file=${shellQuote(pid)}; " +
        "worker=${shellQuote(worker)}; ctl=${shellQuote(SrxCtlPath)}; script=$script; " +
        "printf '%s|%s|%s\\n' '1' 'start' '正在启动日志导出' > \"\$progress\" 2>/dev/null || true; " +
        "cat > \"\$worker\" <<'SRX_DIAG_WORKER'\n" +
        diagnosticArchiveWorkerScript() +
        "\nSRX_DIAG_WORKER\n" +
        "chmod 700 \"\$worker\" || exit 1; " +
        "export stage archive progress done ctl script; " +
        "if command -v setsid >/dev/null 2>&1; then " +
        "setsid /system/bin/sh \"\$worker\" > \"\$run_log\" 2>&1 < /dev/null & worker_pid=\$!; " +
        "else /system/bin/sh \"\$worker\" > \"\$run_log\" 2>&1 < /dev/null & worker_pid=\$!; fi; " +
        "printf '%s\\n' \"\$worker_pid\" > \"\$pid_file\"; exit 0"
  }

  private fun diagnosticArchiveWorkerScript(): String =
      listOf(
              "#!/system/bin/sh",
              "rc=2",
              "if [ -r \"\$ctl\" ]; then",
              "  /system/bin/sh \"\$ctl\" diagnostic-archive \"\$stage\" \"\$archive\" \"\$progress\"",
              "  rc=\$?",
              "fi",
              "if { [ \"\$rc\" -eq 2 ] || [ \"\$rc\" -eq 127 ]; } && [ -r \"\$script\" ]; then",
              "  /system/bin/sh \"\$script\" \"\$stage\" \"\$archive\" \"\$progress\"",
              "  rc=\$?",
              "elif [ \"\$rc\" -eq 2 ] || [ \"\$rc\" -eq 127 ]; then",
              "  echo \"diagnostic_archive: control entry missing: \$ctl\" >&2",
              "  rc=127",
              "fi",
              "printf '%s\\n' \"\$rc\" > \"\$done\"",
          )
          .joinToString("\n")

  private fun buildDiagnosticArchiveWaitCommand(
      progress: String,
      done: String,
      pid: String,
      worker: String,
  ): String =
      "progress=${shellQuote(progress)}; done=${shellQuote(done)}; pid_file=${shellQuote(pid)}; " +
          "worker=${shellQuote(worker)}; " +
          "last=''; attempt=0; " +
          "while [ \$attempt -lt 300 ]; do " +
          "line=\$(tail -n 1 \"\$progress\" 2>/dev/null || true); " +
          "if [ -n \"\$line\" ] && [ \"\$line\" != \"\$last\" ]; then printf '%s\\n' \"\$line\"; last=\$line; fi; " +
          "if [ -f \"\$done\" ]; then printf '__SRX_DONE__=%s\\n' \"\$(cat \"\$done\")\"; exit 0; fi; " +
          "sleep 0.6; attempt=\$((attempt + 1)); done; " +
          stopDiagnosticArchiveWorkerCommand() +
          "printf '__SRX_DONE__=124\\n'; exit 124"

  private fun buildDiagnosticArchiveCleanupCommand(
      pid: String,
      worker: String,
      vararg paths: String,
  ): String {
    if (!isManagedTempPath(pid) || !isManagedTempPath(worker)) {
      throw IllegalArgumentException("托管临时路径不安全")
    }
    return "pid_file=${shellQuote(pid)}; worker=${shellQuote(worker)}; " +
        stopDiagnosticArchiveWorkerCommand() +
        managedTempCleanupCommand(*paths)
  }

  private fun stopDiagnosticArchiveWorkerCommand(): String =
      "if [ -r \"\$pid_file\" ]; then worker_pid=\$(cat \"\$pid_file\" 2>/dev/null); " +
          "case \"\$worker_pid\" in ''|*[!0-9]*) ;; *) " +
          "if [ -r \"/proc/\$worker_pid/cmdline\" ] && " +
          "grep -a -F -- \"\$worker\" \"/proc/\$worker_pid/cmdline\" >/dev/null 2>&1; " +
          "then kill \"\$worker_pid\" 2>/dev/null || true; fi ;; esac; fi; "

  private fun managedTempCleanupCommand(vararg paths: String): String {
    if (paths.isEmpty() || paths.any { !isManagedTempPath(it) }) {
      throw IllegalArgumentException("托管临时路径不安全")
    }
    return "rm -rf ${paths.joinToString(" ") { shellQuote(it) }}"
  }

  private data class DiagnosticArchivePoll(
      val progress: DiagnosticArchiveProgress?,
      val progressLine: String,
      val doneCode: Int?,
  )

  private fun parseDiagnosticArchivePoll(stdout: String): DiagnosticArchivePoll {
    var progressLine = ""
    var doneCode: Int? = null
    stdout.lineSequence().forEach { line ->
      if (line.startsWith("__SRX_DONE__=")) {
        doneCode = line.removePrefix("__SRX_DONE__=").trim().toIntOrNull()
      } else if ('|' in line) {
        progressLine = line.trim()
      }
    }
    return DiagnosticArchivePoll(parseDiagnosticProgress(progressLine), progressLine, doneCode)
  }

  private fun parseDiagnosticProgress(line: String): DiagnosticArchiveProgress? {
    if (line.isBlank()) return null
    val parts = line.split('|', limit = 3)
    if (parts.size < 3) return null
    val percent = parts[0].toIntOrNull()?.coerceIn(0, 100) ?: return null
    val phase = parts[1].take(32)
    val message = parts[2].take(80).ifBlank { "正在导出日志" }
    return DiagnosticArchiveProgress(percent, phase, message)
  }

  private fun DiagnosticArchiveProgress.asArchiveBuildProgress(): DiagnosticArchiveProgress {
    if (percent >= 100 && phase == "done") {
      return copy(percent = 98, message = "日志包已生成，正在准备写入目标文件")
    }
    return this
  }

  suspend fun touchConfig() {
    shell.exec(touchConfigCommand())
  }

  fun touchConfigCommand(): String =
      "mkdir -p ${shellQuote(AppsDir)} && touch ${shellQuote(AppsDir)} ${shellQuote(GlobalConfigPath)} 2>/dev/null"

  private fun isManagedAppConfigPath(path: String): Boolean {
    val clean = path.trimEnd('/')
    if (!clean.startsWith("$AppsDir/") || !clean.endsWith(".json") || clean.contains("..")) {
      return false
    }
    val fileName = clean.substringAfterLast('/')
    val packageName = fileName.removeSuffix(".json")
    return packageName.isNotBlank() && packageName.matches(SafePackageNameRegex)
  }

  private fun isManagedWritePath(path: String): Boolean {
    val clean = path.trimEnd('/')
    return !clean.contains("..") && (clean.startsWith("$ConfigDir/") || isManagedTempPath(clean))
  }

  private fun isManagedTempPath(path: String): Boolean {
    val clean = path.trimEnd('/')
    return clean.length > ManagedTempPrefix.length &&
        clean.startsWith(ManagedTempPrefix) &&
        !clean.contains("..")
  }

  private companion object {
    const val MaxTailLines = 10_000
    const val ManagedTempPrefix = "/data/local/tmp/srx_"
    val SafePackageNameRegex = Regex("^[A-Za-z0-9_.-]+$")
  }
}
