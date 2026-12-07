package org.srx.manager.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.srx.manager.root.ShellResult
import org.srx.manager.root.shellQuote

class RootFileStoreTest {
  @Test
  fun backupSnapshotRejectsPartialOrMalformedRecords() = runBlocking {
    val good = "global.json\te30=\n"
    val valid = CapturingShell(ShellResult(0, good, ""))
    assertEquals(mapOf("global.json" to "{}"), RootFileStore(valid).backupConfigFiles())
    assertEquals(1, valid.invocations.size)
    for (reply in
        listOf(
            ShellResult(1, good, "templates.json"),
            ShellResult(0, good + good, ""),
            ShellResult(0, "templates.json\t!!!!", ""),
            ShellResult(0, "global.json\t/w==", ""),
        )) {
      assertTrue(runCatching { RootFileStore(CapturingShell(reply)).backupConfigFiles() }.isFailure)
    }
  }

  @Test
  fun writeConfigUsesStagedTempFileAndAtomicMove() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    val ok = store.writeConfig("$ConfigDir/global.json", "hello")

    assertTrue(ok)
    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.contains("tmp=\$(mktemp /data/local/tmp/srx_manager.XXXXXX) || exit 1"),
    )
    assertTrue(command, command.contains("cleanup() { rm -f \"\$tmp\"; }; trap cleanup EXIT;"))
    assertTrue(command, command.contains("printf %s 'aGVsbG8=' | base64 -d > \"\$tmp\""))
    assertTrue(command, command.contains("chmod 644 \"\$tmp\" && mv \"\$tmp\" \"\$target\""))
    assertTrue(
        command,
        command.contains("touch ${shellQuote(AppsDir)} ${shellQuote(GlobalConfigPath)}"),
    )
  }

  @Test
  fun writeReturnsFalseWhenShellCommandFails() = runBlocking {
    val shell = CapturingShell(ShellResult(1, "", "permission denied"))
    val store = RootFileStore(shell)

    assertFalse(store.write("$ConfigDir/global.json", "hello"))
  }

  @Test
  fun writeRejectsUnmanagedPathsWithoutShellCall() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    assertFalse(store.write("/sdcard/Download/out.json", "hello"))
    assertFalse(store.write("$ConfigDir/../bad.json", "hello"))
    assertTrue(shell.invocations.isEmpty())
  }

  @Test
  fun readTailClampsLineCountAndQuotesPath() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "log", ""))
    val store = RootFileStore(shell)
    val path = "/data/local/tmp/a'b.log"

    val output = store.readTail(path, 50_000)

    assertEquals("log", output)
    assertEquals(
        "tail -n 10000 ${shellQuote(path)} 2>/dev/null",
        shell.invocations.single().command,
    )
  }

  @Test
  fun readAllWithBackupsSortsNumericSuffixes() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "log", ""))
    val store = RootFileStore(shell)

    val output = store.readAllWithBackups(FileMonitorLogPath)

    assertEquals("log", output)
    assertEquals(
        "base=${shellQuote(FileMonitorLogPath)}; " +
            "{ for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
            "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; " +
            "printf '%s\\t%s\\n' \"\$suffix\" \"\$f\"; done | sort -rn | " +
            "while IFS=\"\$(printf '\\t')\" read -r _ f; do cat \"\$f\"; done; " +
            "cat \"\$base\" 2>/dev/null; }",
        shell.invocations.single().command,
    )
  }

  @Test
  fun readTailWithBackupsClampsLines() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "log", ""))
    val store = RootFileStore(shell)

    val output = store.readTailWithBackups(FileMonitorLogPath, 50_000)

    assertEquals("log", output)
    assertEquals(
        "base=${shellQuote(FileMonitorLogPath)}; " +
            "{ for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
            "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; " +
            "printf '%s\\t%s\\n' \"\$suffix\" \"\$f\"; done | sort -rn | " +
            "while IFS=\"\$(printf '\\t')\" read -r _ f; do cat \"\$f\"; done; " +
            "cat \"\$base\" 2>/dev/null; } | tail -n 10000",
        shell.invocations.single().command,
    )
  }

  @Test
  fun readsConfigDumpJsonMarkers() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "dump", ""))
    val store = RootFileStore(shell)

    val output = store.readConfiguredAppConfigDump()

    assertEquals("dump", output)
    val command = shell.invocations.single().command
    // 配置 dump 必须是单个进程：早先逐文件 cat 会为每个应用各 fork 一次，
    // 56 个应用就要 1.9s 以上，与输出体积无关。
    assertTrue(command, command.contains("awk 'FNR == 1 {"))
    assertTrue(command, command.contains("$ConfiguredAppConfigMarker%s"))
    assertTrue(command, command.contains("cd ${shellQuote(AppsDir)}"))
    assertFalse(command, command.contains("cat "))
    assertFalse(command, command.contains("for f in "))
  }

  @Test
  fun deleteConfigOnlyAllowsManagedAppConfigFiles() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)
    val path = "$AppsDir/com.example.app.json"

    assertTrue(store.deleteConfig(path))
    val command = shell.invocations.single().command
    assertTrue(command, command.contains("flock -x 0 <&9"))
    assertTrue(
        command,
        command.endsWith(
            "mkdir -p ${shellQuote(AppsDir)} && rm -f ${shellQuote(path)} && ${store.touchConfigCommand()}"
        ),
    )

    assertFalse(store.deleteConfig("$ConfigDir/global.json"))
    assertFalse(store.deleteConfig("$AppsDir/../../bad.json"))
    assertFalse(store.deleteConfig("$AppsDir/not json.txt"))
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun prepareCleanDirOnlyAllowsManagedTempTrees() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)

    assertTrue(store.prepareCleanDir("/data/local/tmp/srx_restore_stage_123/apps"))
    assertEquals(
        "rm -rf ${shellQuote(
                    "/data/local/tmp/srx_restore_stage_123/apps",
                )}; mkdir -p ${shellQuote("/data/local/tmp/srx_restore_stage_123/apps")}",
        shell.invocations.single().command,
    )

    assertFalse(store.prepareCleanDir(ConfigDir))
    assertFalse(store.prepareCleanDir("/data/local/tmp/srx_"))
    assertFalse(store.prepareCleanDir("/data/local/tmp/srx_restore_stage_123/../bad"))
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun removeTreeOnlyAllowsManagedTempTrees() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    store.removeTree(
        "/data/local/tmp/srx_bulk_apps_123",
        "/data/local/tmp/srx_restore_rollback_123",
    )
    assertEquals(
        "rm -rf ${shellQuote("/data/local/tmp/srx_bulk_apps_123")} ${shellQuote("/data/local/tmp/srx_restore_rollback_123")}",
        shell.invocations.single().command,
    )

    store.removeTree("/data/local/tmp/srx_bulk_apps_123", ConfigDir)
    store.removeTree("/data/local/tmp/srx_")
    store.removeTree("/data/local/tmp/srx_bulk_apps_123/../bad")
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun removeFileOnlyAllowsManagedTempPaths() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    store.removeFile("/data/local/tmp/srx_diag_archive_123.tar.gz")
    assertEquals(
        "rm -f ${shellQuote("/data/local/tmp/srx_diag_archive_123.tar.gz")}",
        shell.invocations.single().command,
    )

    store.removeFile("/data/local/tmp/storage-redirect-x-logs-123.tar.gz")
    store.removeFile("$ConfigDir/global.json")
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun writeStagedFilesUsesSingleShellWithStdinManifest() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)
    val stage = "/data/local/tmp/srx_bulk_apps_123"

    assertTrue(
        store.writeStagedFiles(
            stage,
            mapOf(
                "com.example.one.json" to "one\n",
                "apps/com.example.two.json" to "two\n",
            ),
        )
    )

    val invocation = shell.invocations.single()
    assertTrue(invocation.command.contains("while IFS=\$(printf '\\t') read -r rel encoded"))
    assertTrue(invocation.command.contains("target=\"\$stage/\$rel\""))
    val manifest = invocation.stdin!!.toString(Charsets.UTF_8)
    assertTrue(manifest.contains("com.example.one.json\tb25lCg==\n"))
    assertTrue(manifest.contains("apps/com.example.two.json\tdHdvCg==\n"))
  }

  @Test
  fun writeStagedFilesRejectsUnsafePathsWithoutShellCall() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    assertFalse(store.writeStagedFiles(ConfigDir, mapOf("global.json" to "{}")))
    assertFalse(
        store.writeStagedFiles(
            "/data/local/tmp/srx_restore_stage_123",
            mapOf("apps/../global.json" to "{}"),
        )
    )
    assertTrue(shell.invocations.isEmpty())
  }

  @Test
  fun publishStagedAppConfigsOnlyAllowsManagedTempStage() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)
    val stage = "/data/local/tmp/srx_bulk_apps_123"

    assertTrue(store.publishStagedAppConfigs(stage))
    assertEquals(
        "sh -s -- ${shellQuote(ConfigDir)} ${shellQuote(stage)} merge-apps",
        shell.invocations.single().command,
    )

    assertFalse(store.publishStagedAppConfigs(ConfigDir))
    assertFalse(store.publishStagedAppConfigs("/data/local/tmp/srx_bulk_apps_123/../bad"))
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun restoreConfigStageOnlyAllowsManagedTempTrees() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)
    val stage = "/data/local/tmp/srx_restore_stage_123"
    assertTrue(store.restoreConfigStage(stage))
    assertEquals(
        "sh -s -- ${shellQuote(ConfigDir)} ${shellQuote(stage)} restore",
        shell.invocations.single().command,
    )
    assertFalse(store.restoreConfigStage(ConfigDir))
    assertFalse(store.restoreConfigStage("$stage/../bad"))
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun clearMonitorLogUsesDaemonControl() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)

    assertTrue(store.clearFileMonitorLog())

    assertEquals(
        "if [ -r ${shellQuote(SrxCtlPath)} ]; then " +
            "/system/bin/sh ${shellQuote(SrxCtlPath)} clear-monitor || exit 1; " +
            "else mkdir -p ${shellQuote(LogsDir)} && " +
            "base=${shellQuote(FileMonitorLogPath)}; " +
            "for f in \"\$base\".*; do [ -f \"\$f\" ] || continue; suffix=\"\${f##*.}\"; " +
            "case \"\$suffix\" in ''|*[!0-9]*) continue;; esac; rm -f \"\$f\"; done; " +
            ": > \"\$base\"; fi",
        shell.invocations.single().command,
    )
  }

  @Test
  fun resetRuntimeStatsUsesDaemonControl() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)

    assertTrue(store.resetRuntimeStats())

    assertEquals(
        "[ -r ${shellQuote(SrxCtlPath)} ] && " +
            "/system/bin/sh ${shellQuote(SrxCtlPath)} reset-stats",
        shell.invocations.single().command,
    )
  }

  @Test
  fun touchConfigTouchesAppsDirAndGlobalConfig() = runBlocking {
    val shell = CapturingShell()
    val store = RootFileStore(shell)

    store.touchConfig()

    assertEquals(store.touchConfigCommand(), shell.invocations.single().command)
    assertEquals(
        "mkdir -p ${shellQuote(AppsDir)} && touch ${shellQuote(AppsDir)} ${shellQuote(GlobalConfigPath)} 2>/dev/null",
        store.touchConfigCommand(),
    )
  }

  @Test
  fun buildsDiagnosticArchiveCommand() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val store = RootFileStore(shell)

    val archive = store.createDiagnosticArchive()

    assertTrue(archive, archive?.startsWith("/data/local/tmp/srx_diag_archive_") == true)
    assertTrue(archive, archive?.endsWith(".tar.gz") == true)
    val invocation = shell.invocations.single()
    assertEquals(180_000L, invocation.timeoutMs)
    val command = invocation.command
    // `archive=` 前缀赋值段属已删除的 legacy 分支；两个入口都以引号参数携带归档路径。
    assertTrue(command, command.contains(shellQuote(archive!!)))
    assertTrue(command, command.startsWith("if [ -r ${shellQuote(SrxCtlPath)} ]; then "))
    assertTrue(command, command.contains("diagnostic-archive"))
    assertTrue(command, command.contains("[ \$rc -eq 2 ] || [ \$rc -eq 127 ] || exit \$rc"))
    assertTrue(
        command,
        command.contains("/system/bin/sh ${shellQuote(DiagnosticArchiveScriptPath)}"),
    )
    assertTrue(command, command.contains("[ \$rc -eq 0 ] && exit 0; fi;"))
    // legacy 内嵌导出已删除（最低兼容模块 v1.2.55 起由模块自带脚本入口）：命令只保留
    // srxctl 与模块脚本两个入口，回退到内嵌 shell 采集脚本属于兼容性回归，必须拦下。
    assertFalse(command, command.contains("正在使用兼容模式导出日志"))
    assertFalse(command, command.contains("logcat -b main,system,crash -d -t 10000"))
    assertFalse(command, command.contains("tar -czf"))
  }

  @Test
  fun streamsDiagnosticProgressWithSingleWaitShell() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "", ""),
            ShellResult(0, "22|device|正在采集设备和模块状态\n__SRX_DONE__=0", ""),
            ShellResult(0, "1", ""),
            ShellResult(0, "", ""),
        )
    val store = RootFileStore(shell)
    val progressEvents = mutableListOf<DiagnosticArchiveProgress>()

    val archive = store.createDiagnosticArchive { progressEvents += it }

    assertTrue(archive, archive?.startsWith("/data/local/tmp/srx_diag_archive_") == true)
    assertTrue(archive, archive?.endsWith(".tar.gz") == true)
    assertEquals(listOf(1, 22, 99, 99), progressEvents.map { it.percent })
    assertEquals("日志包已生成，正在准备写入目标文件", progressEvents.last().message)

    val startCommand = shell.invocations[0].command
    assertTrue(startCommand, startCommand.contains(DiagnosticArchiveScriptPath))
    assertTrue(startCommand, startCommand.contains("\"\$stage\" \"\$archive\" \"\$progress\""))
    assertTrue(startCommand, startCommand.contains("cat > \"\$worker\" <<'SRX_DIAG_WORKER'"))
    assertTrue(startCommand, startCommand.contains("export stage archive progress done ctl script"))
    assertTrue(startCommand, startCommand.contains("diagnostic-archive"))
    assertTrue(startCommand, startCommand.contains("rc=2"))
    assertTrue(startCommand, startCommand.contains("[ \"\$rc\" -eq 127 ]"))
    assertTrue(startCommand, startCommand.contains("setsid /system/bin/sh \"\$worker\""))
    assertTrue(
        startCommand,
        startCommand.contains("> \"\$run_log\" 2>&1 < /dev/null & worker_pid=\$!"),
    )
    assertTrue(
        startCommand,
        startCommand.contains("printf '%s\\n' \"\$worker_pid\" > \"\$pid_file\"; exit 0"),
    )

    val waitInvocation = shell.invocations[1]
    val waitCommand = waitInvocation.command
    assertEquals(190_000L, waitInvocation.timeoutMs)
    assertTrue(waitCommand, waitCommand.contains("while [ \$attempt -lt 300 ]"))
    assertTrue(waitCommand, waitCommand.contains("sleep 0.6"))
    assertTrue(waitCommand, waitCommand.contains("__SRX_DONE__=%s"))
    assertTrue(waitCommand, waitCommand.contains("__SRX_DONE__=124"))
    assertTrue(waitCommand, waitCommand.contains("/proc/\$worker_pid/cmdline"))
    assertTrue(waitCommand, waitCommand.contains("grep -a -F -- \"\$worker\""))
    assertTrue(waitCommand, waitCommand.contains("kill \"\$worker_pid\""))
    assertTrue(
        shell.invocations[2].command,
        shell.invocations[2].command.contains("[ -s ${shellQuote(archive!!)} ]"),
    )
    assertTrue(
        shell.invocations[3].command,
        shell.invocations[3].command.contains("srx_diag_progress_"),
    )
    assertTrue(shell.invocations[3].command, shell.invocations[3].command.contains(".worker.sh"))
    assertTrue(
        shell.invocations[3].command,
        shell.invocations[3].command.contains("/proc/\$worker_pid/cmdline"),
    )
  }

  @Test
  fun treatsScriptDoneAsArchiveReady() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "", ""),
            ShellResult(0, "100|done|日志包已生成\n__SRX_DONE__=0", ""),
            ShellResult(0, "1", ""),
            ShellResult(0, "", ""),
        )
    val store = RootFileStore(shell)
    val progressEvents = mutableListOf<DiagnosticArchiveProgress>()

    store.createDiagnosticArchive { progressEvents += it }

    assertEquals(listOf(1, 98, 99, 99), progressEvents.map { it.percent })
    assertEquals("日志包已生成，正在准备写入目标文件", progressEvents[1].message)
  }
}
