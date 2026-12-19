package me.fakerqu.test.storageredirect.test

import android.app.DownloadManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import me.fakerqu.mediafileapi.AndroidFileApi

class FileTestCases(
    private val context: Context,
) {
  private val api = AndroidFileApi()

  /** 稳定的小体积文件；下载是否成功不是断言目标，提供器创建目标文件才是。 */
  private val defaultDownloadUrl: String = "https://www.baidu.com/img/flexible/logo/pc/result.png"
  private val defaultRoot: File
    get() =
        File(
            context.getExternalFilesDir("srt_file_tests")
                ?: error("external files dir unavailable"),
            "workspace",
        )

  fun listDir(args: TestCaseArgs): TestResult =
      TestCase.FILE_LIST_DIR.measure {
        val dirPath = args.fileDir ?: args.filePath
        if (dirPath.isNullOrBlank()) {
          return@measure TestCase.FILE_LIST_DIR.fail(
              message =
                  "missing required parameter: ${TestCaseArgs.EXTRA_FILE_DIR} or ${TestCaseArgs.EXTRA_FILE_PATH}",
          )
        }
        val dir = File(dirPath)
        if (!dir.isDirectory) {
          return@measure TestCase.FILE_LIST_DIR.fail(
              message = "path is not a directory",
              metadata = mapOf("path" to dirPath),
          )
        }
        val listed = dir.listFilesOrFail().toList()
        val entries =
            listed.map { file -> file.name.ifBlank { "." } }.sorted().take(MAX_LISTED_ENTRIES)
        TestCase.FILE_LIST_DIR.pass(
            message = "list completed",
            metadata =
                mapOf(
                    "path" to dirPath,
                    "listedCount" to listed.size.toString(),
                    "entries" to entries.joinToString("|"),
                ),
        )
      }

  fun listDirTree(args: TestCaseArgs): TestResult =
      TestCase.FILE_LIST_DIR_TREE.measure {
        val dirPath = args.fileDir ?: args.filePath
        if (dirPath.isNullOrBlank()) {
          return@measure TestCase.FILE_LIST_DIR_TREE.fail(
              message =
                  "missing required parameter: ${TestCaseArgs.EXTRA_FILE_DIR} or ${TestCaseArgs.EXTRA_FILE_PATH}",
          )
        }
        val root = File(dirPath)
        if (!root.isDirectory) {
          return@measure TestCase.FILE_LIST_DIR_TREE.fail(
              message = "path is not a directory",
              metadata = mapOf("path" to dirPath),
          )
        }
        val children = root.listFilesOrFail().filter(File::isDirectory)
        var listedEntries = 0
        children.forEach { child -> listedEntries += child.listFilesOrFail().size }
        TestCase.FILE_LIST_DIR_TREE.pass(
            message = "directory tree listed",
            metadata =
                mapOf(
                    "path" to dirPath,
                    "listedDirectories" to children.size.toString(),
                    "listedEntries" to listedEntries.toString(),
                ),
        )
      }

  fun create(args: TestCaseArgs): TestResult =
      TestCase.FILE_CREATE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_CREATE)
                ?: return@measure args.missingPathResult(TestCase.FILE_CREATE)
        val created = api.createFile(targetPath)
        if (!created.existsEventually()) {
          return@measure TestCase.FILE_CREATE.fail(
              message = "createFile failed",
              metadata = mapOf("path" to targetPath),
          )
        }
        args.payload?.let { payload -> created.writeBytes(payload) }
        TestCase.FILE_CREATE.pass(
            message = "file created",
            metadata = mapOf("path" to targetPath),
        )
      }

  fun read(args: TestCaseArgs): TestResult =
      TestCase.FILE_READ.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_READ)
                ?: return@measure args.missingPathResult(TestCase.FILE_READ)
        val readBack = api.readFile(targetPath).use { it.readBytes() }
        val expected = args.expectedPayload
        if (expected != null && !readBack.contentEquals(expected)) {
          return@measure TestCase.FILE_READ.fail(
              message = "read content mismatch",
              metadata = pathMetadata(targetPath),
          )
        }
        TestCase.FILE_READ.pass(
            message = if (expected != null) "read matched expected payload" else "read completed",
            metadata = pathMetadata(targetPath) + mapOf("bytesRead" to readBack.size.toString()),
        )
      }

  fun mediaProviderRead(args: TestCaseArgs): TestResult =
      TestCase.FILE_MEDIA_PROVIDER_READ.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_MEDIA_PROVIDER_READ)
                ?: return@measure args.missingPathResult(TestCase.FILE_MEDIA_PROVIDER_READ)
        val expected = args.expectedPayload
        val viewRead = readThroughMediaProvider(targetPath)
        val metadata =
            pathMetadata(targetPath) +
                mapOf(
                    "uri" to viewRead.uri,
                    "provider" to viewRead.provider,
                    "bytesRead" to viewRead.bytes.size.toString(),
                    "sha256" to sha256Hex(viewRead.bytes),
                    "mediaViewDev" to viewRead.mediaViewDev,
                )
        if (expected != null && !viewRead.bytes.contentEquals(expected)) {
          return@measure TestCase.FILE_MEDIA_PROVIDER_READ.fail(
              message = "MediaProvider read content mismatch",
              metadata = metadata,
          )
        }
        TestCase.FILE_MEDIA_PROVIDER_READ.pass(
            message =
                if (expected != null) "MediaProvider view read matched expected payload"
                else "MediaProvider view read completed",
            metadata = metadata,
        )
      }

  // 由真实系统调用方回读：媒体文件经 MediaScannerConnection 扫描并打开 MediaStore URI。
  // 以点开头的隐藏文件不会被目录扫描收录，但显式 scanFile 仍由 MediaProvider 写入
  // Files 表并返回 content://media/... URI，因此同样经 MediaProvider 打开。
  // 返回 fd 的 st_dev 与内容代表系统视图，而不是应用进程的模块 FUSE 视图。
  private fun readThroughMediaProvider(targetPath: String): MediaProviderViewRead {
    val uri =
        checkNotNull(scanForMediaUri(targetPath)) {
          "MediaProvider scan returned no uri for $targetPath"
        }
    val descriptor =
        checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")) {
          "MediaProvider open returned no descriptor for $uri"
        }
    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
      val mediaViewDev = Os.fstat(stream.fd).st_dev.toString()
      val bytes = stream.readBytes()
      return MediaProviderViewRead(bytes, mediaViewDev, uri.toString(), "mediastore")
    }
  }

  private fun scanForMediaUri(targetPath: String): Uri? {
    val scanLatch = CountDownLatch(1)
    val scannedUri = AtomicReference<Uri?>()
    MediaScannerConnection.scanFile(
        context,
        arrayOf(targetPath),
        arrayOf(mediaMimeType(targetPath)),
    ) { _, uri ->
      scannedUri.set(uri)
      scanLatch.countDown()
    }
    check(scanLatch.await(30, TimeUnit.SECONDS)) { "MediaProvider scan timed out" }
    return scannedUri.get()
  }

  private fun mediaMimeType(path: String): String =
      when {
        path.endsWith(".jpg", ignoreCase = true) || path.endsWith(".jpeg", ignoreCase = true) ->
            "image/jpeg"
        path.endsWith(".png", ignoreCase = true) -> "image/png"
        else -> "application/octet-stream"
      }

  private class MediaProviderViewRead(
      val bytes: ByteArray,
      val mediaViewDev: String,
      val uri: String,
      val provider: String,
  )

  private fun sha256Hex(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  fun write(args: TestCaseArgs): TestResult =
      TestCase.FILE_WRITE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_WRITE)
                ?: return@measure args.missingPathResult(TestCase.FILE_WRITE)
        val target = File(targetPath)
        if (!target.exists()) {
          api.createFile(targetPath)
        }
        val payload = args.payloadOr(TestFixtures.filePayload("write"))
        api.writeFile(targetPath).use {
          it.write(payload)
          it.flush()
        }
        if (args.expectedPayload != null) {
          val readBack = target.readBytes()
          if (!readBack.contentEquals(args.expectedPayload)) {
            return@measure TestCase.FILE_WRITE.fail(
                message = "read after write did not match expected_payload",
                metadata = pathMetadata(targetPath),
            )
          }
        }
        TestCase.FILE_WRITE.pass(
            message = "write succeeded",
            metadata = pathMetadata(targetPath) + mapOf("bytesWritten" to payload.size.toString()),
        )
      }

  fun overwrite(args: TestCaseArgs): TestResult =
      TestCase.FILE_OVERWRITE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_OVERWRITE)
                ?: return@measure args.missingPathResult(TestCase.FILE_OVERWRITE)
        val target = File(targetPath)
        if (!target.isFile) {
          return@measure TestCase.FILE_OVERWRITE.fail(
              message = "file does not exist before overwrite",
              metadata = pathMetadata(targetPath),
          )
        }
        val original = target.readBytes()
        val payload = args.payloadOr(TestFixtures.filePayload("overwrite"))
        if (payload.size > original.size) {
          return@measure TestCase.FILE_OVERWRITE.fail(
              message = "payload exceeds existing file size",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "originalSize" to original.size.toString(),
                          "payloadSize" to payload.size.toString(),
                      ),
          )
        }
        RandomAccessFile(target, "rw").use {
          it.seek(0)
          it.write(payload)
          it.fd.sync()
        }
        val readBack = target.readBytes()
        val expected = original.copyOf().also { payload.copyInto(it) }
        if (!readBack.contentEquals(expected)) {
          return@measure TestCase.FILE_OVERWRITE.fail(
              message = "read after overwrite did not preserve existing suffix",
              metadata = pathMetadata(targetPath),
          )
        }
        TestCase.FILE_OVERWRITE.pass(
            message = "in-place overwrite succeeded",
            metadata =
                pathMetadata(targetPath) +
                    mapOf(
                        "bytesWritten" to payload.size.toString(),
                        "fileSize" to readBack.size.toString(),
                    ),
        )
      }

  fun writeThenOverwrite(args: TestCaseArgs): TestResult =
      TestCase.FILE_WRITE_THEN_OVERWRITE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_WRITE_THEN_OVERWRITE)
                ?: return@measure args.missingPathResult(TestCase.FILE_WRITE_THEN_OVERWRITE)
        val seed =
            args.expectedPayload
                ?: return@measure TestCase.FILE_WRITE_THEN_OVERWRITE.fail(
                    message = "missing required parameter: ${TestCaseArgs.EXTRA_EXPECTED_PAYLOAD}",
                    metadata = pathMetadata(targetPath),
                )
        val payload = args.payloadOr(TestFixtures.filePayload("overwrite"))
        if (payload.size > seed.size) {
          return@measure TestCase.FILE_WRITE_THEN_OVERWRITE.fail(
              message = "payload exceeds seed size",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "seedSize" to seed.size.toString(),
                          "payloadSize" to payload.size.toString(),
                      ),
          )
        }
        val readBack =
            RandomAccessFile(File(targetPath), "rw").use { file ->
              file.write(seed)
              file.fd.sync()
              Thread.sleep(OVERWRITE_SETTLE_DELAY_MS)
              file.seek(0)
              file.write(payload)
              file.fd.sync()
              ByteArray(seed.size).also {
                file.seek(0)
                file.readFully(it)
              }
            }
        val expected = seed.copyOf().also { payload.copyInto(it) }
        if (!readBack.contentEquals(expected)) {
          return@measure TestCase.FILE_WRITE_THEN_OVERWRITE.fail(
              message = "read after overwrite did not preserve seed suffix",
              metadata = pathMetadata(targetPath),
          )
        }
        TestCase.FILE_WRITE_THEN_OVERWRITE.pass(
            message = "write and in-place overwrite succeeded",
            metadata =
                pathMetadata(targetPath) +
                    mapOf(
                        "bytesWritten" to payload.size.toString(),
                        "fileSize" to readBack.size.toString(),
                    ),
        )
      }

  fun mmapReadWrite(args: TestCaseArgs): TestResult =
      TestCase.FILE_MMAP_READWRITE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_MMAP_READWRITE)
                ?: return@measure args.missingPathResult(TestCase.FILE_MMAP_READWRITE)
        val requestedLength = args.length ?: DEFAULT_MMAP_LENGTH
        if (requestedLength < 2 || requestedLength > Int.MAX_VALUE) {
          return@measure TestCase.FILE_MMAP_READWRITE.fail(
              message = "invalid mmap length",
              metadata = pathMetadata(targetPath) + mapOf("length" to requestedLength.toString()),
          )
        }
        val target = File(targetPath)
        target.parentFile?.mkdirs()
        val headMarker = 0x5a.toByte()
        val boundaryMarker = 0x3c.toByte()
        val tailMarker = 0xa5.toByte()
        val checkReadAheadBoundary = requestedLength > MMAP_READAHEAD_BOUNDARY_OFFSET.toLong() + 1L
        try {
          // 第一次打开经 FUSE 创建或截断文件；关闭后重新打开，让下一次 mmap 缺页
          // 重新通过 FUSE_READ 填充页缓存。
          RandomAccessFile(target, "rw").use { file ->
            file.setLength(requestedLength)
            file.fd.sync()
          }
          RandomAccessFile(target, "rw").use { file ->
            val mapped = file.channel.map(FileChannel.MapMode.READ_WRITE, 0, requestedLength)
            // 首页缺页会启动 mmap readahead。若内核请求超过 daemon 读上限，256 KiB
            // 边界页已被该 readahead 锁定；立即访问它会等待短回应，并在 i_size 被
            // 缩小后确定性地触发 SIGBUS，不依赖固定 sleep。
            mapped.put(0, headMarker)
            if (checkReadAheadBoundary) {
              mapped.put(MMAP_READAHEAD_BOUNDARY_OFFSET, boundaryMarker)
            }
            mapped.put(mapped.limit() - 1, tailMarker)
            mapped.force()
          }
        } catch (e: Exception) {
          return@measure TestCase.FILE_MMAP_READWRITE.fail(
              message = "mmap read/write failed",
              metadata = pathMetadata(targetPath) + exceptionMetadata(e),
          )
        }
        val actualSize = target.length()
        val (actualHead, actualBoundary, actualTail) =
            RandomAccessFile(target, "r").use { file ->
              val head = file.read().toByte()
              val boundary =
                  if (checkReadAheadBoundary) {
                    file.seek(MMAP_READAHEAD_BOUNDARY_OFFSET.toLong())
                    file.read().toByte()
                  } else {
                    null
                  }
              file.seek(requestedLength - 1)
              val tail = file.read().toByte()
              Triple(head, boundary, tail)
            }
        val boundaryMatches = actualBoundary == null || actualBoundary == boundaryMarker
        if (
            actualSize != requestedLength ||
                actualHead != headMarker ||
                !boundaryMatches ||
                actualTail != tailMarker
        ) {
          val failureMetadata =
              pathMetadata(targetPath) +
                  mapOf(
                      "expectedSize" to requestedLength.toString(),
                      "actualSize" to actualSize.toString(),
                      "head" to actualHead.toString(),
                      "tail" to actualTail.toString(),
                  ) +
                  (actualBoundary?.let { mapOf("boundary" to it.toString()) } ?: emptyMap())
          return@measure TestCase.FILE_MMAP_READWRITE.fail(
              message = "mmap read/write did not preserve file size or markers",
              metadata = failureMetadata,
          )
        }
        val markerMetadata =
            linkedMapOf(
                "size" to actualSize.toString(),
                "head" to actualHead.toString(),
            )
        if (actualBoundary != null) {
          markerMetadata["boundary"] = actualBoundary.toString()
        }
        markerMetadata["tail"] = actualTail.toString()
        TestCase.FILE_MMAP_READWRITE.pass(
            message = "mmap read/write preserved size and markers",
            metadata = pathMetadata(targetPath) + markerMetadata,
        )
      }

  fun writeDenied(args: TestCaseArgs): TestResult =
      TestCase.FILE_WRITE_DENIED.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_WRITE_DENIED)
                ?: return@measure args.missingPathResult(TestCase.FILE_WRITE_DENIED)
        val target = File(targetPath)
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) {
          return@measure TestCase.FILE_WRITE_DENIED.fail(
              message = "parent directory does not exist before write",
              metadata = pathMetadata(targetPath),
          )
        }
        val payload = args.payloadOr(TestFixtures.filePayload("write-denied"))
        try {
          api.writeFile(targetPath).use {
            it.write(payload)
            it.flush()
          }
        } catch (e: Exception) {
          if (!isAccessDenied(e)) throw e
          return@measure TestCase.FILE_WRITE_DENIED.pass(
              message = "write denied as expected",
              metadata = pathMetadata(targetPath) + exceptionMetadata(e),
          )
        }
        TestCase.FILE_WRITE_DENIED.fail(
            message = "write unexpectedly succeeded",
            metadata = pathMetadata(targetPath),
        )
      }

  fun delete(args: TestCaseArgs): TestResult =
      TestCase.FILE_DELETE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_DELETE)
                ?: return@measure args.missingPathResult(TestCase.FILE_DELETE)
        val target = File(targetPath)
        if (!target.exists()) {
          return@measure TestCase.FILE_DELETE.fail(
              message = "path does not exist",
              metadata = pathMetadata(targetPath),
          )
        }
        val deleted = api.deleteFile(targetPath)
        if (!deleted || target.exists()) {
          return@measure TestCase.FILE_DELETE.fail(
              message = "deleteFile failed",
              metadata = pathMetadata(targetPath),
          )
        }
        TestCase.FILE_DELETE.pass(message = "delete succeeded", metadata = pathMetadata(targetPath))
      }

  fun deleteDenied(args: TestCaseArgs): TestResult =
      TestCase.FILE_DELETE_DENIED.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_DELETE_DENIED)
                ?: return@measure args.missingPathResult(TestCase.FILE_DELETE_DENIED)
        val target = File(targetPath)
        if (!target.exists()) {
          return@measure TestCase.FILE_DELETE_DENIED.fail(
              message = "path does not exist before delete",
              metadata = pathMetadata(targetPath),
          )
        }
        try {
          Os.remove(targetPath)
        } catch (e: Exception) {
          if (!isAccessDenied(e)) throw e
          return@measure TestCase.FILE_DELETE_DENIED.pass(
              message = "delete denied as expected",
              metadata = pathMetadata(targetPath) + exceptionMetadata(e),
          )
        }
        TestCase.FILE_DELETE_DENIED.fail(
            message = "delete unexpectedly succeeded",
            metadata = pathMetadata(targetPath),
        )
      }

  fun mkdir(args: TestCaseArgs): TestResult =
      TestCase.FILE_MKDIR.measure {
        val dirPath =
            args.requireFileDirOrPath(TestCase.FILE_MKDIR)
                ?: return@measure args.missingDirOrPathResult(TestCase.FILE_MKDIR)
        val dir = File(dirPath)
        val created = api.mkdir(dirPath)
        if (!created || !dir.isDirectory) {
          return@measure TestCase.FILE_MKDIR.fail(
              message = "mkdir failed",
              metadata = pathMetadata(dirPath),
          )
        }
        TestCase.FILE_MKDIR.pass(
            message = "directory created",
            metadata = pathMetadata(dirPath),
        )
      }

  fun mkdirDenied(args: TestCaseArgs): TestResult =
      TestCase.FILE_MKDIR_DENIED.measure {
        val dirPath =
            args.requireFileDirOrPath(TestCase.FILE_MKDIR_DENIED)
                ?: return@measure args.missingDirOrPathResult(TestCase.FILE_MKDIR_DENIED)
        val dir = File(dirPath)
        val parent = dir.parentFile
        if (parent != null && !parent.isDirectory) {
          return@measure TestCase.FILE_MKDIR_DENIED.fail(
              message = "parent directory does not exist before mkdir",
              metadata = pathMetadata(dirPath),
          )
        }
        if (dir.exists()) {
          return@measure TestCase.FILE_MKDIR_DENIED.fail(
              message = "directory already exists before mkdir",
              metadata = pathMetadata(dirPath),
          )
        }
        try {
          Os.mkdir(dirPath, OsConstants.S_IRWXU)
        } catch (e: Exception) {
          if (!isAccessDenied(e)) throw e
          return@measure TestCase.FILE_MKDIR_DENIED.pass(
              message = "mkdir denied as expected",
              metadata = pathMetadata(dirPath) + exceptionMetadata(e),
          )
        }
        TestCase.FILE_MKDIR_DENIED.fail(
            message = "mkdir unexpectedly succeeded",
            metadata = pathMetadata(dirPath),
        )
      }

  fun mutationLifecycle(args: TestCaseArgs): TestResult =
      TestCase.FILE_MUTATION_LIFECYCLE.measure {
        val root =
            args.requireFileDirOrPath(TestCase.FILE_MUTATION_LIFECYCLE)
                ?: return@measure args.missingDirOrPathResult(TestCase.FILE_MUTATION_LIFECYCLE)
        runFileMutationLifecycle(File(root), publicFuseView = args.publicFuseView)
        TestCase.FILE_MUTATION_LIFECYCLE.pass(
            message = "mutation lifecycle completed",
            metadata = pathMetadata(root),
        )
      }

  fun atomicSave(args: TestCaseArgs): TestResult =
      TestCase.FILE_ATOMIC_SAVE.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_ATOMIC_SAVE)
                ?: return@measure args.missingPathResult(TestCase.FILE_ATOMIC_SAVE)
        val target = File(targetPath)
        val temp = File(target.parentFile, ".${target.name}.tmp")
        val payload = args.payloadOr(TestFixtures.filePayload("atomic-save"))
        target.parentFile?.mkdirs()
        target.delete()
        temp.delete()

        RandomAccessFile(temp, "rw").use { file ->
          file.write(payload)
          file.fd.sync()
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        val readBack = target.readBytes()
        if (temp.exists() || !readBack.contentEquals(payload)) {
          return@measure TestCase.FILE_ATOMIC_SAVE.fail(
              message = "atomic save result mismatch",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "tempExists" to temp.exists().toString(),
                          "bytesRead" to readBack.size.toString(),
                      ),
          )
        }
        TestCase.FILE_ATOMIC_SAVE.pass(
            message = "atomic save succeeded",
            metadata = pathMetadata(targetPath) + mapOf("bytesWritten" to payload.size.toString()),
        )
      }

  // 由脚本在每次操作间通过系统视图预读、比较完整文件。每一次覆盖改变等长 XMP 字段，
  // 使同尺寸旧页也能检出。视频载荷沿用仓库实况样本中的完整 MP4。
  fun motionPublish(args: TestCaseArgs): TestResult =
      TestCase.FILE_MOTION_PUBLISH.measure {
        val destination = File(checkNotNull(args.filePath))
        val source = File(checkNotNull(args.targetFilePath))
        val operation = checkNotNull(args.fileName)
        val sample = context.assets.open("media-regression/motion.jpg").use { it.readBytes() }
        val marker = "MicroVideoPresentationTimestampUs=\"0\""
        val position = sample.toString(Charsets.ISO_8859_1).indexOf(marker)
        check(position >= 0)
        val digit = position + marker.length - 2
        val revision = operation.toIntOrNull()
        when (operation) {
          "seed" -> {
            destination.writeBytes("still".toByteArray())
            source.writeBytes(sample.copyOf(64))
          }
          "publish" -> {
            source.appendBytes(sample.copyOfRange(64, sample.size))
            Os.rename(source.path, destination.path)
            check(destination.readBytes().contentEquals(sample))
          }
          "recreate" -> {
            destination.inputStream().use { previous ->
              check(destination.delete()) { "旧文件删除失败" }
              destination.writeBytes(sample)
              check(previous.readBytes().contentEquals("still".toByteArray()))
            }
          }
          "truncate",
          "reset" -> destination.writeBytes("still".toByteArray())
          "append" -> destination.appendText("-video")
          else -> {
            require(revision != null && revision in 1..3)
            sample[digit] = ('0'.code + revision - 1).toByte()
            destination.inputStream().use { previous ->
              val next = destination.readBytes()
              check(next.contentEquals(sample))
              next[digit] = ('0'.code + revision).toByte()
              source.writeBytes(next)
              Os.rename(source.path, destination.path)
              check(previous.readBytes().contentEquals(sample))
              check(destination.readBytes().contentEquals(next))
            }
          }
        }
        TestCase.FILE_MOTION_PUBLISH.pass(
            "实况文件操作完成",
            mapOf(
                "operation" to operation,
                "viewDev" to Os.stat(destination.path).st_dev.toString(),
            ),
        )
      }

  fun rename(args: TestCaseArgs): TestResult =
      TestCase.FILE_RENAME.measure {
        val fromPath =
            args.requireFilePath(TestCase.FILE_RENAME)
                ?: return@measure args.missingPathResult(TestCase.FILE_RENAME)
        val toPath =
            args.requireTargetFilePath(TestCase.FILE_RENAME)
                ?: return@measure args.missingTargetPathResult(TestCase.FILE_RENAME)
        val source = File(fromPath)
        val target = File(toPath)
        if (!source.exists()) {
          return@measure TestCase.FILE_RENAME.fail(
              message = "source does not exist",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        target.parentFile?.mkdirs()
        // 覆盖必须由一次改名完成，预删会掩盖旧节点未失效，还可能误删非空目录。
        val renamed =
            if (args.expectedPayload == null) {
              api.renameFile(fromPath, toPath)
            } else {
              // 只读预期长度加一字节，既能查截断和多余尾部，也不会把任意目标读入内存。
              target.inputStream().use { previous ->
                val expected = args.expectedPayload
                check(previous.channel.size() == expected.size.toLong()) { "覆盖前长度不符" }
                val result = api.renameFile(fromPath, toPath)
                val bytes = ByteArray(expected.size)
                java.io.DataInputStream(previous).readFully(bytes)
                check(bytes.contentEquals(expected) && previous.read() == -1) { "旧句柄内容漂移" }
                result
              }
            }
        if (!renamed || source.exists() || !target.exists()) {
          return@measure TestCase.FILE_RENAME.fail(
              message = "rename failed",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        val details = renameMetadata(fromPath, toPath)
        TestCase.FILE_RENAME.pass(
            message = "rename succeeded",
            metadata =
                if (args.expectedPayload == null) details
                else
                    details +
                        mapOf(
                            "oldFdVerified" to "true",
                            "viewDev" to Os.stat(toPath).st_dev.toString(),
                        ),
        )
      }

  fun renameDenied(args: TestCaseArgs): TestResult =
      TestCase.FILE_RENAME_DENIED.measure {
        val fromPath =
            args.requireFilePath(TestCase.FILE_RENAME_DENIED)
                ?: return@measure args.missingPathResult(TestCase.FILE_RENAME_DENIED)
        val toPath =
            args.requireTargetFilePath(TestCase.FILE_RENAME_DENIED)
                ?: return@measure args.missingTargetPathResult(TestCase.FILE_RENAME_DENIED)
        val source = File(fromPath)
        val target = File(toPath)
        if (!source.exists()) {
          return@measure TestCase.FILE_RENAME_DENIED.fail(
              message = "source does not exist before rename",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        val targetParent = target.parentFile
        if (targetParent != null && !targetParent.isDirectory) {
          return@measure TestCase.FILE_RENAME_DENIED.fail(
              message = "target parent directory does not exist before rename",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        if (target.exists()) {
          return@measure TestCase.FILE_RENAME_DENIED.fail(
              message = "target already exists before rename",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        try {
          Os.rename(fromPath, toPath)
        } catch (e: Exception) {
          if (!isAccessDenied(e)) throw e
          return@measure TestCase.FILE_RENAME_DENIED.pass(
              message = "rename denied as expected",
              metadata = renameMetadata(fromPath, toPath) + exceptionMetadata(e),
          )
        }
        TestCase.FILE_RENAME_DENIED.fail(
            message = "rename unexpectedly succeeded",
            metadata = renameMetadata(fromPath, toPath),
        )
      }

  fun stat(args: TestCaseArgs): TestResult =
      TestCase.FILE_STAT.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_STAT)
                ?: return@measure args.missingPathResult(TestCase.FILE_STAT)
        val stat = api.statFile(targetPath)
        TestCase.FILE_STAT.pass(
            message = "stat succeeded",
            metadata = pathMetadata(targetPath) + statMetadata(stat),
        )
      }

  fun access(args: TestCaseArgs): TestResult =
      TestCase.FILE_ACCESS.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_ACCESS)
                ?: return@measure args.missingPathResult(TestCase.FILE_ACCESS)
        val mode = args.mode ?: OsConstants.F_OK
        val accessible = api.accessFile(targetPath, mode)
        if (!accessible) {
          return@measure TestCase.FILE_ACCESS.fail(
              message = "access returned false",
              metadata = pathMetadata(targetPath) + mapOf("mode" to mode.toString()),
          )
        }
        TestCase.FILE_ACCESS.pass(
            message = "access succeeded",
            metadata = pathMetadata(targetPath) + mapOf("mode" to mode.toString()),
        )
      }

  fun readlink(args: TestCaseArgs): TestResult =
      TestCase.FILE_READLINK.measure {
        val targetPath =
            args.requireFilePath(TestCase.FILE_READLINK)
                ?: return@measure args.missingPathResult(TestCase.FILE_READLINK)
        val actual = api.readLink(targetPath)
        val expected = args.expectedPath ?: args.expectedPayload?.toString(Charsets.UTF_8)
        if (expected != null && actual != expected) {
          return@measure TestCase.FILE_READLINK.fail(
              message = "readlink target mismatch",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "expectedPath" to expected,
                          "actualPath" to actual,
                      ),
          )
        }
        TestCase.FILE_READLINK.pass(
            message = "readlink succeeded",
            metadata = pathMetadata(targetPath) + mapOf("target" to actual),
        )
      }

  fun truncate(args: TestCaseArgs): TestResult =
      truncateCommon(TestCase.FILE_TRUNCATE, args, useFd = false, expectDenied = false)

  fun truncateDenied(args: TestCaseArgs): TestResult =
      truncateCommon(TestCase.FILE_TRUNCATE_DENIED, args, useFd = false, expectDenied = true)

  fun ftruncate(args: TestCaseArgs): TestResult =
      truncateCommon(TestCase.FILE_FTRUNCATE, args, useFd = true, expectDenied = false)

  fun ftruncateDenied(args: TestCaseArgs): TestResult =
      truncateCommon(TestCase.FILE_FTRUNCATE_DENIED, args, useFd = true, expectDenied = true)

  fun chmod(args: TestCaseArgs): TestResult =
      chmodCommon(TestCase.FILE_CHMOD, args, useFd = false, expectDenied = false)

  fun chmodDenied(args: TestCaseArgs): TestResult =
      chmodCommon(TestCase.FILE_CHMOD_DENIED, args, useFd = false, expectDenied = true)

  fun fchmod(args: TestCaseArgs): TestResult =
      chmodCommon(TestCase.FILE_FCHMOD, args, useFd = true, expectDenied = false)

  fun fchmodDenied(args: TestCaseArgs): TestResult =
      chmodCommon(TestCase.FILE_FCHMOD_DENIED, args, useFd = true, expectDenied = true)

  fun link(args: TestCaseArgs): TestResult =
      linkCommon(TestCase.FILE_LINK, args, symbolic = false, expectDenied = false)

  fun linkDenied(args: TestCaseArgs): TestResult =
      linkCommon(TestCase.FILE_LINK_DENIED, args, symbolic = false, expectDenied = true)

  fun symlink(args: TestCaseArgs): TestResult =
      linkCommon(TestCase.FILE_SYMLINK, args, symbolic = true, expectDenied = false)

  fun symlinkDenied(args: TestCaseArgs): TestResult =
      linkCommon(TestCase.FILE_SYMLINK_DENIED, args, symbolic = true, expectDenied = true)

  fun prepareBootstrapDir(caseId: String): File {
    val dir = File(defaultRoot, caseId)
    if (dir.exists()) dir.deleteRecursively()
    dir.mkdirs()
    return dir
  }

  /**
   * 通过 DownloadManager 入队下载，由下载提供器在自己的进程内创建目标文件。
   *
   * 测试 APP 负责准备目标父目录并轮询下载状态；文件落点由场景脚本断言。
   */
  fun downloadManagerEnqueue(args: TestCaseArgs): TestResult =
      TestCase.DOWNLOADMANAGER_ENQUEUE.measure {
        val destinationPath = args.filePath
        if (destinationPath.isNullOrBlank()) {
          return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
              message = "missing required parameter: ${TestCaseArgs.EXTRA_FILE_PATH}",
          )
        }
        // 空白 url 一律回退内置默认取数源：场景脚本在真机形态下不传 url，
        // am instrument 的空串 extra 不等于缺省。
        val url = args.url?.takeIf { it.isNotBlank() } ?: defaultDownloadUrl
        val timeoutMs = 60_000L
        val destination = File(destinationPath)
        val parent = destination.parentFile
        if (parent == null) {
          return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
              message = "destination has no parent directory",
              metadata = pathMetadata(destinationPath),
          )
        }
        if (!parent.isDirectory && !parent.mkdirs()) {
          return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
              message = "failed to prepare destination parent directory",
              metadata = pathMetadata(parent.absolutePath),
          )
        }
        if (destination.exists() && !destination.delete()) {
          return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
              message = "stale destination file cannot be removed",
              metadata = pathMetadata(destinationPath),
          )
        }
        val downloadManager =
            context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
                    message = "DownloadManager unavailable",
                    metadata = pathMetadata(destinationPath),
                )
        val downloadId =
            try {
              downloadManager.enqueue(
                  DownloadManager.Request(Uri.parse(url))
                      .setTitle(destination.name)
                      .setDestinationUri(Uri.fromFile(destination)),
              )
            } catch (e: Exception) {
              return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
                  message = "enqueue rejected: ${e.message}",
                  metadata = pathMetadata(destinationPath) + exceptionMetadata(e),
              )
            }
        val query = DownloadManager.Query().setFilterById(downloadId)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var status = -1
        var reason = -1
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
          downloadManager.query(query).use { cursor ->
            if (cursor.moveToFirst()) {
              status =
                  cursor.getInt(
                      cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS),
                  )
              reason =
                  cursor.getInt(
                      cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON),
                  )
            }
          }
          // 等待网络（reason=1）不视为终态：CI 模拟器网络就绪可能晚于入队，
          // DownloadManager 会在网络可用后自动恢复下载，继续轮询到截止时间。
          val waitingForNetwork =
              status == DownloadManager.STATUS_PAUSED &&
                  reason == DownloadManager.PAUSED_WAITING_FOR_NETWORK
          if (
              (status == DownloadManager.STATUS_SUCCESSFUL ||
                  status == DownloadManager.STATUS_FAILED) ||
                  (status == DownloadManager.STATUS_PAUSED && !waitingForNetwork)
          ) {
            break
          }
          SystemClock.sleep(500)
        }
        val metadata =
            pathMetadata(destinationPath) +
                mapOf(
                    "downloadId" to downloadId.toString(),
                    "status" to status.toString(),
                    "reason" to reason.toString(),
                    "destinationExists" to destination.exists().toString(),
                )
        // require_destination_visible=false 供映射形态使用：落点在映射目标，
        // 请求路径的应用视图不可见属预期；落点正确性由场景脚本断言。
        val destinationVisibleRequirement = args.requireDestinationVisible
        if (
            status != DownloadManager.STATUS_SUCCESSFUL ||
                (destinationVisibleRequirement && !destination.exists())
        ) {
          return@measure TestCase.DOWNLOADMANAGER_ENQUEUE.fail(
              message = "download did not produce destination file",
              metadata = metadata,
          )
        }
        TestCase.DOWNLOADMANAGER_ENQUEUE.pass(
            message = "download completed and destination file created",
            metadata = metadata,
        )
      }

  private fun pathMetadata(path: String): Map<String, String> = mapOf("path" to path)

  private fun renameMetadata(
      fromPath: String,
      toPath: String,
  ): Map<String, String> = mapOf("from" to fromPath, "to" to toPath)

  private fun statMetadata(stat: me.fakerqu.mediafileapi.FileStatInfo): Map<String, String> =
      mapOf(
          "size" to stat.size.toString(),
          "mode" to stat.mode.toString(),
          "uid" to stat.uid.toString(),
          "gid" to stat.gid.toString(),
          "modifiedSeconds" to stat.modifiedSeconds.toString(),
      )

  private fun truncateCommon(
      testCase: TestCase,
      args: TestCaseArgs,
      useFd: Boolean,
      expectDenied: Boolean,
  ): TestResult =
      testCase.measure {
        val targetPath =
            args.requireFilePath(testCase) ?: return@measure args.missingPathResult(testCase)
        val target = File(targetPath)
        if (!target.isFile) {
          return@measure testCase.fail(
              message = "file does not exist before truncate",
              metadata = pathMetadata(targetPath),
          )
        }
        val originalSize = target.length()
        val length = args.length ?: DEFAULT_TRUNCATE_LENGTH
        try {
          if (useFd) {
            api.ftruncateFile(targetPath, length)
          } else {
            api.truncateFile(targetPath, length)
          }
        } catch (e: Exception) {
          return@measure if (expectDenied && isAccessDenied(e)) {
            testCase.pass(
                message = "truncate denied as expected",
                metadata = pathMetadata(targetPath) + exceptionMetadata(e),
            )
          } else {
            testCase.fail(
                message = "truncate failed",
                metadata = pathMetadata(targetPath) + exceptionMetadata(e),
            )
          }
        }

        val actualSize = target.length()
        if (expectDenied) {
          return@measure testCase.fail(
              message = "truncate unexpectedly succeeded",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "originalSize" to originalSize.toString(),
                          "actualSize" to actualSize.toString(),
                      ),
          )
        }
        if (actualSize != length) {
          return@measure testCase.fail(
              message = "truncate length mismatch",
              metadata =
                  pathMetadata(targetPath) +
                      mapOf(
                          "expectedSize" to length.toString(),
                          "actualSize" to actualSize.toString(),
                      ),
          )
        }
        testCase.pass(
            message = "truncate succeeded",
            metadata = pathMetadata(targetPath) + mapOf("size" to actualSize.toString()),
        )
      }

  private fun chmodCommon(
      testCase: TestCase,
      args: TestCaseArgs,
      useFd: Boolean,
      expectDenied: Boolean,
  ): TestResult =
      testCase.measure {
        val targetPath =
            args.requireFilePath(testCase) ?: return@measure args.missingPathResult(testCase)
        if (!File(targetPath).exists()) {
          return@measure testCase.fail(
              message = "path does not exist before chmod",
              metadata = pathMetadata(targetPath),
          )
        }
        val mode = args.mode ?: DEFAULT_CHMOD_MODE
        try {
          if (useFd) {
            api.fchmodFile(targetPath, mode)
          } else {
            api.chmodFile(targetPath, mode)
          }
        } catch (e: Exception) {
          return@measure if (expectDenied && isAccessDenied(e)) {
            testCase.pass(
                message = "chmod denied as expected",
                metadata = pathMetadata(targetPath) + exceptionMetadata(e),
            )
          } else {
            testCase.fail(
                message = "chmod failed",
                metadata = pathMetadata(targetPath) + exceptionMetadata(e),
            )
          }
        }
        if (expectDenied) {
          return@measure testCase.fail(
              message = "chmod unexpectedly succeeded",
              metadata = pathMetadata(targetPath) + mapOf("mode" to mode.toString()),
          )
        }
        testCase.pass(
            message = "chmod succeeded",
            metadata = pathMetadata(targetPath) + mapOf("mode" to mode.toString()),
        )
      }

  private fun linkCommon(
      testCase: TestCase,
      args: TestCaseArgs,
      symbolic: Boolean,
      expectDenied: Boolean,
  ): TestResult =
      testCase.measure {
        val fromPath =
            args.requireFilePath(testCase) ?: return@measure args.missingPathResult(testCase)
        val toPath =
            args.requireTargetFilePath(testCase)
                ?: return@measure args.missingTargetPathResult(testCase)
        val target = File(toPath)
        target.parentFile?.mkdirs()
        if (target.exists()) {
          return@measure testCase.fail(
              message = "target already exists before link",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        try {
          if (symbolic) {
            api.symlinkFile(fromPath, toPath)
          } else {
            api.linkFile(fromPath, toPath)
          }
        } catch (e: Exception) {
          return@measure if (expectDenied && isAccessDenied(e)) {
            testCase.pass(
                message = "link denied as expected",
                metadata = renameMetadata(fromPath, toPath) + exceptionMetadata(e),
            )
          } else {
            testCase.fail(
                message = "link failed",
                metadata = renameMetadata(fromPath, toPath) + exceptionMetadata(e),
            )
          }
        }
        if (expectDenied) {
          return@measure testCase.fail(
              message = "link unexpectedly succeeded",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        val created =
            if (symbolic) {
              runCatching { api.readLink(toPath) == fromPath }.getOrDefault(false)
            } else {
              target.exists()
            }
        if (!created) {
          return@measure testCase.fail(
              message = "link target missing after operation",
              metadata = renameMetadata(fromPath, toPath),
          )
        }
        testCase.pass(
            message = "link succeeded",
            metadata = renameMetadata(fromPath, toPath),
        )
      }

  private fun exceptionMetadata(e: Exception): Map<String, String> =
      mapOf("exception" to e.javaClass.simpleName, "error" to (e.message ?: ""))

  private fun File.existsEventually(): Boolean {
    repeat(EXISTS_RETRY_COUNT) { index ->
      if (exists()) return true
      if (index < EXISTS_RETRY_COUNT - 1) {
        Thread.sleep(EXISTS_RETRY_DELAY_MS)
      }
    }
    return exists()
  }

  companion object {
    private const val MAX_LISTED_ENTRIES = 40
    private const val EXISTS_RETRY_COUNT = 10
    private const val EXISTS_RETRY_DELAY_MS = 100L
    private const val OVERWRITE_SETTLE_DELAY_MS = 1800L
    private const val DEFAULT_TRUNCATE_LENGTH = 4L
    private const val DEFAULT_MMAP_LENGTH = 1024L * 1024L
    private const val MMAP_READAHEAD_BOUNDARY_OFFSET = 256 * 1024
    private const val DEFAULT_CHMOD_MODE = 384
  }
}

private fun TestCaseArgs.requireFilePath(testCase: TestCase): String? = filePath

private fun TestCaseArgs.requireTargetFilePath(testCase: TestCase): String? = targetFilePath

private fun TestCaseArgs.requireFileDirOrPath(testCase: TestCase): String? = fileDir ?: filePath

private fun TestCaseArgs.missingPathResult(testCase: TestCase): TestResult =
    testCase.fail(
        message = "missing required parameter: ${TestCaseArgs.EXTRA_FILE_PATH}",
        metadata = mapOf("hint" to "pass absolute path via --es ${TestCaseArgs.EXTRA_FILE_PATH}"),
    )

private fun TestCaseArgs.missingTargetPathResult(testCase: TestCase): TestResult =
    testCase.fail(
        message = "missing required parameter: ${TestCaseArgs.EXTRA_TARGET_FILE_PATH}",
        metadata =
            mapOf("hint" to "pass target path via --es ${TestCaseArgs.EXTRA_TARGET_FILE_PATH}"),
    )

private fun TestCaseArgs.missingDirOrPathResult(testCase: TestCase): TestResult =
    testCase.fail(
        message =
            "missing required parameter: ${TestCaseArgs.EXTRA_FILE_DIR} or ${TestCaseArgs.EXTRA_FILE_PATH}",
        metadata = mapOf("hint" to "pass directory path via --es ${TestCaseArgs.EXTRA_FILE_DIR}"),
    )
