package me.fakerqu.test.storageredirect

import android.accessibilityservice.AccessibilityService
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PickerFlowTest {
  @Test fun cancelledSelectionDoesNotWrite() = exercise("cancel")

  @Test fun selectionDoesNotWrite() = exercise("select")

  @Test fun selectedDocumentWritesBytes() = exercise("write")

  @Test fun invalidatedSelectionDoesNotWrite() = exercise("invalidated")

  private fun exercise(operation: String) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val ui = inst.uiAutomation
    val resolver = inst.targetContext.contentResolver
    val uid = android.os.Process.myUid()
    fun rows(name: String): List<String> {
      val stream =
          ui.executeShellCommand(
              "su 0 cat /data/adb/modules/storage.redirect.x/logs/file_monitor.log"
          )
      return ParcelFileDescriptor.AutoCloseInputStream(stream).bufferedReader().useLines { lines ->
        lines
            .filter { row ->
              val fields = row.split('|')
              val packageName = inst.targetContext.packageName
              val attributed =
                  "caller_uid=$uid" in fields ||
                      (fields.getOrNull(1) == packageName &&
                          "event_role=observation" in fields &&
                          "identify_reliability=high" in fields &&
                          "observer_package=srx_daemon" in fields &&
                          (fields.any { it.startsWith("correlation_id=") && it.length > 15 } ||
                              ("source=ebpf" in fields && "identify_method=ebpf_uid" in fields)))
              fields.getOrNull(2) == packageName &&
                  fields.getOrNull(4)?.substringAfterLast('/') == name &&
                  attributed
            }
            .toList()
      }
    }
    fun success(row: String): Boolean =
        row.split('|').any {
          it.startsWith("ret=") && (it.removePrefix("ret=").toIntOrNull() ?: -1) >= 0
        } && "errno=0" in row.split('|')
    fun records(name: String) =
        rows(name).filter { "|SELECT|" in it && "|op=saf_select|" in it && success(it) }
    fun writeReports(name: String) =
        rows(name).filter { row ->
          row.split('|').any {
            it in
                setOf(
                    "op=write",
                    "op=open:write",
                    "op_filter=open:write",
                    "op_filter=provider_open:write",
                )
          } && "|op=saf_select|" !in row
        }
    fun assertNoSuccess(name: String, selectionAllowed: Boolean) {
      val end = SystemClock.elapsedRealtime() + 1500
      do {
        if (!selectionAllowed) assertTrue(records(name).isEmpty())
        assertTrue(
            "Unexpected successful write for $name",
            writeReports(name).none(::success),
        )
        SystemClock.sleep(100)
      } while (SystemClock.elapsedRealtime() < end)
    }
    val name = "srx-picker-${UUID.randomUUID()}.txt"
    val result = CompletableFuture<Uri?>()
    PickerProbeActivity.requests[name] = result
    val oldFlags = ui.serviceInfo.flags
    ui.serviceInfo =
        ui.serviceInfo.apply {
          flags =
              flags or
                  android.accessibilityservice.AccessibilityServiceInfo
                      .FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                  android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    try {
      ActivityScenario.launch(PickerProbeActivity::class.java).use { scenario ->
        scenario.onActivity { it.pick(name) }
        val deadline = SystemClock.elapsedRealtime() + 15000
        var clicked = false
        val actions = mutableSetOf<String>()
        var windowState = ""
        while (!clicked && !result.isDone && SystemClock.elapsedRealtime() < deadline) {
          val root = ui.rootInActiveWindow
          if (root?.packageName?.toString()?.endsWith(".documentsui") == true) {
            if (operation == "cancel") {
              val ime =
                  ui.windows.any {
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
                  }
              val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
              val labels = mutableListOf<String>()
              while (nodes.isNotEmpty() && labels.size < 80) {
                val node = nodes.removeFirst()
                if (node.isVisibleToUser) {
                  (node.text ?: node.contentDescription)?.toString()?.let(labels::add)
                  for (index in 0 until node.childCount) node.getChild(index)?.let(nodes::add)
                }
              }
              windowState = labels.joinToString("|")
              val action = "${root.windowId}/back/ime=$ime/$windowState"
              if (
                  action !in actions &&
                      ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
              ) {
                actions.add(action)
              }
            } else {
              val primary =
                  root.findAccessibilityNodeInfosByViewId("android:id/button1").orEmpty() +
                      root
                          .findAccessibilityNodeInfosByViewId("${root.packageName}:id/button_save")
                          .orEmpty() +
                      root.findAccessibilityNodeInfosByText("Save").orEmpty()
              clicked =
                  primary
                      .firstOrNull { it.isClickable && it.isEnabled }
                      ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
          }
          if (!clicked) SystemClock.sleep(100)
        }
        fun state() =
            "操作=$operation 请求=$name 窗口=${ui.rootInActiveWindow?.packageName} 内容=$windowState actions=$actions lifecycle=${scenario.state}"
        assertTrue(
            "未能操作系统文档选择器：${state()}",
            clicked || result.isDone || operation == "cancel" && actions.isNotEmpty(),
        )
        val uri =
            try {
              result.get(15, TimeUnit.SECONDS)
            } catch (error: java.util.concurrent.TimeoutException) {
              throw AssertionError("未收到选择器结果：${state()}", error)
            }
        if (operation == "cancel") {
          assertNull(uri)
          assertNoSuccess(name, false)
          return@use
        }
        requireNotNull(uri)
        assertEquals(name, DocumentsContract.getDocumentId(uri).substringAfterLast('/'))
        var removed = false
        try {
          val end = SystemClock.elapsedRealtime() + 5000
          while (records(name).isEmpty() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(
              100
          )
          assertEquals(1, records(name).size)
          when (operation) {
            "select" ->
                assertEquals(
                    0,
                    requireNotNull(resolver.openInputStream(uri)).use { it.readBytes().size },
                )
            "write" -> {
              requireNotNull(resolver.openOutputStream(uri, "wt")).use {
                it.write(name.toByteArray())
              }
              assertArrayEquals(
                  name.toByteArray(),
                  requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() },
              )
              val until = SystemClock.elapsedRealtime() + 5000
              while (
                  writeReports(name).none(::success) && SystemClock.elapsedRealtime() < until
              ) SystemClock.sleep(100)
              assertTrue("写入成功后未找到独立的写入记录：${rows(name)}", writeReports(name).any(::success))
            }
            "invalidated" -> {
              removed = DocumentsContract.deleteDocument(resolver, uri)
              assertTrue(removed)
              val failure =
                  runCatching { requireNotNull(resolver.openOutputStream(uri, "wt")).close() }
                      .exceptionOrNull()
              assertTrue(
                  "失效 URI 仍可写入或返回了无关错误：$failure",
                  failure is SecurityException || failure is java.io.FileNotFoundException,
              )
            }
          }
          if (operation != "write") assertNoSuccess(name, true)
          assertEquals(1, records(name).size)
        } finally {
          if (!removed) assertTrue(DocumentsContract.deleteDocument(resolver, uri))
        }
      }
    } finally {
      PickerProbeActivity.requests.remove(name)
      ui.serviceInfo = ui.serviceInfo.apply { flags = oldFlags }
    }
  }
}
