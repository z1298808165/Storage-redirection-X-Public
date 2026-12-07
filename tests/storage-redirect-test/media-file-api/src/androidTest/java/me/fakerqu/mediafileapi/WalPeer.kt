package me.fakerqu.mediafileapi

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.system.Os
import java.io.File
import java.util.UUID

class WalPeer : ContentProvider() {
  private var held: Pair<Uri, java.io.InputStream>? = null

  @Synchronized
  private fun checkGrant(method: String, uri: Uri): Bundle {
    require(
        uri.scheme == "content" &&
            uri.authority == "media" &&
            uri.lastPathSegment?.toLongOrNull() != null
    )
    val resolver = requireNotNull(context).contentResolver
    if (method == "readGrant") {
      return Bundle().apply {
        putInt("uid", android.os.Process.myUid())
        putBoolean("manager", Environment.isExternalStorageManager())
        putInt(
            "grant",
            requireNotNull(context)
                .checkUriPermission(
                    uri,
                    android.os.Process.myPid(),
                    android.os.Process.myUid(),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                ),
        )
        putString(
            "query",
            try {
              requireNotNull(resolver.query(uri, arrayOf("_id"), null, null, null)).use {
                if (it.moveToFirst()) it.getLong(0).toString() else "empty"
              }
            } catch (_: SecurityException) {
              "denied"
            },
        )
        putByteArray(
            "digest",
            try {
              requireNotNull(resolver.openInputStream(uri)).use {
                java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes())
              }
            } catch (_: SecurityException) {
              null
            } catch (_: java.io.FileNotFoundException) {
              null
            },
        )
        putBoolean(
            "writable",
            try {
              resolver.openFileDescriptor(uri, "rw")?.use { true } ?: false
            } catch (_: SecurityException) {
              false
            } catch (_: java.io.FileNotFoundException) {
              false
            },
        )
      }
    }
    if (method == "tryDelete") {
      return Bundle().apply {
        putInt(
            "count",
            try {
              resolver.delete(uri, null, null)
            } catch (_: SecurityException) {
              0
            },
        )
      }
    }
    if (method == "holdRead") {
      check(held == null)
      held = uri to requireNotNull(resolver.openInputStream(uri))
      return Bundle.EMPTY
    }
    val (saved, stream) = requireNotNull(held)
    require(saved == uri)
    held = null
    return stream.use {
      val reopened =
          try {
            resolver.openInputStream(uri)?.use { true } ?: false
          } catch (_: SecurityException) {
            false
          } catch (_: java.io.FileNotFoundException) {
            false
          }
      Bundle().apply {
        putBoolean("reopened", reopened)
        putByteArray(
            "digest",
            java.security.MessageDigest.getInstance("SHA-256").digest(it.readBytes()),
        )
      }
    }
  }

  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    requireNotNull(context).enforceCallingPermission("org.srx.test.WAL_PEER", "需要签名测试客户端")
    if (method in setOf("readGrant", "holdRead", "finishRead", "tryDelete")) {
      val identity = android.os.Binder.clearCallingIdentity()
      return try {
        checkGrant(method, Uri.parse(requireNotNull(arg)))
      } finally {
        android.os.Binder.restoreCallingIdentity(identity)
      }
    }
    require(method in setOf("observe", "append", "identity"))
    val token = UUID.fromString(arg).toString()
    val storage = Environment.getExternalStorageDirectory()
    val file = File(storage, "Android/media/me.fakerqu.test.storageredirect/srx-wal-$token/data.db")
    if (method == "identity")
        return Bundle().apply {
          putInt("uid", android.os.Process.myUid())
          putString("namespace", Os.readlink("/proc/self/ns/mnt"))
          for (suffix in listOf("", "-wal", "-shm")) {
            putString(
                "file$suffix",
                runCatching {
                      Os.stat(file.path + suffix).let { "${it.st_dev}:${it.st_ino}:${it.st_size}" }
                    }
                    .getOrElse { it.toString() },
            )
          }
        }
    require(file.isFile && file.canonicalFile == file.absoluteFile)
    return SQLiteDatabase.openDatabase(
            file.path,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
        )
        .use { db ->
          if (method == "append") db.execSQL("INSERT INTO commits VALUES(3)")
          Bundle().apply {
            for (suffix in listOf("", "-wal", "-shm")) {
              val stat = Os.stat(file.path + suffix)
              putLong("ino$suffix", stat.st_ino)
              putLong("size$suffix", stat.st_size)
            }
            putInt("uid", android.os.Process.myUid())
            putLong("rootDev", Os.stat(storage.path).st_dev)
            putStringArrayList(
                "rows",
                db.rawQuery("SELECT seq FROM commits ORDER BY seq", null).use { rows ->
                  ArrayList<String>().apply { while (rows.moveToNext()) add(rows.getString(0)) }
                },
            )
          }
        }
  }

  override fun query(
      uri: Uri,
      p: Array<out String>?,
      s: String?,
      a: Array<out String>?,
      o: String?,
  ): Cursor? = throw UnsupportedOperationException()

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? =
      throw UnsupportedOperationException()

  override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int =
      throw UnsupportedOperationException()

  override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int =
      throw UnsupportedOperationException()
}
