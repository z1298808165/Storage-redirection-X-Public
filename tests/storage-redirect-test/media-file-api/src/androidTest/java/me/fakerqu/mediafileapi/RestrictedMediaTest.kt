package me.fakerqu.mediafileapi

import android.net.Uri
import android.os.Environment
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileNotFoundException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class RestrictedMediaTest {
  @Test
  fun foreignImageUsesTheCurrentReadGrant() {
    val args = InstrumentationRegistry.getArguments()
    val expectedRead = requireNotNull(args.getString("expectedRead")).toBooleanStrict()
    val uri = Uri.parse(requireNotNull(args.getString("foreignUri")))
    require(uri.authority == "media" && uri.lastPathSegment?.toLongOrNull() != null)
    assertFalse(Environment.isExternalStorageManager())
    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
    val visible =
        try {
          requireNotNull(resolver.query(uri, arrayOf("_id"), null, null, null)).use {
            if (it.moveToFirst()) it.getLong(0).toString() else "empty"
          }
        } catch (_: SecurityException) {
          "denied"
        }
    assertEquals(
        "uid=${android.os.Process.myUid()} uri=$uri query=$visible",
        expectedRead,
        visible == uri.lastPathSegment,
    )
    val digest =
        try {
          requireNotNull(resolver.openInputStream(uri)).use { stream ->
            MessageDigest.getInstance("SHA-256").digest(stream.readBytes()).joinToString("") {
              "%02x".format(it)
            }
          }
        } catch (_: SecurityException) {
          null
        } catch (_: FileNotFoundException) {
          null
        }
    if (expectedRead) assertEquals(args.getString("expectedDigest"), digest) else assertNull(digest)
    val deleted =
        try {
          resolver.delete(uri, null, null)
        } catch (_: SecurityException) {
          0
        }
    assertEquals("只读授权不得允许删除其它应用的媒体", 0, deleted)
    val writable =
        try {
          resolver.openFileDescriptor(uri, "rw")?.use { true } ?: false
        } catch (_: SecurityException) {
          false
        } catch (_: FileNotFoundException) {
          false
        }
    assertFalse("Read grant allowed a writable descriptor", writable)
  }
}
