package org.srx.manager.data

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.srx.manager.root.RootProcessStarter
import org.srx.manager.root.ShellExecutor
import org.srx.manager.root.ShellResult
import org.srx.manager.root.shellQuote

class ArchivePublicationTest {
  private val context
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private fun shell(command: String): Pair<Int, String> {
    val script = "( $command\n ); result=\$?; printf '\\nstatus=%d' \"\$result\""
    val pipes =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("su 0 sh")
    val output =
        ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { reader ->
          ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use { writer ->
            writer.write(script)
          }
          reader.readText()
        }
    return output.substringAfterLast("\nstatus=").toInt() to
        output.substringBeforeLast("\nstatus=").trimEnd()
  }

  @Test
  fun concurrentExportsPreserveOriginal() {
    val dir = shell("mktemp -d /data/local/tmp/srx-publication.XXXXXXXX").second
    require(Regex("/data/local/tmp/srx-publication\\.[A-Za-z0-9]{8}").matches(dir))
    val name = "archive 'one'.tar.gz"
    val workers = Executors.newFixedThreadPool(2)
    val original = shellQuote("$dir/$name")
    try {
      assertEquals(
          0,
          shell(
                  "printf original > $original && printf left > $dir/left && printf right > $dir/right && touch $dir/empty"
              )
              .first,
      )
      val sources = listOf("left", "right")
      val results =
          workers
              .invokeAll(
                  sources.map { source ->
                    Callable { shell(diagnosticPublishCommand("$dir/$source", dir, name, false)) }
                  }
              )
              .map { it.get() }
      assertTrue(results.toString(), results.all { it.first == 0 })
      assertEquals(2, results.map { it.second }.distinct().size)
      results.zip(sources).forEach { (result, source) ->
        assertNotEquals(name, result.second)
        assertEquals(source, shell("cat ${shellQuote("$dir/${result.second}")}").second)
      }
      for (bad in listOf("absent", "empty")) {
        assertNotEquals(0, shell(diagnosticPublishCommand("$dir/$bad", dir, name, false)).first)
      }
      assertEquals("original", shell("cat $original").second)
      assertEquals("", shell("find $dir -name '.srx-export.*'").second)
    } finally {
      workers.shutdownNow()
      assertEquals(0, shell("find $dir -maxdepth 1 -type f -delete && rmdir $dir").first)
    }
  }

  @Test
  fun cancelledExportPreservesOriginal() = runBlocking {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val resolver = context.contentResolver
    val parent =
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Documents",
        )
    automation.adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
    try {
      val dir =
          requireNotNull(
              DocumentsContract.createDocument(
                  resolver,
                  parent,
                  DocumentsContract.Document.MIME_TYPE_DIR,
                  "SrxExport-${UUID.randomUUID()}",
              )
          )
      try {
        val dirId = DocumentsContract.getDocumentId(dir)
        val tree = DocumentsContract.buildTreeDocumentUri(dir.authority, dirId)
        val name = "archive.tar.gz"
        val original =
            requireNotNull(
                DocumentsContract.createDocument(resolver, dir, "application/octet-stream", name)
            )
        val bytes = "keep original".toByteArray()
        resolver.openOutputStream(original, "wt")!!.use { it.write(bytes) }
        var copyStarted = false
        var monitorReached = false
        var archiveRemoved = false
        val job = launch {
          val owner = coroutineContext[Job]!!
          val commands =
              object : ShellExecutor {
                override suspend fun exec(
                    command: String,
                    timeoutMs: Long,
                    mountMaster: Boolean,
                    stdin: ByteArray?,
                ): ShellResult {
                  when {
                    command.contains("diagnostic-archive") -> Unit
                    command.startsWith("rm -f ") -> archiveRemoved = true
                    command.contains("source=%s|export_kind=%s") -> {
                      monitorReached = true
                      owner.cancel()
                    }
                    else -> error("意外的导出命令：$command")
                  }
                  return ShellResult(0, "", "")
                }
              }
          val producer = RootProcessStarter { args ->
            check(args.take(2) == listOf("su", "-c") && args.last().startsWith("cat "))
            copyStarted = true
            ProcessBuilder("/system/bin/sh", "-c", "printf new-content").start()
          }
          DiagnosticArchiveExporter(context, commands, RootFileStore(commands), producer)
              .exportToDirectory(tree, name)
          fail("取消后仍返回导出结果")
        }
        job.join()
        assertTrue(job.isCancelled && copyStarted && monitorReached && archiveRemoved)
        val children = DocumentsContract.buildChildDocumentsUri(dir.authority, dirId)
        resolver
            .query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )!!
            .use {
              assertEquals(1, it.count)
              assertTrue(it.moveToFirst())
              assertEquals(DocumentsContract.getDocumentId(original), it.getString(0))
            }
        assertArrayEquals(bytes, resolver.openInputStream(original)!!.use { it.readBytes() })
      } finally {
        assertTrue(DocumentsContract.deleteDocument(resolver, dir))
      }
    } finally {
      automation.dropShellPermissionIdentity()
    }
  }

  @Test
  fun backupReplacementMatchesZipBytes() {
    val file = File(context.cacheDir, UUID.randomUUID().toString())
    val small = "{\"apps\":[]}"
    val large = (1..800).joinToString(",", "[", "]")
    try {
      for (text in listOf(small, small, large, small)) {
        val archive = BackupArchiveCodec.encodeZip(text)
        BackupArchiveCodec.writeTo(context.contentResolver, Uri.fromFile(file), archive)
        assertArrayEquals(archive, file.readBytes())
        assertEquals(text, BackupArchiveCodec.decode(file.readBytes()))
        ZipFile(file).use { zip ->
          assertEquals(
              text,
              zip.getInputStream(zip.getEntry("backup.json")).bufferedReader().use {
                it.readText()
              },
          )
        }
      }
    } finally {
      file.delete()
    }
  }
}
