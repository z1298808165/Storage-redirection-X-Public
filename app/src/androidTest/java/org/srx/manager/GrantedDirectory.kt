package org.srx.manager

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CompletableFuture

private fun clickAccessibleNode(node: AccessibilityNodeInfo): Boolean {
  var candidate: AccessibilityNodeInfo? = node
  repeat(5) {
    val current = candidate ?: return false
    if (
        current.isVisibleToUser &&
            current.isEnabled &&
            current.isClickable &&
            current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    )
        return true
    candidate = current.parent
  }
  return false
}

private fun AccessibilityNodeInfo.nodes(): Sequence<AccessibilityNodeInfo> = sequence {
  yield(this@nodes)
  for (i in 0 until childCount) getChild(i)?.let { yieldAll(it.nodes()) }
}

private fun AccessibilityNodeInfo.inFolderList(): Boolean =
    generateSequence(parent) { it.parent }
        .any {
          it.className?.toString()?.endsWith("RecyclerView") == true ||
              it.viewIdResourceName?.substringAfterLast('/') == "dir_list"
        }

private fun AccessibilityNodeInfo.label() =
    text?.toString()?.takeIf { it.isNotBlank() } ?: contentDescription?.toString().orEmpty()

internal suspend fun <T> withGrantedDirectory(run: suspend (Uri, Uri) -> T): T {
  val inst = InstrumentationRegistry.getInstrumentation()
  val ui = inst.uiAutomation
  val serviceInfo = ui.serviceInfo
  val previousFlags = serviceInfo.flags
  val key = "SrxTree-${UUID.randomUUID()}"
  val path = "/sdcard/Documents/$key"
  var created = false
  fun shell(command: String) =
      ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
          .bufferedReader()
          .use { it.readText().trim() }
  val future = CompletableFuture<Uri?>()
  TreeGrantActivity.requests[key] = future
  try {
    serviceInfo.flags = previousFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    ui.serviceInfo = serviceInfo
    val intent =
        Intent(inst.targetContext, TreeGrantActivity::class.java)
            .putExtra("directory", key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ActivityScenario.launch<TreeGrantActivity>(intent).use { scenario ->
      scenario.onActivity { it.selectDirectory() }
      val end = SystemClock.elapsedRealtime() + 20000
      val clicked = mutableSetOf<String>()
      val navigated = mutableSetOf<String>()
      while (!future.isDone && SystemClock.elapsedRealtime() < end) {
        val root = ui.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (root != null && pkg == "android" && !future.isDone) {
          val warning =
              root
                  .findAccessibilityNodeInfosByViewId("android:id/message")
                  .singleOrNull()
                  ?.text
                  ?.toString()
                  .orEmpty()
          check(!warning.contains("16 KB") && !warning.contains("RELRO")) {
            "${inst.targetContext.packageName}: window=$pkg/${root.windowId}: $warning"
          }
        }
        if (
            root != null &&
                (pkg.endsWith(".documentsui") ||
                    (pkg == "android" && (clicked.isNotEmpty() || "create" in navigated)))
        ) {
          val nodes = root.nodes().take(512).toList()
          val nameField = nodes.firstOrNull { it.isEditable && it.isVisibleToUser }
          if (nameField != null && "create" in navigated) {
            if (nameField.text?.toString() != key) {
              nameField.performAction(
                  AccessibilityNodeInfo.ACTION_SET_TEXT,
                  Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        key,
                    )
                  },
              )
            } else {
              val ok = nodes.firstOrNull { it.viewIdResourceName == "android:id/button1" }
              if (ok != null && clickAccessibleNode(ok)) {
                navigated.add("created")
                created = true
              }
            }
            SystemClock.sleep(100)
            continue
          }
          val targets = nodes.filter { it.label() == key }
          val currentDirectory =
              targets.any {
                it.viewIdResourceName?.endsWith("/breadcrumb_text") == true ||
                    (it.className == "android.widget.TextView" && !it.inFolderList())
              }
          val folderRow = targets.firstOrNull { it.inFolderList() }
          val button =
              if (clicked.isNotEmpty()) {
                nodes.firstOrNull {
                  it.viewIdResourceName == "android:id/button1" ||
                      (it.className == "android.widget.Button" && it.label().equals("Allow", true))
                }
              } else if (currentDirectory) {
                nodes.firstOrNull {
                  it.viewIdResourceName?.substringAfterLast('/') in
                      setOf("action_menu_select", "button_select") ||
                      (it.className == "android.widget.Button" &&
                          it.label().equals("Use this folder", true))
                }
              } else null
          if (button != null) {
            val action = "${root.windowId}/${button.viewIdResourceName}/${button.label()}"
            if (action !in clicked && clickAccessibleNode(button)) clicked.add(action)
          } else if (clicked.isEmpty() && !currentDirectory) {
            val parentOpen =
                nodes.any {
                  it.viewIdResourceName?.endsWith("/breadcrumb_text") == true &&
                      it.label() == "Documents"
                }
            val destination =
                folderRow
                    ?: nodes.firstOrNull {
                      parentOpen &&
                          "create" !in navigated &&
                          it.viewIdResourceName?.endsWith("/option_menu_create_dir") == true
                    }
                    ?: nodes.firstOrNull {
                      it.label() in setOf("Documents", "Internal storage") &&
                          it.label() !in navigated
                    }
                    ?: nodes.firstOrNull {
                      it.viewIdResourceName == "android:id/home" && "navigation" !in navigated
                    }
            if (destination != null && clickAccessibleNode(destination)) {
              navigated.add(
                  if (destination.viewIdResourceName?.endsWith("/option_menu_create_dir") == true)
                      "create"
                  else destination.label().ifEmpty { "navigation" }
              )
            }
          }
        }
        SystemClock.sleep(100)
      }
      check(future.isDone) {
        val lastTree =
            ui.rootInActiveWindow?.nodes()?.take(80)?.joinToString(" | ") {
              "${it.viewIdResourceName}:${it.label()}:visible=${it.isVisibleToUser}:clickable=${it.isClickable}:enabled=${it.isEnabled}"
            }
        "目录授权未返回：$key，窗口=${ui.rootInActiveWindow?.packageName}，导航=$navigated，操作=$clicked，页面=$lastTree"
      }
      val tree = requireNotNull(future.get())
      val id = DocumentsContract.getTreeDocumentId(tree)
      check(
          tree.authority == "com.android.externalstorage.documents" &&
              id == "primary:Documents/$key"
      )
      check(created) { "目录缺少本轮创建回执：$id" }
      val document = DocumentsContract.buildDocumentUriUsingTree(tree, id)
      try {
        return run(tree, document)
      } finally {
        check(DocumentsContract.deleteDocument(inst.targetContext.contentResolver, document))
        created = false
      }
    }
  } finally {
    serviceInfo.flags = previousFlags
    ui.serviceInfo = serviceInfo
    TreeGrantActivity.requests.remove(key)
    if (created) check(shell("rmdir $path").isEmpty()) { "本轮目录未清空：$path" }
  }
}

internal fun loadedRows(uri: Uri, projection: Array<String>): Cursor {
  val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
  val end = SystemClock.elapsedRealtime() + 5000
  while (true) {
    val cursor = requireNotNull(resolver.query(uri, projection, null, null, null))
    if (!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) return cursor
    cursor.close()
    check(SystemClock.elapsedRealtime() < end) { "目录仍在加载：$uri" }
    SystemClock.sleep(100)
  }
}
