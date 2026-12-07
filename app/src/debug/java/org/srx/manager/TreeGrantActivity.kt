package org.srx.manager

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

class TreeGrantActivity : Activity() {
  companion object {
    val requests = ConcurrentHashMap<String, CompletableFuture<Uri?>>()
  }

  fun selectDirectory() {
    val key = requireNotNull(intent.getStringExtra("directory"))
    if (requests.containsKey(key)) {
      startActivityForResult(
          Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            val handlers =
                packageManager.queryIntentActivities(
                    this,
                    android.content.pm.PackageManager.MATCH_SYSTEM_ONLY,
                )
            setPackage(
                handlers
                    .map { it.activityInfo.packageName }
                    .distinct()
                    .single { it.endsWith(".documentsui") }
            )
            putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:Documents",
                ),
            )
          },
          1,
      )
    }
  }

  @Deprecated("测试夹具接收系统目录授权")
  override fun onActivityResult(request: Int, result: Int, data: Intent?) {
    super.onActivityResult(request, result, data)
    if (request == 1)
        requests[intent.getStringExtra("directory")]?.complete(
            if (result == RESULT_OK) data?.data else null
        )
  }
}
