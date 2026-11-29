package org.srx.hook

import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.Os
import android.util.Pair
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SafDocumentRowsTest {
  class Root(
      @JvmField val rootId: String,
      @JvmField val path: File,
      @JvmField val visiblePath: File,
  )

  class Roots(val root: Root) {
    fun getMostSpecificRootForPath(path: String, visible: Boolean): Root? {
      val prefix = (if (visible) root.visiblePath else root.path).path
      return root.takeIf { path == prefix || path.startsWith(prefix.trimEnd('/') + "/") }
    }
  }

  class Paired(val root: Root) {
    fun getRootAndRelativePath(path: String): Pair<Root, String> {
      if (!path.startsWith("/storage/")) throw FileNotFoundException(path)
      return Pair(root, path.removePrefix("/storage/"))
    }
  }

  class InvalidLayout {
    @JvmField var result: Pair<Any?, Any?>? = null

    fun getRootAndRelativePath(path: String): Pair<Any?, Any?>? = result

    companion object {
      @JvmStatic fun getFileForDocId(path: String): File = File(path)
    }
  }

  @Test
  fun incompatibleMethodsAndRootLayoutsFallBack() {
    val owner = InvalidLayout::class.java
    assertThrows(NoSuchMethodException::class.java) {
      SafDocumentRows.instanceMethod(owner, "getFileForDocId", File::class.java, String::class.java)
    }
    assertThrows(NoSuchMethodException::class.java) {
      SafDocumentRows.instanceMethod(
          owner,
          "getRootAndRelativePath",
          File::class.java,
          String::class.java,
      )
    }
    val resolver = SafDocumentRows.IdResolver(owner, Root::class.java)
    val receiver = InvalidLayout()
    val file = File("/storage/a")
    val root = Root("vol", file, file)
    for (pair in listOf(null, Pair(null, "a"), Pair("wrong root", "a"), Pair(root, 1))) {
      receiver.result = pair?.let { Pair(it.first, it.second) }
      assertNull(resolver.documentId(receiver, file))
    }
    assertNull(resolver.documentId(Paired(root), file))
  }

  @Test
  fun lookupUsesTheProvidersRootsWithoutProbingExistence() {
    val root = Root("vol", File("/mnt/media"), File("/storage/media"))
    fun path(name: String) =
        object : File(name) {
          override fun exists(): Boolean = error("document ID lookup called exists")

          override fun mkdir(): Boolean = error("document ID lookup called mkdir")
        }
    val old = SafDocumentRows.IdResolver(Roots::class.java, Root::class.java)
    val roots = Roots(root)
    for (prefix in listOf(root.path, root.visiblePath)) {
      assertEquals("vol:", old.documentId(roots, path(prefix.path)))
      assertEquals("vol:a/b", old.documentId(roots, path("$prefix/a/b")))
    }
    assertThrows(FileNotFoundException::class.java) { old.documentId(roots, path("/other/file")) }
    val pair = SafDocumentRows.IdResolver(Paired::class.java, Root::class.java)
    assertEquals("vol:a:b", pair.documentId(Paired(root), path("/storage/a:b")))
    assertThrows(FileNotFoundException::class.java) {
      pair.documentId(Paired(root), path("/other"))
    }
    assertEquals(
        "vol:abc",
        old.documentId(Roots(Root("vol", File("/"), root.visiblePath)), path("/abc")),
    )
  }

  private fun projection(vararg columns: String) = SafDocumentRows.Projection.forColumns(columns)

  @Test
  fun projectionOnlySharesMetadataThatTheRowWillRead() {
    for (columns in
        listOf(
            emptyArray(),
            arrayOf(Document.COLUMN_DISPLAY_NAME),
            arrayOf(Document.COLUMN_SIZE),
            arrayOf(Document.COLUMN_LAST_MODIFIED),
        )) {
      val p = projection(*columns)
      assertTrue(p.skipMime)
      assertFalse(p.snapshot)
    }
    val columns = arrayOf(Document.COLUMN_SIZE, Document.COLUMN_DISPLAY_NAME)
    assertSame(SafDocumentRows.Projection.SKIP_MIME, SafDocumentRows.Projection.forColumns(columns))
    columns[1] = Document.COLUMN_FLAGS
    assertSame(
        SafDocumentRows.Projection.SHARE_STAT,
        SafDocumentRows.Projection.forColumns(columns),
    )
    val times = projection(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    assertTrue(times.skipMime)
    assertTrue(times.snapshot)
    for (column in listOf(Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE, "vendor_metadata")) {
      assertFalse(projection(column).skipMime)
      assertFalse(projection(column, column).snapshot)
      assertTrue(projection(column, Document.COLUMN_SIZE).snapshot)
    }
    val custom =
        object : File("custom") {
          override fun length() = 42L
        }
    assertSame(custom, times.wrap(custom))
  }

  @Test
  fun callbacksPreservePathOnCreateAndLookupFailure() {
    val root = Root("primary", File("/mnt/primary"), File("/storage/primary"))
    val provider = Roots(root)
    val owner = Hooker::class.java.getDeclaredField("safRowProvider").apply { isAccessible = true }
    val bindings = Hooker::class.java.getDeclaredField("safIds").apply { isAccessible = true }
    val oldOwner = owner.get(null)
    val oldBindings = bindings.get(null)
    val file = File("/mnt/primary/missing.txt")
    try {
      owner.set(null, Roots::class.java)
      bindings.set(null, SafDocumentRows.IdResolver(Roots::class.java, Root::class.java))
      val create =
          object : Hooker() {
            override fun callBackup(args: Array<Any?>): Any {
              assertSame(file, args[1])
              assertEquals(true, args[2])
              return "created"
            }
          }
      assertEquals("primary:missing.txt", create.safIdCallback(arrayOf(provider, file, false)))
      assertEquals("created", create.safIdCallback(arrayOf(provider, file, true)))
      val denied = FileNotFoundException("volume detached")
      val failure =
          object : Hooker() {
            override fun callBackup(args: Array<Any?>): Any = throw denied
          }
      val row =
          object : Hooker() {
            override fun callBackup(args: Array<Any?>): Any =
                failure.safFileCallback(arrayOf(provider, "primary:a"))
          }
      android.database.MatrixCursor(arrayOf(Document.COLUMN_SIZE)).use { cursor ->
        val actual =
            assertThrows(FileNotFoundException::class.java) {
              row.safRowCallback(arrayOf(provider, cursor, "primary:a", null))
            }
        assertSame(denied, actual)
        assertNull(SafDocumentRows.pending.get())
      }
    } finally {
      bindings.set(null, oldBindings)
      owner.set(null, oldOwner)
    }
  }

  @Test
  fun nestedRowCannotConsumeAnOuterRowsFileLookup() {
    val provider = Roots(Root("vol", File("/internal"), File("/visible")))
    val id = "vol:a.txt"
    val file = File("/internal/a.txt")
    val owner = Hooker::class.java.getDeclaredField("safRowProvider").apply { isAccessible = true }
    val oldOwner = owner.get(null)
    val lookup =
        object : Hooker() {
          override fun callBackup(args: Array<Any?>): Any = file
        }
    fun resolve() = lookup.safFileCallback(arrayOf(provider, id))
    try {
      owner.set(null, Roots::class.java)
      android.database.MatrixCursor(arrayOf(Document.COLUMN_FLAGS)).use { inner ->
        android.database.MatrixCursor(arrayOf(Document.COLUMN_SIZE)).use { outer ->
          val nested =
              object : Hooker() {
                override fun callBackup(args: Array<Any?>): Any {
                  assertSame(file, resolve())
                  return Unit
                }
              }
          val row =
              object : Hooker() {
                override fun callBackup(args: Array<Any?>): Any {
                  for (child in
                      listOf(
                          arrayOf(provider, inner, id, null),
                          arrayOf(provider, inner, null, file),
                      )) {
                    nested.safRowCallback(child)
                  }
                  assertTrue(resolve() is SafDocumentRows.RowFile)
                  assertSame(file, resolve())
                  return Unit
                }
              }
          row.safRowCallback(arrayOf(provider, outer, id, null))
          assertNull(SafDocumentRows.pending.get())
        }
      }
    } finally {
      owner.set(null, oldOwner)
    }
  }

  @Test
  fun metadataIsPerRowAndFollowsLinksAndFileDefaults() {
    val parent =
        InstrumentationRegistry.getInstrumentation()
            .targetContext
            .cacheDir
            .resolve(UUID.randomUUID().toString())
    assertTrue(parent.mkdir())
    val p =
        projection(Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
    try {
      val file = parent.resolve("a.txt")
      val link = parent.resolve("link")
      val dirLink = parent.resolve("dirlink")
      val dir = parent.resolve("dir")
      assertTrue(dir.mkdir())
      Os.symlink(file.path, link.path)
      Os.symlink(dir.path, dirLink.path)
      fun matches(file: File) {
        val row = p.wrap(file)
        assertEquals(file.isDirectory, row.isDirectory)
        assertEquals(file.length(), row.length())
        assertEquals(file.lastModified(), row.lastModified())
        assertEquals(file.canWrite(), row.canWrite())
      }
      matches(file)
      matches(link)
      matches(dirLink)
      assertTrue(file.createNewFile())
      matches(file)
      for (stamp in listOf(0L, 31536000000L, 31536000001L, 1700000000123L)) {
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(file.setLastModified(stamp))
        matches(file)
        matches(link)
        val row = p.wrap(file)
        file.appendBytes(byteArrayOf(4))
        assertEquals(3L, row.length())
        assertEquals(stamp, row.lastModified())
        matches(file)
      }
      assertTrue(file.delete())
      matches(link)
    } finally {
      for (name in listOf("link", "dirlink", "a.txt", "dir")) parent.resolve(name).delete()
      assertTrue(parent.delete())
    }
  }

  @Test
  fun providerPublishesMatchingRows() {
    val inst = InstrumentationRegistry.getInstrumentation()
    val resolver = inst.targetContext.contentResolver
    val authority = "com.android.externalstorage.documents"
    val documents = DocumentsContract.buildDocumentUri(authority, "primary:Documents")
    inst.uiAutomation.adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
    try {
      val dir =
          checkNotNull(
              DocumentsContract.createDocument(
                  resolver,
                  documents,
                  Document.MIME_TYPE_DIR,
                  "SrxRows-${UUID.randomUUID()}",
              )
          )
      try {
        val file =
            checkNotNull(DocumentsContract.createDocument(resolver, dir, "text/plain", "a.txt"))
        resolver.openOutputStream(file, "wt")!!.use { it.write(byteArrayOf(1, 2, 3)) }
        val children =
            DocumentsContract.buildChildDocumentsUri(
                authority,
                DocumentsContract.getDocumentId(dir),
            )
        val full =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_FLAGS,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        fun row(uri: android.net.Uri, columns: Array<String>): List<String?> =
            resolver.query(uri, columns, null, null, null)!!.use { cursor ->
              assertTrue(cursor.moveToFirst())
              val values = columns.indices.map { cursor.getString(it) }
              assertFalse(cursor.moveToNext())
              values
            }
        val reference = row(file, full)
        assertEquals(
            listOf(DocumentsContract.getDocumentId(file), "a.txt", "text/plain"),
            reference.take(3),
        )
        assertTrue(reference[3]!!.toInt() and Document.FLAG_SUPPORTS_WRITE != 0)
        assertEquals("3", reference[4])
        assertTrue(reference[5]!!.toLong() > 31536000000L)
        assertEquals(reference, row(children, full))
        for (cols in
            listOf(
                arrayOf(full[0], full[1]),
                arrayOf(full[5], full[4]),
                arrayOf(full[2], full[2], full[0]),
            )) {
          val expected = cols.map { reference[full.indexOf(it)] }
          assertEquals(expected, row(children, cols))
          assertEquals(expected, row(file, cols))
        }
        assertEquals(listOf(Document.MIME_TYPE_DIR), row(dir, arrayOf(full[2])))
      } finally {
        assertTrue(DocumentsContract.deleteDocument(resolver, dir))
      }
    } finally {
      inst.uiAutomation.dropShellPermissionIdentity()
    }
  }
}
