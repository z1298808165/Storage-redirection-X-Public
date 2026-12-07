package org.srx.manager.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.srx.manager.root.ShellResult
import org.srx.manager.root.shellQuote

class RootModuleControllerTest {
  @Test
  fun reconcileWaitsForCompletion() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "enabled", ""),
            ShellResult(0, "running app remount completed request=1 applied=true", ""),
        )
    val controller = RootModuleController(shell)

    assertTrue(controller.reconcileRunningApps(listOf("com.example.app", "com.example.app")))

    assertTrue(shell.invocations.last().command.contains("reconcile-app 'com.example.app'"))
  }

  @Test
  fun runningAppReconcileSkipsForDisabledModule() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "disabled", ""))

    assertTrue(RootModuleController(shell).reconcileRunningApps(listOf("com.example.app")))
    assertEquals(1, shell.invocations.size)
  }

  @Test
  fun statusParsesKnownSrxctlOutputs() = runBlocking {
    val cases =
        mapOf(
            "enabled" to ModuleStatus.Enabled,
            "disabled" to ModuleStatus.Disabled,
            "reboot_required" to ModuleStatus.RebootRequired,
            "something_else" to ModuleStatus.Unknown,
        )

    cases.forEach { (stdout, expected) ->
      val shell = CapturingShell(ShellResult(0, stdout, ""))
      val controller = RootModuleController(shell)

      assertEquals(expected, controller.status())
    }
  }

  @Test
  fun statusKeepsSrxctlPreferredFallbackCommand() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "enabled", ""))
    val controller = RootModuleController(shell)

    controller.status()

    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.contains(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} status; else "
        ),
    )
    assertTrue(command, command.startsWith("if [ -d ${shellQuote(PendingModuleDir)} ]"))
    assertTrue(command, command.contains("cat /proc/sys/kernel/random/boot_id"))
    assertTrue(command, command.contains("cat ${shellQuote(BootModuleVersionPath)}"))
    assertTrue(command, command.contains("s/^versionCode=//p; s/^version=//p"))
    assertTrue(command, command.contains("echo reboot_required"))
  }

  @Test
  fun setEnabledUsesSrxctlStartWithHotReloadFallback() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "", ""),
        )
    val controller = RootModuleController(shell)

    assertTrue(controller.setEnabled(true))

    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.startsWith(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} start; else "
        ),
    )
    assertTrue(
        command,
        command.contains(
            "rm -f ${shellQuote(RuntimeDisablePath)} ${shellQuote(ModuleDir + "/disable")}",
        ),
    )
    assertTrue(
        command,
        command.contains(
            "printf '{\"runtime_disabled\":false}\\n' > ${shellQuote("$ConfigDir/runtime_state.json")}"
        ),
    )
  }

  @Test
  fun setDisabledUsesSrxctlStopWithHotReloadFallback() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "", ""),
        )
    val controller = RootModuleController(shell)

    assertTrue(controller.setEnabled(false))

    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.startsWith(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} stop; else "
        ),
    )
    assertTrue(
        command,
        command.contains(
            "touch ${shellQuote(RuntimeDisablePath)} ${shellQuote(ModuleDir + "/disable")}",
        ),
    )
    assertTrue(
        command,
        command.contains(
            "printf '{\"runtime_disabled\":true}\\n' > ${shellQuote("$ConfigDir/runtime_state.json")}"
        ),
    )
  }

  @Test
  fun restartMediaProviderUsesFallback() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(
                0,
                "media provider hot reload ready pid=456\n",
                "",
            ),
            ShellResult(0, "", ""),
            ShellResult(0, "456", ""),
        )
    val controller = RootModuleController(shell)

    val restart = controller.restartMediaProvider()
    assertTrue(restart.success)

    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.startsWith(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} remount-running; else "
        ),
    )
    assertTrue(command, !command.contains("am force-stop"))
    assertTrue(command, command.contains("else exit 1; fi"))
    assertTrue(command, !command.contains("kill -9"))
  }

  @Test
  fun restartMediaProviderParsesFailureReason() = runBlocking {
    val cases =
        mapOf(
            "remount_reason=provider-not-running\n" to "provider-not-running",
            "remount_reason=daemon-not-running\n" to "daemon-not-running",
            "remount_reason=remount-timeout\n" to "remount-timeout",
            "" to null,
        )

    cases.forEach { (stdout, expected) ->
      val shell = CapturingShell(ShellResult(1, stdout, ""))
      val controller = RootModuleController(shell)

      val restart = controller.restartMediaProvider()

      assertTrue(!restart.success)
      assertEquals(expected, restart.failureReason)
    }
  }

  @Test
  fun storageBackendStatusParsesHostStatusOutput() = runBlocking {
    val shell =
        CapturingShell(
            ShellResult(0, "active pid=1234 policies=2\n", ""),
            ShellResult(
                0,
                "boot_id=b\npid=1234\nstart_ticks=1\nmount_point=/m\nmount_source=s\n" +
                    "policies=10034:1,10058:2,110034:3\n",
                "",
            ),
        )
    val controller = RootModuleController(shell)

    assertEquals(
        StorageBackendStatus(
            active = true,
            pid = 1234,
            policyCount = 2,
            userPolicyCounts = mapOf(0 to 2, 1 to 1),
        ),
        controller.storageBackendStatus(),
    )
    assertEquals(
        "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} host-status; else echo unknown; fi",
        shell.invocations[0].command,
    )
    assertTrue(
        shell.invocations[1].command,
        shell.invocations[1]
            .command
            .endsWith(
                "if [ -r ${shellQuote("$ModuleDir/tmp/fuse_host.snapshot")} ]; then cat ${shellQuote("$ModuleDir/tmp/fuse_host.snapshot")}; fi"
            ),
    )
  }

  @Test
  fun storageBackendStatusHandlesInactiveAndUnknown() = runBlocking {
    val inactiveShell = CapturingShell(ShellResult(0, "inactive\n", ""))
    assertEquals(
        StorageBackendStatus(active = false),
        RootModuleController(inactiveShell).storageBackendStatus(),
    )

    val unknownShell = CapturingShell(ShellResult(0, "unknown\n", ""))
    assertEquals(null, RootModuleController(unknownShell).storageBackendStatus())
  }

  @Test
  fun ensureLogCollectorsUsesSrxctlWithLegacyFallback() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "", ""))
    val controller = RootModuleController(shell)

    assertTrue(controller.ensureLogCollectors())

    val command = shell.invocations.single().command
    assertTrue(
        command,
        command.startsWith(
            "if [ -r ${shellQuote(SrxCtlPath)} ]; then /system/bin/sh ${shellQuote(SrxCtlPath)} ensure-collectors; else "
        ),
    )
    assertTrue(command, command.contains("/system/bin/sh ${shellQuote("$ModuleDir/service.sh")}"))
  }

  @Test
  fun versionReadsModulePropVersion() = runBlocking {
    val shell = CapturingShell(ShellResult(0, "1.2.3", ""))
    val controller = RootModuleController(shell)

    assertEquals("1.2.3", controller.version())
    assertEquals(
        "sed -n 's/^version=//p' ${shellQuote("$ModuleDir/module.prop")} 2>/dev/null | head -n 1",
        shell.invocations.single().command,
    )
  }
}
