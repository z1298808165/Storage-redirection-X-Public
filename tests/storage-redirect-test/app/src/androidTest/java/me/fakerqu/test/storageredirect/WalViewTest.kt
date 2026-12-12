package me.fakerqu.test.storageredirect

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Environment
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class WalViewTest {
  @Test
  fun peerSeesOnlyCommittedRowsAcrossViews() {
    val inst = InstrumentationRegistry.getInstrumentation()
    val required =
        requireNotNull(InstrumentationRegistry.getArguments().getString("distinctViews"))
            .toBooleanStrict()
    val context = inst.targetContext
    val token = UUID.randomUUID().toString()
    val parent = requireNotNull(context.externalMediaDirs.first())
    val androidDir = File(Environment.getExternalStorageDirectory(), "Android")
    val media = File(androidDir, "media")
    assertEquals(File(media, context.packageName).canonicalFile, parent.canonicalFile)
    val dir = File(parent, "srx-wal-$token")
    val createdParents = mutableListOf<File>()
    var createdDirectory = false
    val file = File(dir, "data.db")
    fun peer(op: String, compareFiles: Boolean = true): List<String> {
      val uri = Uri.parse("content://org.srx.test.wal")
      val local =
          listOf("", "-wal", "-shm").associateWith { suffix ->
            runCatching {
                  Os.stat(file.path + suffix).let { "${it.st_dev}:${it.st_ino}:${it.st_size}" }
                }
                .getOrElse { it.toString() }
          }
      val remote = requireNotNull(context.contentResolver.call(uri, "identity", token, null))
      val peerState = remote.keySet().associateWith { remote.get(it) }
      val facts =
          try {
            requireNotNull(context.contentResolver.call(uri, op, token, null))
          } catch (error: Exception) {
            throw AssertionError(
                "WAL $token $op redirect=$required uid=${android.os.Process.myUid()} namespace=${Os.readlink("/proc/self/ns/mnt")} local=$local peer=$peerState",
                error,
            )
          }
      assertNotEquals(android.os.Process.myUid(), facts.getInt("uid"))
      if (compareFiles) {
        for (suffix in listOf("", "-wal", "-shm")) {
          val stat = Os.stat(file.path + suffix)
          val peerSize = facts.getLong("size$suffix", -1)
          assertTrue("missing peer file $suffix", peerSize > 0)
          assertEquals("size $suffix", stat.st_size, peerSize)
          if (!required) assertEquals("inode $suffix", stat.st_ino, facts.getLong("ino$suffix", -1))
        }
      }
      assertEquals(
          required,
          Os.stat(Environment.getExternalStorageDirectory().path).st_dev !=
              facts.getLong("rootDev"),
      )
      return requireNotNull(facts.getStringArrayList("rows"))
    }
    try {
      for (candidate in listOf(androidDir, media, parent)) {
        if (!candidate.isDirectory) {
          if (candidate.mkdir()) createdParents += candidate else assertTrue(candidate.isDirectory)
        }
      }
      check(dir.mkdir()) { "WAL fixture directory already exists: $dir" }
      createdDirectory = true
      SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        assertTrue(db.enableWriteAheadLogging())
        db.execSQL("CREATE TABLE commits(seq INTEGER PRIMARY KEY)")
        db.execSQL("INSERT INTO commits VALUES(1)")
        db.beginTransactionNonExclusive()
        try {
          db.execSQL("INSERT INTO commits VALUES(2)")
          assertEquals(listOf("1"), peer("observe"))
          db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
        fun committed() =
            db.rawQuery(
                    "SELECT group_concat(seq, ',') FROM (SELECT seq FROM commits ORDER BY seq)",
                    null,
                )
                .use {
                  check(it.moveToFirst())
                  it.getString(0)
                }
        db.beginTransactionReadOnly()
        try {
          assertEquals("1,2", committed())
          assertEquals(listOf("1", "2", "3"), peer("append"))
          assertEquals("1,2", committed())
          db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
        assertEquals("1,2,3", committed())
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
          assertTrue(it.moveToFirst())
          assertEquals(0, it.getInt(0))
        }
      }
      assertEquals(listOf("1", "2", "3"), peer("observe", false))

      // 删除后同名重建必须成功：Android 的 SQLite 损坏处理器会删掉主库，若另一侧
      // 仍把该名字记成不可创建，重建会一直 SQLITE_CANTOPEN，只有重启 MP 才恢复。
      assertTrue(SQLiteDatabase.deleteDatabase(file))
      assertFalse(file.exists())
      SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        assertTrue(db.enableWriteAheadLogging())
        db.execSQL("CREATE TABLE commits(seq INTEGER PRIMARY KEY)")
        db.execSQL("INSERT INTO commits VALUES(4)")
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
          assertTrue(it.moveToFirst())
          assertEquals(0, it.getInt(0))
        }
      }
      assertEquals(listOf("4"), peer("observe", false))
    } finally {
      if (createdDirectory) {
        SQLiteDatabase.deleteDatabase(file)
        assertTrue(dir.delete())
      }
      for (created in createdParents.asReversed()) {
        assertTrue(
            "fixture parent still contains files: $created",
            !created.exists() || created.delete(),
        )
      }
    }
  }
}
