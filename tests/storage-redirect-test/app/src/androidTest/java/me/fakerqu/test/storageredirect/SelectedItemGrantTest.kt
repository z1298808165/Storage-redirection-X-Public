package me.fakerqu.test.storageredirect

import android.content.ContentResolver
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Process
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class SelectedItemGrantTest {
  @Test
  fun ownerChangesOnlyTheNamedItemGrant() {
    val args = InstrumentationRegistry.getArguments()
    val uri = Uri.parse(requireNotNull(args.getString("foreignUri")))
    val label = requireNotNull(args.getString("fixtureName"))
    require(Regex("SrxAudit-[0-9a-f]{32}\\.jpg").matches(label))
    require(uri.authority == "media" && uri.lastPathSegment?.toLongOrNull() != null)
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val fields =
        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
    requireNotNull(context.contentResolver.query(uri, fields, null, null, null)).use { cursor ->
      assertTrue(cursor.moveToFirst())
      assertEquals(label, cursor.getString(0))
      assertEquals(context.packageName, cursor.getString(1))
      assertFalse(cursor.moveToNext())
    }
    val peer = "me.fakerqu.mediafileapi.test"
    assertNotEquals(Process.myUid(), context.packageManager.getApplicationInfo(peer, 0).uid)
    val sibling = Uri.parse(requireNotNull(args.getString("siblingUri")))
    require(uri != sibling && sibling.authority == uri.authority)
    val resolver = context.contentResolver
    val service = Uri.parse("content://org.srx.test.wal")
    val expected =
        requireNotNull(resolver.openInputStream(uri)).use {
          java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes())
        }
    fun verify(target: Uri, allowed: Boolean) {
      val facts = requireNotNull(resolver.call(service, "readGrant", target.toString(), null))
      val detail =
          "uri=$target uid=${facts.getInt("uid")} grant=${facts.getInt("grant")} query=${facts.getString("query")}"
      assertEquals(
          detail,
          context.packageManager.getApplicationInfo(peer, 0).uid,
          facts.getInt("uid"),
      )
      assertFalse(detail, facts.getBoolean("manager"))
      assertEquals(
          detail,
          allowed,
          facts.getInt("grant") == android.content.pm.PackageManager.PERMISSION_GRANTED,
      )
      assertEquals(detail, allowed, facts.getString("query") == target.lastPathSegment)
      if (allowed) assertArrayEquals(detail, expected, facts.getByteArray("digest"))
      else assertNull(detail, facts.getByteArray("digest"))
      assertFalse(detail, facts.getBoolean("writable"))
    }
    verify(uri, false)
    verify(sibling, false)
    context.grantUriPermission(peer, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
      verify(uri, true)
      verify(sibling, false)
      val notified = java.util.concurrent.CountDownLatch(1)
      val observer =
          object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uris: Collection<Uri>, flags: Int) {
              if (
                  flags and ContentResolver.NOTIFY_DELETE != 0 &&
                      uris.any { it == uri || it == sibling }
              )
                  notified.countDown()
            }
          }
      resolver.registerContentObserver(uri, false, observer)
      try {
        resolver.registerContentObserver(sibling, false, observer)
        val result =
            requireNotNull(
                resolver.call(
                    Uri.parse("content://org.srx.test.wal"),
                    "tryDelete",
                    uri.toString(),
                    null,
                )
            )
        assertEquals(0, result.getInt("count", -1))
        assertFalse(notified.await(2, java.util.concurrent.TimeUnit.SECONDS))
      } finally {
        resolver.unregisterContentObserver(observer)
      }
      requireNotNull(resolver.call(service, "holdRead", uri.toString(), null))
      val result: android.os.Bundle
      try {
        context.revokeUriPermission(peer, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
      } finally {
        result = requireNotNull(resolver.call(service, "finishRead", uri.toString(), null))
      }
      assertFalse(result.getBoolean("reopened", true))
      assertArrayEquals(expected, result.getByteArray("digest"))
      verify(uri, false)
      verify(sibling, false)
    } finally {
      context.revokeUriPermission(peer, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  }
}
