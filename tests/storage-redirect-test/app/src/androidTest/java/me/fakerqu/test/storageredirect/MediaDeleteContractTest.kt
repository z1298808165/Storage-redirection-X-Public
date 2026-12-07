package me.fakerqu.test.storageredirect

import android.content.ContentResolver
import android.content.ContentValues
import android.database.ContentObserver
import android.net.Uri
import android.os.Process
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class MediaDeleteContractTest {
  @Test
  fun deletingOneItemPreservesItsSibling() {
    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
    val collection = MediaStore.Downloads.getContentUri("external_primary")
    val created = mutableListOf<Uri>()
    val prefix = UUID.randomUUID().toString()
    val user = Process.myUid() / 100000
    fun physical(label: String): List<String> {
      val leaf = "Download/$prefix-$label.txt"
      val publicPath = "/data/media/$user/$leaf"
      val privatePath =
          "/data/media/$user/Android/data/me.fakerqu.test.storageredirect/sdcard/$leaf"
      val script =
          "test -x /data/media/$user; for f in $publicPath $privatePath; do if test -f \"\$f\"; then sha256sum \"\$f\"; fi; done"
      return physicalProbe(script)
    }
    try {
      for (label in listOf("item", "sibling")) {
        val values =
            ContentValues().apply {
              put("_display_name", "$prefix-$label.txt")
              put("relative_path", "Download/")
              put("mime_type", "text/plain")
              put("is_pending", 1)
            }
        val uri = requireNotNull(resolver.insert(collection, values))
        created.add(uri)
        requireNotNull(resolver.openOutputStream(uri)).use { it.write(label.toByteArray()) }
        assertEquals(
            1,
            resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null),
        )
      }
      val deleted = created.first()
      assertEquals(1, physical("item").size)
      val siblingBefore = physical("sibling")
      assertEquals(1, siblingBefore.size)
      val notices = LinkedBlockingQueue<Uri>()
      val observer =
          object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uris: Collection<Uri>, flags: Int) {
              if (flags and ContentResolver.NOTIFY_DELETE != 0) notices.addAll(uris)
            }
          }
      resolver.registerContentObserver(collection, true, observer)
      try {
        assertEquals(1, resolver.delete(deleted, null, null))
        val deadline = android.os.SystemClock.elapsedRealtime() + 10000
        val received = mutableListOf<Uri>()
        while (deleted !in received) {
          val remaining = deadline - android.os.SystemClock.elapsedRealtime()
          check(remaining > 0) { "Missing delete notification: $received" }
          received += requireNotNull(notices.poll(remaining, TimeUnit.MILLISECONDS))
        }
        while (true) received += notices.poll(500, TimeUnit.MILLISECONDS) ?: break
        assertFalse(created.last() in received)
      } finally {
        resolver.unregisterContentObserver(observer)
      }
      requireNotNull(
              resolver.query(
                  collection,
                  arrayOf("_id"),
                  "_id=?",
                  arrayOf(deleted.lastPathSegment!!),
                  null,
              )
          )
          .use { assertEquals(0, it.count) }
      assertThrows(java.io.FileNotFoundException::class.java) {
        resolver.openInputStream(deleted)?.close()
      }
      requireNotNull(resolver.openInputStream(created.last())).use {
        assertArrayEquals("sibling".toByteArray(), it.readBytes())
      }
      assertTrue(physical("item").isEmpty())
      assertEquals(siblingBefore, physical("sibling"))
    } finally {
      created.asReversed().forEach { uri -> resolver.delete(uri, null, null) }
    }
  }
}
