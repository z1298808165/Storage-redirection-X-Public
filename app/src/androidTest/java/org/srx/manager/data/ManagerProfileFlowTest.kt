package org.srx.manager.data

import android.accessibilityservice.AccessibilityService
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.ArrayDeque
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.srx.manager.MainActivity
import org.srx.manager.root.RootShell
import org.srx.manager.ui.SrxViewModel
import org.srx.manager.ui.screen.SrxOnboarding

class ManagerProfileFlowTest {
  @Test
  fun staleEditorDoesNotReplaceTheOtherUser() = runBlocking {
    val args = InstrumentationRegistry.getArguments()
    val secondary = requireNotNull(args.getString("secondaryUser")).also { require(it.toInt() > 0) }
    val pkg = "me.fakerqu.test.storageredirect"
    val shell = RootShell()
    val repo = SrxRepository(InstrumentationRegistry.getInstrumentation().targetContext, shell)
    try {
      check(shell.checkRoot()) { "管理应用 UID ${android.os.Process.myUid()} 未取得 root，未进入多用户编辑" }
      val inst = InstrumentationRegistry.getInstrumentation()
      val ui = inst.uiAutomation
      val template = requireNotNull(args.getString("auditTemplate"))
      fun node(text: String, click: Boolean = true) {
        val end = SystemClock.elapsedRealtime() + 15000
        var observed = ""
        do {
          val root = ui.rootInActiveWindow
          if (root?.packageName == "android") {
            val message =
                root
                    .findAccessibilityNodeInfosByViewId("android:id/message")
                    .firstOrNull()
                    ?.text
                    ?.toString()
                    .orEmpty()
            check(!message.contains("RELRO alignment check failed")) {
              "Manager 16 KiB compatibility warning: $message"
            }
          }
          if (root?.packageName == inst.targetContext.packageName) {
            val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            val found = mutableListOf<AccessibilityNodeInfo>()
            val visible = mutableListOf<String>()
            while (pending.isNotEmpty() && SystemClock.elapsedRealtime() < end) {
              val candidate = pending.removeFirst()
              val label = candidate.text?.toString().orEmpty()
              val description = candidate.contentDescription?.toString().orEmpty()
              if (candidate.isVisibleToUser) {
                visible.add(label.ifEmpty { description })
                val matches =
                    label.lineSequence().any { it == text } ||
                        description.lineSequence().any { it == text }
                if (
                    matches &&
                        !(text == pkg &&
                            (candidate.isEditable ||
                                candidate.className == "android.widget.EditText"))
                ) {
                  found.add(candidate)
                }
              }
              for (index in 0 until candidate.childCount) {
                candidate.getChild(index)?.let(pending::add)
              }
            }
            observed = visible.filter { it.isNotEmpty() }.distinct().joinToString("|").take(1200)
            val target = found.firstOrNull()
            if (target != null) {
              if (!click) return
              if (
                  generateSequence(target) { it.parent }
                      .firstOrNull { it.isClickable && it.isEnabled }
                      ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
              )
                  return
            }
          }
          SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < end)
        error("Manager did not expose $text; $observed")
      }
      // 本用例验证已完成引导的用户编辑配置，授权仍由上面的真实 root 检查确认。
      SrxOnboarding.markDone(inst.targetContext)
      ActivityScenario.launch(MainActivity::class.java).use { screen ->
        lateinit var model: SrxViewModel
        screen.onActivity { model = ViewModelProvider(it)[SrxViewModel::class.java] }
        node("应用")
        screen.onActivity { model.setSearch(pkg) }
        node(pkg)
        node("用户 0", false)
        node("启用重定向")
        check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        node("U0")
        node("U$secondary")
        node(pkg)
        node("用户 $secondary", false)
        node("启用重定向")
        val end = SystemClock.elapsedRealtime() + 15000
        while (true) {
          val users = repo.readAppConfig(pkg)?.users.orEmpty()
          if (users["0"]?.enabled == true && users[secondary]?.enabled == false) break
          check(SystemClock.elapsedRealtime() < end) {
            "Interleaved editor saves did not reach disk"
          }
          SystemClock.sleep(100)
        }
        node("配置模板")
        node("应用已有模板")
        node(template)
        node("应用模板", false)
        screen.onActivity { model.updateProfile { it.copy(enabled = true) } }
        node("应用")
        node("模板已应用到 1 个应用", false)
        val invalid = File.createTempFile("invalid-restore", ".zip", inst.targetContext.cacheDir)
        try {
          java.util.zip.ZipOutputStream(invalid.outputStream()).use {
            it.putNextEntry(java.util.zip.ZipEntry("wrong"))
          }
          screen.onActivity { model.restoreBackupFromUri(Uri.fromFile(invalid)) }
          node("备份包缺少 backup.json", false)
        } finally {
          check(invalid.delete())
        }
      }
      val disk = requireNotNull(repo.readAppConfig(pkg))
      assertTrue(disk.users.getValue("0").enabled)
      assertFalse(disk.users.getValue(secondary).enabled)
      assertEquals(listOf("Pictures/$template"), disk.users.getValue("0").allowedRealPaths)
    } finally {
      withContext(Dispatchers.Main.immediate) { repo.close() }
      shell.close()
    }
  }
}
