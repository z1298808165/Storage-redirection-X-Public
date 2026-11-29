package me.fakerqu.test.storageredirect

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class MediaPreviewTest {
  private val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver

  private fun withPublished(
      collection: Uri,
      mime: String,
      name: String,
      bytes: ByteArray,
      check: (Uri) -> Unit,
  ) {
    val displayName = "srx-preview-${UUID.randomUUID()}-$name"
    val uri =
        requireNotNull(
            resolver.insert(
                collection,
                ContentValues().apply {
                  put("_display_name", displayName)
                  put("relative_path", "DCIM/SrxPreview/")
                  put("mime_type", mime)
                  put("is_pending", 1)
                },
            )
        )
    try {
      resolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
      assertEquals(
          1,
          resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null),
      )
      if (InstrumentationRegistry.getArguments().getString("mappedPreview") == "true") {
        val command = "su 0 sha256sum /data/media/0/DCIM/SrxPreviewMapped/$displayName"
        val fd =
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val digest =
            ParcelFileDescriptor.AutoCloseInputStream(fd)
                .bufferedReader()
                .use { it.readText() }
                .substringBefore(' ')
        val expected =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
              "%02x".format(it)
            }
        assertEquals("映射源文件内容不一致", expected, digest)
      }
      check(uri)
      assertArrayEquals(bytes, resolver.openInputStream(uri)!!.use { it.readBytes() })
    } finally {
      assertEquals(1, resolver.delete(uri, null, null))
    }
  }

  @Test
  fun imagePreviewUsesTheSelectedSource() {
    for (color in listOf(Color.RED, Color.BLUE)) {
      val image = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
      image.eraseColor(color)
      val jpeg =
          ByteArrayOutputStream().use { out ->
            try {
              assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 95, out))
              out.toByteArray()
            } finally {
              image.recycle()
            }
          }
      withPublished(
          MediaStore.Images.Media.getContentUri("external_primary"),
          "image/jpeg",
          "source.jpg",
          jpeg,
      ) { uri ->
        val preview = resolver.loadThumbnail(uri, Size(100, 100), null)
        try {
          val pixel = preview.getPixel(preview.width / 2, preview.height / 2)
          assertTrue(preview.width < 800 && preview.height < 600)
          assertTrue(
              if (color == Color.RED) Color.red(pixel) > 200 && Color.blue(pixel) < 50
              else Color.blue(pixel) > 200 && Color.red(pixel) < 50
          )
        } finally {
          preview.recycle()
        }
        val cancelled = CancellationSignal().apply { cancel() }
        try {
          resolver.loadThumbnail(uri, Size(100, 100), cancelled).also { it.recycle() }
          fail("取消请求仍返回预览")
        } catch (_: OperationCanceledException) {} catch (e: java.io.IOException) {
          assertTrue(cancelled.isCanceled)
        }
      }
    }
  }

  @Test
  fun videoPreviewIsAnImageAndRawReadIsVideo() {
    val video =
        InstrumentationRegistry.getInstrumentation().context.assets.open("preview-red.mp4").use {
          it.readBytes()
        }
    withPublished(
        MediaStore.Video.Media.getContentUri("external_primary"),
        "video/mp4",
        "source.mp4",
        video,
    ) { uri ->
      val image = resolver.loadThumbnail(uri, Size(120, 120), null)
      try {
        val pixel = image.getPixel(image.width / 2, image.height / 2)
        assertTrue(Color.red(pixel) > 200 && Color.blue(pixel) < 50 && Color.green(pixel) < 50)
      } finally {
        image.recycle()
      }
    }
  }
}
