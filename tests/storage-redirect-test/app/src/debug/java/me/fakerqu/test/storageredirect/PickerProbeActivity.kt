package me.fakerqu.test.storageredirect

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.CompletableFuture

class PickerProbeActivity : Activity() {
  companion object {
    val requests = java.util.concurrent.ConcurrentHashMap<String, CompletableFuture<Uri?>>()
  }

  private var requestName: String? = null

  override fun onCreate(state: android.os.Bundle?) {
    super.onCreate(state)
    requestName = state?.getString("requestName")
  }

  override fun onSaveInstanceState(state: android.os.Bundle) {
    super.onSaveInstanceState(state)
    state.putString("requestName", requestName)
  }

  fun pick(name: String) {
    requestName = name
    startActivityForResult(
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
          addCategory(Intent.CATEGORY_OPENABLE)
          type = "text/plain"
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
          putExtra(Intent.EXTRA_TITLE, name)
          putExtra(
              DocumentsContract.EXTRA_INITIAL_URI,
              DocumentsContract.buildDocumentUri(
                  "com.android.externalstorage.documents",
                  "primary:Documents",
              ),
          )
        },
        47,
    )
  }

  @Deprecated("测试夹具直接接收系统选择器结果")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == 47)
        requests[requestName]?.complete(
            if (resultCode == RESULT_OK) requireNotNull(data?.data) else null
        )
  }
}
