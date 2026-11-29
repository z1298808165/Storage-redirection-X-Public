package org.srx.manager.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.srx.manager.root.RootProcessStarter
import org.srx.manager.root.ShellExecutor
import org.srx.manager.root.isSafePackageName
import org.srx.manager.root.shellQuote

/** 诊断日志包导出结果。fallbackPath 非空表示公共存储不可写（存储挂载异常的典型 现场），日志包已降级保存到模块目录，需用户用 root 文件管理器或 adb 手动拷贝。 */
data class DiagnosticExportResult(
    val saved: Boolean,
    val fallbackPath: String? = null,
    val savedName: String? = null,
    val documentUri: Uri? = null,
    val remainingDocument: Uri? = null,
)

/**
 * 诊断日志包导出边界。
 *
 * 这里集中处理「root 侧归档文件 → 用户目标位置」的写通道：content URI、SAF 文档树， 主存储树不可用时的 /data/media
 * 回退，以及以上通道全部不可用时的模块目录降级， 并在导出成功后补记一条文件监控记录。 SrxRepository 只保留业务入口，不再承担写出细节。
 */
internal class DiagnosticArchiveExporter(
    private val context: Context,
    private val shell: ShellExecutor,
    private val fileStore: RootFileStore,
    private val copyProcess: RootProcessStarter = RootProcessStarter { ProcessBuilder(it).start() },
) {
  private companion object {
    /** 导出读取 root 文件的总超时（复制与等待退出合计），与 RootShell 默认超时保持一致。 */
    const val RootFileCopyTimeoutMs = 120_000L
    /** 等待 stderr 消费线程收尾的时间，仅为回收线程，不影响导出结果。 */
    const val StderrDrainJoinMs = 1_000L
    /** tar.gz 需要保留双扩展名，使用通用 MIME 兼容不识别 application/gzip 的文件客户端。 */
    const val DiagnosticArchiveMimeType = "application/octet-stream"
    const val DefaultArchiveFileName = "storage-redirect-x-logs.tar.gz"
  }

  suspend fun exportToDirectory(
      directoryUri: Uri,
      fileName: String,
      onProgress: ((DiagnosticArchiveProgress) -> Unit)? = null,
  ): DiagnosticExportResult {
    var completedDocument: Uri? = null
    try {
      return withContext(Dispatchers.IO) {
        val safeName =
            fileName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank {
              DefaultArchiveFileName
            }
        val archivePath =
            fileStore.createDiagnosticArchive(onProgress)
                ?: return@withContext DiagnosticExportResult(false)
        try {
          onProgress?.invoke(DiagnosticArchiveProgress(99, "copy", "正在写入目标文件"))
          val document = createArchiveDocument(directoryUri, safeName)
          var remaining: Uri? = null
          if (document != null) {
            var outcome = CopyResult.Failed
            try {
              runInterruptible {
                outcome = CopyResult.Unfinished
                outcome = copyRootFileToUri(archivePath, document)
              }
              currentCoroutineContext().ensureActive()
            } catch (canceled: CancellationException) {
              if (outcome == CopyResult.Unfinished) {
                android.util.Log.w("SRX", "导出取消，目标文档状态未确认：$document")
              } else {
                deleteCreatedDocument(document)
              }
              throw canceled
            }
            when (outcome) {
              CopyResult.Saved -> {
                completedDocument = document
                val actualPath = primaryPath(directoryUri, document, false)
                recordAppExportMonitor(actualPath, "diagnostic")
                onProgress?.invoke(DiagnosticArchiveProgress(100, "done", "日志包已保存"))
                return@withContext DiagnosticExportResult(
                    true,
                    savedName = documentName(document),
                    documentUri = document,
                )
              }
              CopyResult.Unfinished ->
                  return@withContext DiagnosticExportResult(false, remainingDocument = document)
              CopyResult.Failed -> {
                if (!deleteCreatedDocument(document)) remaining = document
              }
            }
          }
          val mediaDir = primaryPath(directoryUri, null, true)
          val saved = mediaDir?.let { publishArchive(archivePath, it, safeName, true) }
          if (saved != null) {
            recordAppExportMonitor(
                primaryPath(directoryUri, null, false)?.let { "$it/$saved" },
                "diagnostic",
            )
            onProgress?.invoke(DiagnosticArchiveProgress(100, "done", "日志包已保存"))
            DiagnosticExportResult(true, savedName = saved, remainingDocument = remaining)
          } else {
            val local = publishArchive(archivePath, ModuleDir, safeName, false)
            if (local != null)
                onProgress?.invoke(DiagnosticArchiveProgress(100, "done", "目标存储不可写，日志包已保存到模块目录"))
            DiagnosticExportResult(
                local != null,
                local?.let { "$ModuleDir/$it" },
                local,
                remainingDocument = remaining,
            )
          }
        } finally {
          withContext(NonCancellable) { fileStore.removeFile(archivePath) }
        }
      }
    } catch (canceled: CancellationException) {
      completedDocument?.let { document ->
        withContext(NonCancellable + Dispatchers.IO) { deleteCreatedDocument(document) }
      }
      throw canceled
    }
  }

  private fun deleteCreatedDocument(document: Uri): Boolean {
    val removed =
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, document) }
            .getOrDefault(false)
    if (!removed) android.util.Log.w("SRX", "清理未完成的导出文档失败：$document")
    return removed
  }

  private fun createArchiveDocument(tree: Uri, name: String): Uri? =
      runCatching {
            val parent =
                DocumentsContract.buildDocumentUriUsingTree(
                    tree,
                    DocumentsContract.getTreeDocumentId(tree),
                )
            DocumentsContract.createDocument(
                context.contentResolver,
                parent,
                DiagnosticArchiveMimeType,
                name,
            )
          }
          .getOrNull()

  private fun documentName(document: Uri): String? =
      runCatching {
            context.contentResolver
                .query(
                    document,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
          }
          .getOrNull()

  private enum class CopyResult {
    Saved,
    Failed,
    Unfinished,
  }

  private fun copyRootFileToUri(archivePath: String, uri: Uri): CopyResult {
    // 这里不能复用 RootShell.exec：导出需要把 stdout 直接streaming 到 content URI，
    // 而 exec 会把输出收成字符串。因此在本地补上 RootShell 已有的两项保护：
    // 必须消费 stderr（否则 su 授权提示或 SELinux 告警写满管道缓冲区会让进程卡死），
    // 且复制与等待退出共用一个总超时（否则授权对话框无人应答时 copyTo 会永久阻塞在读取上，
    // 导出进度条无法结束）。复制因此放到守护线程执行，调用方只按截止时间等待结果。
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RootFileCopyTimeoutMs)
    val proc =
        try {
          copyProcess.start(listOf("su", "-c", "cat ${shellQuote(archivePath)}"))
        } catch (_: Exception) {
          return CopyResult.Failed
        }
    val stderrDrain =
        Thread {
              runCatching {
                proc.errorStream.use { stream ->
                  val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                  while (stream.read(buffer) >= 0) Unit
                }
              }
            }
            .apply {
              isDaemon = true
              start()
            }
    val copyTask =
        FutureTask(
            Callable {
              context.contentResolver.openOutputStream(uri, "w")?.use { output ->
                proc.inputStream.use { input -> input.copyTo(output) }
                true
              } ?: false
            }
        )
    val worker =
        Thread(copyTask, "srx-diagnostic-copy").apply {
          isDaemon = true
          start()
        }
    var saved = false
    try {
      saved =
          copyTask.get(remainingMs(deadlineNanos), TimeUnit.MILLISECONDS) &&
              proc.waitFor(remainingMs(deadlineNanos), TimeUnit.MILLISECONDS) &&
              proc.exitValue() == 0
    } catch (_: Exception) {
      // 复制与生产归档字节的进程都成功后才发布结果。
    } finally {
      proc.destroyForcibly()
      if (worker.isAlive) {
        worker.interrupt()
        Thread { runCatching { proc.inputStream.close() } }
            .apply {
              isDaemon = true
              start()
            }
        worker.join(StderrDrainJoinMs)
      }
      stderrDrain.join(StderrDrainJoinMs)
    }
    return when {
      saved -> CopyResult.Saved
      worker.isAlive -> CopyResult.Unfinished
      else -> CopyResult.Failed
    }
  }

  private fun remainingMs(deadlineNanos: Long): Long =
      TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

  private suspend fun recordAppExportMonitor(targetPath: String?, kind: String) {
    val path = targetPath?.takeIf { it.isNotBlank() } ?: return
    val packageName = context.packageName.takeIf { isSafePackageName(it) } ?: "org.srx.manager"
    val exportKind =
        when (kind.lowercase()) {
          "backup" -> "backup"
          else -> "diagnostic"
        }
    val source = if (exportKind == "backup") "app_backup" else "app_export"
    val command =
        "mkdir -p ${shellQuote(LogsDir)} && " +
            "ts=\$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || toybox date '+%Y-%m-%d %H:%M:%S' 2>/dev/null); " +
            "printf '%s|%s|%s|OPEN|%s|field_encoding=percent|ret=0|errno=0|identify_method=caller|identify_reliability=high|op=provider_open|op_filter=provider_open:write|source=%s|export_kind=%s\\n' " +
            "\"\${ts:-unknown}\" ${shellQuote(packageName)} ${shellQuote(packageName)} ${shellQuote(encodeMonitorLogField(path))} ${shellQuote(source)} ${shellQuote(exportKind)} >> ${shellQuote(FileMonitorLogPath)}; " +
            "chmod 666 ${shellQuote(FileMonitorLogPath)} 2>/dev/null || true"
    runCatching { shell.exec(command, timeoutMs = 10_000L) }
  }

  private suspend fun publishArchive(
      source: String,
      dir: String,
      name: String,
      media: Boolean,
  ): String? {
    val result = shell.exec(diagnosticPublishCommand(source, dir, name, media))
    return result.stdout.trimEnd('\r', '\n').takeIf {
      result.isSuccess && it.isNotEmpty() && '/' !in it
    }
  }

  private fun primaryPath(tree: Uri, document: Uri?, lower: Boolean): String? {
    if (tree.scheme != "content" || tree.authority != "com.android.externalstorage.documents")
        return null
    if (
        lower &&
            context.checkUriPermission(
                tree,
                android.os.Process.myPid(),
                android.os.Process.myUid(),
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
    )
        return null
    if (
        document != null && (document.authority != tree.authority || document.scheme != tree.scheme)
    )
        return null
    val parent =
        runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
    val id =
        if (document == null) parent
        else runCatching { DocumentsContract.getDocumentId(document) }.getOrNull() ?: return null
    if (!parent.startsWith("primary:") || !id.startsWith("primary:")) return null
    val relative = id.removePrefix("primary:")
    if (
        document != null &&
            (relative.isEmpty() ||
                relative.substringBeforeLast('/', "") != parent.removePrefix("primary:"))
    )
        return null
    if (
        relative.isNotEmpty() &&
            relative.split('/').any { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }
    )
        return null
    val root = if (lower) "/data/media" else "/storage/emulated"
    val userRoot = "$root/${android.os.Process.myUid() / 100000}"
    return if (relative.isEmpty()) userRoot else "$userRoot/$relative"
  }
}

