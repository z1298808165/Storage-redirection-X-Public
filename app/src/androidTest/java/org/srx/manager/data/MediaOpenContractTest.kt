package org.srx.manager.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.srx.hook.Hooker

class MediaOpenContractTest {
  @Test
  fun selectionRespectsDocumentAuthority() {
    val target =
        Hooker::class
            .java
            .getDeclaredMethod("safSelectionTarget", Uri::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
    fun uri(authority: String, id: String) =
        android.provider.DocumentsContract.buildDocumentUri(authority, id)
    val authority = "com.android.externalstorage.documents"
    assertEquals(
        "/storage/emulated/10/Download/a|b",
        target.invoke(null, uri(authority, "primary:Download/a|b"), 10),
    )
    for (opaque in
        listOf(
            uri("cloud.example", "primary:Download/a"),
            uri(authority, "primary:../a"),
            uri(authority, "other:Download/a"),
        )) {
      assertEquals(opaque.toString(), target.invoke(null, opaque, 10))
    }
    assertNull(target.invoke(null, Uri.parse("file:///tmp/a"), 10))
  }

  class Provider : ContentProvider() {
    var paths = listOf<String?>()
    var closed = 0
    var failure: RuntimeException? = null

    override fun onCreate() = true

    override fun getType(u: Uri) = "image/jpeg"

    override fun insert(u: Uri, v: ContentValues?) = throw UnsupportedOperationException()

    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0

    override fun query(
        u: Uri,
        p: Array<out String>?,
        s: String?,
        a: Array<out String>?,
        sort: String?,
    ): Cursor {
      failure?.let { throw it }
      return object : MatrixCursor(arrayOf("_data")) {
            override fun close() {
              super.close()
              closed++
            }
          }
          .apply { paths.forEach { addRow(arrayOf(it)) } }
    }
  }

  @Test
  fun originalQueryExceptionIsPreserved() {
    val provider = Provider()
    val hook = Hooker()
    val method =
        Provider::class
            .java
            .getMethod(
                "query",
                Uri::class.java,
                Array<String>::class.java,
                String::class.java,
                Array<String>::class.java,
                String::class.java,
            )
    Hooker::class.java.getDeclaredField("target").apply {
      isAccessible = true
      set(hook, method)
    }
    hook.backup = method
    for (failure in
        listOf(OperationCanceledException(), IllegalArgumentException(), SecurityException())) {
      provider.failure = failure
      assertSame(
          failure,
          assertThrows(RuntimeException::class.java) {
            hook.callBackup(arrayOf(provider, Uri.EMPTY, null, null, null, null))
          },
      )
    }
  }

  @Test
  fun collectionHintsRequireOneRow() {
    val provider = Provider()
    val method =
        Hooker::class
            .java
            .getDeclaredMethod(
                "queryDataPath",
                ContentProvider::class.java,
                Uri::class.java,
                Boolean::class.javaPrimitiveType,
            )
            .apply { isAccessible = true }
    val cases = listOf(emptyList(), listOf(null), listOf("A"), listOf("A", "B"), listOf("B", "A"))
    for (paths in cases) {
      provider.paths = paths
      assertEquals(paths.singleOrNull(), method.invoke(null, provider, Uri.EMPTY, true))
      assertEquals(paths.firstOrNull(), method.invoke(null, provider, Uri.EMPTY, false))
    }
    assertEquals(cases.size * 2, provider.closed)
  }

  @Test
  fun typedRequestsKeepProviderSemantics() {
    val method =
        Hooker::class.java.getDeclaredMethod("isRawTypedOpen", Array<Any>::class.java).apply {
          isAccessible = true
        }
    fun raw(vararg args: Any?) = method.invoke(null, args as Any) as Boolean
    assertTrue(raw(Uri.EMPTY, "*/*", Bundle.EMPTY, null))
    assertTrue(raw(Uri.EMPTY, "*/*"))
    assertFalse(raw(Uri.EMPTY, "image/*"))
    assertFalse(raw(Uri.EMPTY, "*/*", null, CancellationSignal()))
    assertFalse(
        raw(
            Uri.EMPTY,
            "*/*",
            Bundle().apply { putInt(android.content.ContentResolver.EXTRA_SIZE, 1) },
        )
    )
  }

  @Test
  fun mappedOpensKeepPlatformModes() {
    val root =
        File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            UUID.randomUUID().toString(),
        )
    assertTrue(root.mkdir())
    val open =
        Hooker::class
            .java
            .getDeclaredMethod(
                "openMappedFile",
                Method::class.java,
                File::class.java,
                String::class.java,
            )
            .apply { isAccessible = true }
    try {
      for (name in listOf("openFile", "openAssetFile")) for (mode in
          listOf("r", "w", "wt", "wa", "rw", "rwt")) for (existing in
          listOf(false, true)) for (write in listOf(false, true)) {
        val method =
            ContentProvider::class.java.getMethod(name, Uri::class.java, String::class.java)
        fun observe(mapped: Boolean): List<Any?> {
          val file = File(root, UUID.randomUUID().toString())
          if (existing) file.writeText("ABCDE")
          val fd =
              try {
                if (mapped) {
                  val result = open.invoke(null, method, file, mode)
                  if (result is AssetFileDescriptor) result.parcelFileDescriptor
                  else result as ParcelFileDescriptor
                } else ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
              } catch (e: InvocationTargetException) {
                if (e.cause !is FileNotFoundException) throw e
                return listOf("missing", file.exists())
              } catch (_: FileNotFoundException) {
                return listOf("missing", file.exists())
              }
          return fd.use {
            val initial = file.readText()
            val flags = Os.fcntlInt(it.fileDescriptor, OsConstants.F_GETFL, 0)
            if (write && mode != "r") {
              Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET)
              Os.write(it.fileDescriptor, byteArrayOf(88), 0, 1)
            }
            listOf(
                initial,
                file.readText(),
                flags and (OsConstants.O_ACCMODE or OsConstants.O_APPEND),
            )
          }
        }
        assertEquals("$name/$mode/$existing/$write", observe(false), observe(true))
      }
    } finally {
      root.deleteRecursively()
    }
  }
}
