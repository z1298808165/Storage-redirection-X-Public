package me.fakerqu.test.storageredirect.test

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import me.fakerqu.mediafileapi.AndroidMediaStoreApi
import me.fakerqu.mediafileapi.MediaStoreApi

class MediaStoreTestCases(
    private val context: Context,
) {
  private val api = AndroidMediaStoreApi(context)
  private val volume = MediaStoreApi.VolumeType.EXTERNAL

  fun queryImage(): TestResult =
      query(TestCase.MEDIASTORE_QUERY_IMAGE, MediaStoreApi.MediaType.IMAGE)

  fun queryVideo(): TestResult =
      query(TestCase.MEDIASTORE_QUERY_VIDEO, MediaStoreApi.MediaType.VIDEO)

  fun queryAudio(): TestResult =
      query(TestCase.MEDIASTORE_QUERY_AUDIO, MediaStoreApi.MediaType.AUDIO)

  fun queryFile(): TestResult = query(TestCase.MEDIASTORE_QUERY_FILE, MediaStoreApi.MediaType.FILE)

  fun queryDownload(): TestResult =
      query(TestCase.MEDIASTORE_QUERY_DOWNLOAD, MediaStoreApi.MediaType.DOWNLOAD)

  fun queryReadOnlyImage(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_READ_ONLY_IMAGE, MediaStoreApi.MediaType.IMAGE, args)

  fun queryImagePath(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_PATH_IMAGE, MediaStoreApi.MediaType.IMAGE, args)

  fun queryVideoPath(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_PATH_VIDEO, MediaStoreApi.MediaType.VIDEO, args)

  fun queryAudioPath(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_PATH_AUDIO, MediaStoreApi.MediaType.AUDIO, args)

  fun queryFilePath(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_PATH_FILE, MediaStoreApi.MediaType.FILE, args)

  fun queryDownloadPath(args: TestCaseArgs): TestResult =
      queryPath(TestCase.MEDIASTORE_QUERY_PATH_DOWNLOAD, MediaStoreApi.MediaType.DOWNLOAD, args)

  fun createImage(args: TestCaseArgs): TestResult =
      create(TestCase.MEDIASTORE_CREATE_IMAGE, MediaStoreApi.MediaType.IMAGE, args)

  fun createImageRelativeData(args: TestCaseArgs): TestResult =
      createRelativeData(
          TestCase.MEDIASTORE_CREATE_IMAGE_RELATIVE_DATA,
          MediaStoreApi.MediaType.IMAGE,
          args,
      )

  fun createImageDenied(args: TestCaseArgs): TestResult =
      createDenied(TestCase.MEDIASTORE_CREATE_IMAGE_DENIED, MediaStoreApi.MediaType.IMAGE, args)

  fun createVideo(args: TestCaseArgs): TestResult =
      create(TestCase.MEDIASTORE_CREATE_VIDEO, MediaStoreApi.MediaType.VIDEO, args)

  fun createVideoDenied(args: TestCaseArgs): TestResult =
      createDenied(TestCase.MEDIASTORE_CREATE_VIDEO_DENIED, MediaStoreApi.MediaType.VIDEO, args)

  fun createAudio(args: TestCaseArgs): TestResult =
      create(TestCase.MEDIASTORE_CREATE_AUDIO, MediaStoreApi.MediaType.AUDIO, args)

  fun createAudioDenied(args: TestCaseArgs): TestResult =
      createDenied(TestCase.MEDIASTORE_CREATE_AUDIO_DENIED, MediaStoreApi.MediaType.AUDIO, args)

  fun createFile(args: TestCaseArgs): TestResult =
      create(TestCase.MEDIASTORE_CREATE_FILE, MediaStoreApi.MediaType.FILE, args)

  fun createFileDenied(args: TestCaseArgs): TestResult =
      createDenied(TestCase.MEDIASTORE_CREATE_FILE_DENIED, MediaStoreApi.MediaType.FILE, args)

  fun createDownload(args: TestCaseArgs): TestResult =
      create(TestCase.MEDIASTORE_CREATE_DOWNLOAD, MediaStoreApi.MediaType.DOWNLOAD, args)

  fun createThenFileOverwrite(args: TestCaseArgs): TestResult =
      TestCase.MEDIASTORE_CREATE_THEN_FILE_OVERWRITE.measure {
        val testCase = TestCase.MEDIASTORE_CREATE_THEN_FILE_OVERWRITE
        val aliasPath =
            args.filePath ?: return@measure testCase.fail("missing required parameter: file_path")
        val seed = args.expectedPayload ?: return@measure testCase.fail("missing expected_payload")
        val payload = args.payloadOr(TestFixtures.filePayload("overwrite"))
        if (payload.size > seed.size) {
          return@measure testCase.fail("payload exceeds seed size")
        }
        val values =
            ContentValues().apply {
              put(MediaStore.MediaColumns.DISPLAY_NAME, File(aliasPath).name)
              put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
              put(MediaStore.MediaColumns.DATA, aliasPath)
              put(MediaStore.MediaColumns.IS_PENDING, 1)
              put(
                  MediaStore.Files.FileColumns.MEDIA_TYPE,
                  MediaStore.Files.FileColumns.MEDIA_TYPE_NONE,
              )
            }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val storedPath = args.targetFilePath ?: aliasPath
        try {
          context.contentResolver.delete(
              collection,
              "${MediaStore.MediaColumns.DATA}=? OR ${MediaStore.MediaColumns.DATA}=?",
              arrayOf(aliasPath, storedPath),
          )
        } catch (_: Exception) {}
        val uri =
            try {
              context.contentResolver.insert(collection, values)
            } catch (_: Exception) {
              null
            } ?: return@measure testCase.fail("MediaStore create returned null")
        val created =
            try {
              context.contentResolver.openOutputStream(uri, "w")?.use {
                it.write(seed)
                it.flush()
                true
              } ?: false
            } catch (_: Exception) {
              false
            }
        if (!created) return@measure testCase.fail("MediaStore initial write failed")
        context.contentResolver.update(
            uri,
            ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
            null,
            null,
        )
        // 再从映射的公共别名写入一次，覆盖 MediaProvider FUSE 层对写权限的校验。
        // 声明提前到 readBack 之前，因为下面的失败取证分支也要用它来定位映射侧目录。
        val publicAliasPath = "/storage/emulated/0/Download/QQ/${File(aliasPath).name}"
        // 打开失败时先记下异常，取证放在 try 之外做：
        // return@measure 出现在表达式内部会让整段 try 的类型推断坏掉，
        // 也无法顺带把「打开失败」与「内容不匹配」两种失败区分开。
        var aliasOpenError: Exception? = null
        val readBack: ByteArray? =
            try {
              RandomAccessFile(File(aliasPath), "rw").use { file ->
                file.seek(0)
                file.write(payload)
                file.fd.sync()
                ByteArray(seed.size).also {
                  file.seek(0)
                  file.readFully(it)
                }
              }
            } catch (error: Exception) {
              aliasOpenError = error
              null
            }
        // 无论成败都一并取回这几层目录在应用视角的实际内容。
        //
        // 失败侧用它区分「映射没生效」与「请求路径被中间目录挡住走不通」：路径行走要先穿过
        // Android/data/<pkg> 那一层，若它在应用视图里被重定向到沙箱而沙箱内缺 Tencent，
        // 整条路径就解析不出来，此时只看 QQfile_recv 一层会误判成「映射没生效」。
        //
        // 通过侧的同名字段是唯一的对照基准——没有它就无法判断某个目录是「本来就不存在」
        // 还是「只在失败平台上不存在」，而这正是本轮要回答的问题。因此在 open 尝试之后、
        // 两侧分支之前统一取一次，保证失败与成功的取值时点一致。
        val aliasDirs =
            mapOf(
                "aliasDir" to describeDirectory(File(aliasPath).parentFile),
                "aliasParentDir" to describeDirectory(File(aliasPath).parentFile?.parentFile),
                "aliasGrandDir" to
                    describeDirectory(File(aliasPath).parentFile?.parentFile?.parentFile),
                "mappedDir" to describeDirectory(File(publicAliasPath).parentFile),
            )
        if (readBack == null) {
          return@measure testCase.fail(
              "alias open failed",
              mapOf(
                  "path" to aliasPath,
                  "mappedPath" to publicAliasPath,
                  "uri" to uri.toString(),
                  "error" to (aliasOpenError?.toString() ?: "unknown"),
              ) + aliasDirs,
          )
        }
        val publicReadBack =
            RandomAccessFile(File(publicAliasPath), "rw").use { file ->
              file.seek(0)
              file.write(payload)
              file.fd.sync()
              ByteArray(seed.size).also {
                file.seek(0)
                file.readFully(it)
              }
            }
        val expected = seed.copyOf().also { payload.copyInto(it) }
        if (!readBack.contentEquals(expected) || !publicReadBack.contentEquals(expected)) {
          return@measure testCase.fail("alias readback mismatch", mapOf("uri" to uri.toString()))
        }
        testCase.pass(
            "MediaStore create followed by alias overwrite succeeded",
            mapOf(
                "uri" to uri.toString(),
                "path" to aliasPath,
                "bytesWritten" to payload.size.toString(),
            ) + aliasDirs,
        )
      }

  /**
   * 以被测应用自身身份描述目录内容，用于失败取证。
   *
   * 只看名字与长度是不够的：映射场景下同名文件可能来自不同层，因此额外带上可读性与 lastModified， 便于区分「目录根本没内容」与「有内容但当前进程读不到」。
   *
   * 单条 listFiles 可能因权限抛异常，所以整体包在 try 里，失败就退化成错误文本， 不能让取证本身把失败原因盖掉。
   */
  private fun describeDirectory(dir: File?): String {
    if (dir == null) return "null"
    return try {
      val entries = dir.listFiles()
      if (entries == null) {
        "listFiles=null exists=${dir.exists()} canRead=${dir.canRead()}"
      } else {
        buildString {
          append("exists=${dir.exists()} canRead=${dir.canRead()} count=${entries.size} [")
          entries
              .sortedBy { it.name }
              .joinTo(this, ", ") { entry ->
                "${entry.name}(len=${entry.length()},readable=${entry.canRead()},mtime=${entry.lastModified()})"
              }
          append("]")
        }
      }
    } catch (error: Exception) {
      "error=$error"
    }
  }

  fun createDownloadDenied(args: TestCaseArgs): TestResult =
      createDenied(
          TestCase.MEDIASTORE_CREATE_DOWNLOAD_DENIED,
          MediaStoreApi.MediaType.DOWNLOAD,
          args,
      )

  fun readImage(args: TestCaseArgs): TestResult =
      read(TestCase.MEDIASTORE_READ_IMAGE, MediaStoreApi.MediaType.IMAGE, args)

  fun readVideo(args: TestCaseArgs): TestResult =
      read(TestCase.MEDIASTORE_READ_VIDEO, MediaStoreApi.MediaType.VIDEO, args)

  fun readAudio(args: TestCaseArgs): TestResult =
      read(TestCase.MEDIASTORE_READ_AUDIO, MediaStoreApi.MediaType.AUDIO, args)

  fun readFile(args: TestCaseArgs): TestResult =
      read(TestCase.MEDIASTORE_READ_FILE, MediaStoreApi.MediaType.FILE, args)

  fun readDownload(args: TestCaseArgs): TestResult =
      read(TestCase.MEDIASTORE_READ_DOWNLOAD, MediaStoreApi.MediaType.DOWNLOAD, args)

  fun writeImage(args: TestCaseArgs): TestResult =
      write(TestCase.MEDIASTORE_WRITE_IMAGE, MediaStoreApi.MediaType.IMAGE, args)

  fun writeVideo(args: TestCaseArgs): TestResult =
      write(TestCase.MEDIASTORE_WRITE_VIDEO, MediaStoreApi.MediaType.VIDEO, args)

  fun writeAudio(args: TestCaseArgs): TestResult =
      write(TestCase.MEDIASTORE_WRITE_AUDIO, MediaStoreApi.MediaType.AUDIO, args)

  fun writeFile(args: TestCaseArgs): TestResult =
      write(TestCase.MEDIASTORE_WRITE_FILE, MediaStoreApi.MediaType.FILE, args)

  fun writeDownload(args: TestCaseArgs): TestResult =
      write(TestCase.MEDIASTORE_WRITE_DOWNLOAD, MediaStoreApi.MediaType.DOWNLOAD, args)

  fun deleteImage(args: TestCaseArgs): TestResult = delete(TestCase.MEDIASTORE_DELETE_IMAGE, args)

  fun deleteVideo(args: TestCaseArgs): TestResult = delete(TestCase.MEDIASTORE_DELETE_VIDEO, args)

  fun deleteAudio(args: TestCaseArgs): TestResult = delete(TestCase.MEDIASTORE_DELETE_AUDIO, args)

  fun deleteFile(args: TestCaseArgs): TestResult = delete(TestCase.MEDIASTORE_DELETE_FILE, args)

  fun deleteDownload(args: TestCaseArgs): TestResult =
      delete(TestCase.MEDIASTORE_DELETE_DOWNLOAD, args)

  fun thumbnailImage(args: TestCaseArgs): TestResult =
      thumbnail(TestCase.MEDIASTORE_THUMBNAIL_IMAGE, args)

  fun thumbnailVideo(args: TestCaseArgs): TestResult =
      thumbnail(TestCase.MEDIASTORE_THUMBNAIL_VIDEO, args)

  fun readThumbnailImage(args: TestCaseArgs): TestResult =
      readThumbnailImage(TestCase.MEDIASTORE_READ_THUMBNAIL_IMAGE, args)

  fun openTypedAssetFileCollection(args: TestCaseArgs = TestCaseArgs()): TestResult =
      TestCase.MEDIASTORE_OPEN_TYPED_COLLECTION.measure {
        val testCase = TestCase.MEDIASTORE_OPEN_TYPED_COLLECTION
        val collectionUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val source =
            ParcelFileDescriptor.open(
                File(args.filePath ?: context.applicationInfo.sourceDir),
                ParcelFileDescriptor.MODE_READ_ONLY,
            )
        val options = Bundle().apply { putParcelable("file_descriptor", source) }
        var providerMessage: String? = null
        try {
          try {
            context.contentResolver
                .openTypedAssetFileDescriptor(collectionUri, "*/*", options, null)
                ?.use {}
          } catch (e: FileNotFoundException) {
            providerMessage = e.message.orEmpty()
          }
          val outcome =
              providerMessage?.let { "collection URI delegated to provider ($it)" }
                  ?: "collection URI open delegated without remapping"
          testCase.pass(
              message = "$outcome caller_uid=${Process.myUid()} caller_pid=${Process.myPid()}"
          )
        } finally {
          source.close()
        }
      }

  // 平台仅允许 JPEG、PNG、WebP 写回 EXIF。其他格式仍需保证发布和原图读取无损。
  fun saveExif(): TestResult =
      TestCase.MEDIASTORE_SAVE_EXIF.measure {
        val samples =
            listOf(
                "still.jpg",
                "still.png",
                "lossy.webp",
                "lossless.webp",
                "animated.webp",
                "motion.jpg",
                "animated.gif",
                "still.heic",
                "still.avif",
            )
        val failures = mutableListOf<String>()
        for (sample in samples) {
          try {
            verifyPublishedImage(sample)
          } catch (e: Exception) {
            failures.add("$sample=${e.message ?: e.javaClass.simpleName}")
          }
        }
        check(failures.isEmpty()) { failures.joinToString() }
        TestCase.MEDIASTORE_SAVE_EXIF.pass(
            "图片发布及原图回读通过",
            mapOf("verified" to samples.joinToString("/"), "pid" to Process.myPid().toString()),
        )
      }

  private fun verifyPublishedImage(sample: String) {
    val resolver = context.contentResolver
    val input = context.assets.open("media-regression/$sample").use { it.readBytes() }
    val extension = sample.substringAfterLast('.')
    val writeExif = extension in setOf("jpg", "png", "webp")
    val name = "SrtExif-${System.nanoTime()}-$sample"
    val values =
        ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, name)
          put(
              MediaStore.MediaColumns.MIME_TYPE,
              if (extension == "jpg") "image/jpeg" else "image/$extension",
          )
          put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/")
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
    try {
      checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(input) }
      if (writeExif) {
        checkNotNull(resolver.openFileDescriptor(uri, "rw")).use { fd ->
          val exif = ExifInterface(fd.fileDescriptor)
          exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, name)
          exif.saveAttributes()
        }
      }
      val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
      check(resolver.update(uri, publish, null, null) == 1) { "图片发布失败" }
      val bytes = checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
      if (writeExif) {
        val exif = ExifInterface(bytes.inputStream())
        check(exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION) == name) { "EXIF 回读不符" }
      } else {
        check(input.contentEquals(bytes)) { "发布改变了文件内容" }
      }
      val before = checkNotNull(BitmapFactory.decodeByteArray(input, 0, input.size))
      val after = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
      check(before.sameAs(after)) { "解码像素发生变化" }
      verifyMediaPayload(sample, input, bytes)
      checkNotNull(resolver.openFileDescriptor(uri, "r")).use { fd ->
        val original = MediaStore.getOriginalMediaFormatFileDescriptor(context, fd)
        ParcelFileDescriptor.AutoCloseInputStream(original).use {
          check(bytes.contentEquals(it.readBytes())) { "原图 fd 内容与发布结果不一致" }
        }
      }
    } finally {
      resolver.delete(uri, null, null)
    }
  }

  // 两帧样本的 ANIM 和全部 ANMF 块连续，实况样本采用从文件末尾定位的 MP4。
  private fun verifyMediaPayload(sample: String, input: ByteArray, bytes: ByteArray) {
    if (sample != "motion.jpg" && sample != "animated.webp") return
    val source = input.toString(Charsets.ISO_8859_1)
    val result = bytes.toString(Charsets.ISO_8859_1)
    if (sample == "animated.webp") {
      check(result.contains(source.substring(source.indexOf("ANIM")))) { "动画控制或帧数据变化" }
    } else {
      val length = source.length - source.indexOf("ftyp") + 4
      check(result.contains("MicroVideoOffset=\"$length\"")) { "实况视频偏移丢失" }
      check(result.endsWith(source.takeLast(length))) { "实况视频尾段变化" }
    }
  }

  private fun query(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
  ): TestResult =
      testCase.measure {
        val rows =
            api.getMedia(
                mediaType,
                volume,
                TestFixtures.projection(mediaType),
                limit = MAX_QUERY_ROWS,
            )
        testCase.pass(
            message = "query completed",
            metadata =
                mapOf(
                    "mediaType" to mediaType.name,
                    "rowCount" to rows.size.toString(),
                    "sampleRows" to
                        rows.take(MAX_QUERY_SAMPLE_ROWS).joinToString(separator = " | ") { row ->
                          row.joinToString { item -> "${item.columnName}=${item.value}" }
                        },
                ),
        )
      }

  private fun queryPath(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val expectedPath =
            args.expectedPath ?: return@measure args.missingExpectedPathResult(testCase)
        val fileName = args.fileName ?: expectedPath.substringAfterLast("/")
        if (fileName.isBlank()) {
          return@measure testCase.fail(
              message = "missing required parameter: ${TestCaseArgs.EXTRA_FILE_NAME}",
              metadata = mapOf("hint" to "pass file name via --es ${TestCaseArgs.EXTRA_FILE_NAME}"),
          )
        }
        val rows = api.getMedia(mediaType, volume, TestFixtures.projection(mediaType))
        val candidates =
            rows
                .map { row -> row.associate { it.columnName to (it.value?.toString() ?: "") } }
                .filter { row ->
                  row[MediaStore.MediaColumns.DISPLAY_NAME] == fileName ||
                      row[MediaStore.MediaColumns.DATA]?.endsWith("/$fileName") == true
                }
        if (candidates.isEmpty()) {
          return@measure testCase.fail(
              message = "media row not found",
              metadata =
                  mapOf(
                      "mediaType" to mediaType.name,
                      "fileName" to fileName,
                      "rowCount" to rows.size.toString(),
                  ),
          )
        }
        val matched =
            candidates.firstOrNull { row -> row[MediaStore.MediaColumns.DATA] == expectedPath }
                ?: candidates.first()
        val actualPath = matched[MediaStore.MediaColumns.DATA].orEmpty()
        if (actualPath != expectedPath) {
          return@measure testCase.fail(
              message = "DATA path mismatch",
              metadata = queryPathMetadata(mediaType, fileName, expectedPath, matched),
          )
        }
        testCase.pass(
            message = "query path matched expected DATA",
            metadata = queryPathMetadata(mediaType, fileName, expectedPath, matched),
        )
      }

  private fun create(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val payload = args.payloadOr(TestFixtures.initialPayload(mediaType))
        val fileName = args.fileName ?: TestFixtures.fileName(mediaType)
        val uri =
            api.createMedia(
                mediaType,
                volume,
                fileName,
                payload,
                args.relativePath,
                args.keepPending,
            ) ?: return@measure testCase.fail("createMedia returned null")
        testCase.pass(
            message = "create succeeded",
            metadata =
                mapOf(
                    "uri" to uri.toString(),
                    "fileName" to fileName,
                    "relativePath" to args.relativePath.orEmpty(),
                ),
        )
      }

  private fun createRelativeData(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val payload = args.payloadOr(TestFixtures.initialPayload(mediaType))
        val relativePath =
            args.relativePath
                ?: return@measure testCase.fail(
                    message = "missing required parameter: ${TestCaseArgs.EXTRA_RELATIVE_PATH}",
                    metadata =
                        mapOf(
                            "hint" to
                                "pass relative _data path via --es ${TestCaseArgs.EXTRA_RELATIVE_PATH}"
                        ),
                )
        val fileName = args.fileName ?: relativePath.substringAfterLast("/")
        val relativeDataPath =
            if (relativePath.endsWith("/$fileName")) {
              relativePath
            } else {
              "${relativePath.trimEnd('/')}/$fileName"
            }
        val uri =
            api.createMediaWithRelativeData(
                mediaType,
                volume,
                relativeDataPath,
                payload,
                args.keepPending,
            ) ?: return@measure testCase.fail("createMediaWithRelativeData returned null")
        val readBack = readMediaBytesWithRetry(uri)
        if (readBack == null || !readBack.contentEquals(payload)) {
          return@measure testCase.fail(
              message = "published media content mismatch",
              metadata =
                  mapOf(
                      "uri" to uri.toString(),
                      "expectedSize" to payload.size.toString(),
                      "actualSize" to (readBack?.size ?: -1).toString(),
                  ),
          )
        }
        testCase.pass(
            message = "openOutputStream create, publish, and readback succeeded",
            metadata =
                mapOf(
                    "uri" to uri.toString(),
                    "fileName" to fileName,
                    "relativeDataPath" to relativeDataPath,
                    "size" to readBack.size.toString(),
                ),
        )
      }

  private fun createDenied(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val payload = args.payloadOr(TestFixtures.initialPayload(mediaType))
        val fileName = args.fileName ?: TestFixtures.fileName(mediaType)
        val uri =
            try {
              api.createMedia(
                  mediaType,
                  volume,
                  fileName,
                  payload,
                  args.relativePath,
                  args.keepPending,
              )
            } catch (e: Exception) {
              val expectedPath =
                  args.relativePath?.let { relative ->
                    File(android.os.Environment.getExternalStorageDirectory(), relative.trim('/'))
                        .resolve(fileName)
                        .path
                  }
              if (!isMediaCreateDenied(e, expectedPath)) throw e
              if (mediaType == MediaStoreApi.MediaType.DOWNLOAD && args.relativePath != null) {
                val query =
                    Bundle().apply {
                      putString(
                          android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                          "_display_name=? AND relative_path=?",
                      )
                      putStringArray(
                          android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                          arrayOf(fileName, args.relativePath.trim('/') + "/"),
                      )
                      putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    }
                context.contentResolver
                    .query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf("_id"), query, null)
                    .use {
                      check(it != null && !it.moveToFirst()) {
                        "Rejected download left a MediaStore row: $fileName"
                      }
                    }
              }
              return@measure testCase.pass(
                  message = "create denied as expected",
                  metadata = mapOf("fileName" to fileName, "error" to e.message.orEmpty()),
              )
            }
        if (uri != null) {
          return@measure testCase.fail(
              message = "createMedia unexpectedly succeeded",
              metadata =
                  mapOf(
                      "uri" to uri.toString(),
                      "fileName" to fileName,
                      "relativePath" to args.relativePath.orEmpty(),
                  ),
          )
        }
        testCase.fail(
            message = "creation failed without an access-denial reason",
            metadata =
                mapOf(
                    "fileName" to fileName,
                    "relativePath" to args.relativePath.orEmpty(),
                ),
        )
      }

  private fun read(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val uri = args.requireMediaUri(testCase) ?: return@measure args.missingUriResult(testCase)
        val expected = args.expectedPayload
        val readBack = readMediaBytesWithRetry(uri)
        if (readBack == null) {
          return@measure testCase.fail(
              message = "readMedia returned null",
              metadata = uriMetadata(uri),
          )
        }
        if (expected != null && !readBack.contentEquals(expected)) {
          return@measure testCase.fail(
              message = "payload mismatch",
              metadata =
                  uriMetadata(uri) +
                      mapOf(
                          "expectedSize" to expected.size.toString(),
                          "actualSize" to readBack.size.toString(),
                      ),
          )
        }
        args.length?.let { expectedSize ->
          val size = MediaStore.MediaColumns.SIZE
          val pending = MediaStore.MediaColumns.IS_PENDING
          val id = MediaStore.MediaColumns._ID
          val published = mapOf(size to expectedSize, pending to 0L, id to ContentUris.parseId(uri))
          val projections =
              listOf(arrayOf(size, pending), arrayOf(pending, size), arrayOf(id, size, pending))
          for (columns in projections) {
            context.contentResolver.query(uri, columns, null, null, null).use { row ->
              val values =
                  row?.takeIf { it.moveToFirst() }
                      ?.let { cursor ->
                        cursor.columnNames.indices.map {
                          if (cursor.isNull(it)) null else cursor.getLong(it)
                        }
                      }
              val expectedValues = columns.map(published::getValue)
              if (
                  row == null ||
                      !row.columnNames.contentEquals(columns) ||
                      row.count != 1 ||
                      values != expectedValues
              ) {
                return@measure testCase.fail(
                    message = "published row metadata mismatch",
                    metadata =
                        uriMetadata(uri) +
                            mapOf(
                                "projection" to columns.joinToString(),
                                "columns" to row?.columnNames?.joinToString().orEmpty(),
                                "rows" to row?.count.toString(),
                                "expected" to expectedValues.toString(),
                                "actual" to values.toString(),
                            ),
                )
              }
            }
          }
          val columns = arrayOf(size, pending)
          context.contentResolver.query(uri, columns, "_id = ?", arrayOf("-1"), null).use { empty ->
            if (empty == null || empty.count != 0 || !empty.columnNames.contentEquals(columns)) {
              return@measure testCase.fail(
                  message = "empty item cursor changed shape",
                  metadata = uriMetadata(uri),
              )
            }
          }
        }
        testCase.pass(
            message = if (expected != null) "read matched expected payload" else "read completed",
            metadata = uriMetadata(uri) + mapOf("bytesRead" to readBack.size.toString()),
        )
      }

  private fun write(
      testCase: TestCase,
      mediaType: MediaStoreApi.MediaType,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val uri = args.requireMediaUri(testCase) ?: return@measure args.missingUriResult(testCase)
        val payload = args.payloadOr(TestFixtures.updatedPayload(mediaType))
        if (!writeMediaWithRetry(uri, payload)) {
          return@measure testCase.fail(
              message = "writeMedia returned false",
              metadata = uriMetadata(uri),
          )
        }
        if (args.expectedPayload != null) {
          val readBack = readMediaBytesWithRetry(uri)
          if (readBack == null || !readBack.contentEquals(args.expectedPayload)) {
            return@measure testCase.fail(
                message = "read after write did not match expected_payload",
                metadata = uriMetadata(uri),
            )
          }
        }
        testCase.pass(
            message = "write succeeded",
            metadata = uriMetadata(uri) + mapOf("bytesWritten" to payload.size.toString()),
        )
      }

  private fun delete(
      testCase: TestCase,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val uri = args.requireMediaUri(testCase) ?: return@measure args.missingUriResult(testCase)
        val deleted = api.deleteMedia(uri)
        if (!deleted) {
          return@measure testCase.fail(
              message = "deleteMedia returned false",
              metadata = uriMetadata(uri),
          )
        }
        testCase.pass(message = "delete succeeded", metadata = uriMetadata(uri))
      }

  private fun thumbnail(
      testCase: TestCase,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val uri = args.requireMediaUri(testCase) ?: return@measure args.missingUriResult(testCase)
        val bitmap = api.loadThumbnail(uri, Size(200, 200))
        if (bitmap == null) {
          return@measure testCase.fail(
              message = "loadThumbnail returned null",
              metadata = uriMetadata(uri),
          )
        }
        testCase.pass(
            message = "thumbnail loaded",
            metadata =
                uriMetadata(uri) +
                    mapOf(
                        "width" to bitmap.width.toString(),
                        "height" to bitmap.height.toString(),
                    ),
        )
      }

  private fun readThumbnailImage(
      testCase: TestCase,
      args: TestCaseArgs,
  ): TestResult =
      testCase.measure {
        val expectedPath =
            args.expectedPath ?: return@measure args.missingExpectedPathResult(testCase)
        val fileName = args.fileName ?: expectedPath.substringAfterLast('/')
        if (fileName.isBlank()) {
          return@measure testCase.fail(
              message = "missing required parameter: ${TestCaseArgs.EXTRA_FILE_NAME}",
              metadata = mapOf("hint" to "pass file name via --es ${TestCaseArgs.EXTRA_FILE_NAME}"),
          )
        }
        val rows =
            api.getMedia(
                MediaStoreApi.MediaType.IMAGE,
                volume,
                TestFixtures.projection(MediaStoreApi.MediaType.IMAGE),
            )
        val matched =
            rows
                .map { row -> row.associate { it.columnName to (it.value?.toString() ?: "") } }
                .firstOrNull { row ->
                  row[MediaStore.MediaColumns.DISPLAY_NAME] == fileName &&
                      row[MediaStore.MediaColumns.DATA] == expectedPath
                }
                ?: return@measure testCase.fail(
                    message = "media row not found at expected path",
                    metadata = mapOf("fileName" to fileName, "expectedPath" to expectedPath),
                )
        val id = matched[MediaStore.Images.ImageColumns._ID]?.toLongOrNull()
        if (id == null) {
          return@measure testCase.fail(
              message = "media row has no valid id",
              metadata = mapOf("fileName" to fileName, "expectedPath" to expectedPath),
          )
        }
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        val bitmap = api.loadThumbnail(uri, Size(200, 200))
        if (bitmap == null) {
          return@measure testCase.fail(
              message = "loadThumbnail returned null",
              metadata = mapOf("uri" to uri.toString(), "expectedPath" to expectedPath),
          )
        }
        val readBack = readMediaBytesWithRetry(uri)
        val expected = TestFixtures.initialPayload(MediaStoreApi.MediaType.IMAGE)
        if (readBack == null || !readBack.contentEquals(expected)) {
          return@measure testCase.fail(
              message = "full-size image read did not match expected payload",
              metadata =
                  mapOf(
                      "uri" to uri.toString(),
                      "expectedPath" to expectedPath,
                      "expectedSize" to expected.size.toString(),
                      "actualSize" to (readBack?.size ?: -1).toString(),
                  ),
          )
        }
        testCase.pass(
            message = "thumbnail and full-size image read succeeded",
            metadata =
                mapOf(
                    "uri" to uri.toString(),
                    "expectedPath" to expectedPath,
                    "bytesRead" to readBack.size.toString(),
                    "thumbnailWidth" to bitmap.width.toString(),
                    "thumbnailHeight" to bitmap.height.toString(),
                ),
        )
      }

  private fun readMediaBytesWithRetry(uri: Uri): ByteArray? {
    var lastError: Exception? = null
    repeat(IO_RETRY_COUNT) { index ->
      try {
        api.readMedia(uri)?.use {
          return it.readBytes()
        }
      } catch (e: Exception) {
        lastError = e
      }
      if (index < IO_RETRY_COUNT - 1) {
        Thread.sleep(IO_RETRY_DELAY_MS)
      }
    }
    lastError?.let { throw it }
    return null
  }

  private fun writeMediaWithRetry(
      uri: Uri,
      payload: ByteArray,
  ): Boolean {
    repeat(IO_RETRY_COUNT) { index ->
      if (api.writeMedia(uri, payload)) {
        return true
      }
      if (index < IO_RETRY_COUNT - 1) {
        Thread.sleep(IO_RETRY_DELAY_MS)
      }
    }
    return false
  }

  private fun uriMetadata(uri: Uri): Map<String, String> = mapOf("uri" to uri.toString())

  private fun queryPathMetadata(
      mediaType: MediaStoreApi.MediaType,
      fileName: String,
      expectedPath: String,
      row: Map<String, String>,
  ): Map<String, String> {
    val metadata =
        mutableMapOf(
            "mediaType" to mediaType.name,
            "fileName" to fileName,
            "expectedPath" to expectedPath,
            "actualPath" to row[MediaStore.MediaColumns.DATA].orEmpty(),
            "relativePath" to row[MediaStore.MediaColumns.RELATIVE_PATH].orEmpty(),
        )
    bucketIdColumn(mediaType)?.let { column -> metadata["bucketId"] = row[column].orEmpty() }
    return metadata
  }

  private fun bucketIdColumn(mediaType: MediaStoreApi.MediaType): String? =
      when (mediaType) {
        MediaStoreApi.MediaType.IMAGE -> MediaStore.Images.ImageColumns.BUCKET_ID
        MediaStoreApi.MediaType.VIDEO -> MediaStore.Video.VideoColumns.BUCKET_ID
        MediaStoreApi.MediaType.AUDIO,
        MediaStoreApi.MediaType.FILE,
        MediaStoreApi.MediaType.DOWNLOAD,
        -> null
      }

  companion object {
    private const val IO_RETRY_COUNT = 8
    private const val IO_RETRY_DELAY_MS = 150L
    private const val MAX_QUERY_ROWS = 50
    private const val MAX_QUERY_SAMPLE_ROWS = 10
  }
}

private fun TestCaseArgs.requireMediaUri(testCase: TestCase): Uri? = mediaUri

private fun TestCaseArgs.missingUriResult(testCase: TestCase): TestResult =
    testCase.fail(
        message = "missing required parameter: ${TestCaseArgs.EXTRA_MEDIA_URI}",
        metadata =
            mapOf("hint" to "pass content URI via broadcast --es ${TestCaseArgs.EXTRA_MEDIA_URI}"),
    )

private fun TestCaseArgs.missingExpectedPathResult(testCase: TestCase): TestResult =
    testCase.fail(
        message = "missing required parameter: ${TestCaseArgs.EXTRA_EXPECTED_PATH}",
        metadata =
            mapOf("hint" to "pass expected DATA path via --es ${TestCaseArgs.EXTRA_EXPECTED_PATH}"),
    )