internal fun diagnosticPublishCommand(
    source: String,
    directory: String,
    name: String,
    media: Boolean,
): String {
  require(
      name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it.code < 32 }
  )
  val stem = name.removeSuffix(".tar.gz")
  val suffix = name.removePrefix(stem)
  val ownership = if (media) "chown 1023:1023 \"\$stage\" || exit 1" else ":"
  return """
      dir=${shellQuote(directory)}
      src=${shellQuote(source)}
      name=${shellQuote(name)}
      stem=${shellQuote(stem)}
      suffix=${shellQuote(suffix)}
      [ -d "${'$'}dir" ] || exit 1
      umask 077
      stage=${'$'}(mktemp "${'$'}dir/.srx-export.XXXXXXXX") || exit 1
      trap 'rm -f "${'$'}stage"' EXIT
      cat "${'$'}src" > "${'$'}stage" || exit 1
      size=${'$'}(stat -c %s "${'$'}src") && [ "${'$'}size" -gt 0 ] && [ "${'$'}size" = "${'$'}(stat -c %s "${'$'}stage")" ] || exit 1
      $ownership
      chmod 0644 "${'$'}stage" || exit 1
      i=0
      while ! ln -T "${'$'}stage" "${'$'}dir/${'$'}name" 2>/dev/null; do
        [ -e "${'$'}dir/${'$'}name" ] || [ -L "${'$'}dir/${'$'}name" ] || exit 1
        i=${'$'}((i+1)); name="${'$'}stem (${'$'}i)${'$'}suffix"
      done
      printf '%s\n' "${'$'}name"
  """
      .trimIndent()
}
