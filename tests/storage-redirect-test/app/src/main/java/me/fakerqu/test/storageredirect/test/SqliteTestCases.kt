package me.fakerqu.test.storageredirect.test

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

internal class SqliteTestCases(private val context: Context) {
  fun open(args: TestCaseArgs = TestCaseArgs()): TestResult {
    // 取证用：先让用例在后台停住，测试脚本可在此时摘掉恢复 bind，再让 open 命中
    // 宿主 FUSE。正常用例不传 length，不引入额外等待。
    args.length?.takeIf { it > 0 }?.let { Thread.sleep(it) }
    val started = SystemClock.elapsedRealtime()
    val token = UUID.randomUUID().toString()
    val parent = requireNotNull(context.externalMediaDirs.first()) { "externalMediaDirs is empty" }
    // 场景 45 的第二阶段复用第一阶段路径，验证同一名字在后端被绕过视图删除后仍可
    // 重新 O_CREAT；普通调用继续使用随机目录，避免测试间相互污染。
    val file = args.filePath?.let(::File) ?: File(File(parent, "srx-failclosed-$token"), "data.db")
    val dir = requireNotNull(file.parentFile) { "sqlite fixture parent missing: $file" }
    return try {
      check(dir.isDirectory || dir.mkdirs()) { "cannot create fixture directory: $dir" }
      SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
        db.execSQL("CREATE TABLE IF NOT EXISTS commits(seq INTEGER PRIMARY KEY)")
        db.execSQL("INSERT INTO commits VALUES(1)")
        db.rawQuery("PRAGMA integrity_check", null).use { rows ->
          check(rows.moveToFirst() && rows.getString(0) == "ok") { "integrity_check failed" }
        }
      }
      // 场景 45 需要显式触碰同名 -journal 名称，确保 MP 的幽灵节点路径也被覆盖，
      // 而不是只验证主库。放在 close 之后，避免 SQLite 清理该边车。
      if (args.exerciseSidecars) {
        FileOutputStream(File(file.path + "-journal"), true).use {}
      }
      val stat = Os.stat(file.path)
      TestResult(
          testCase = TestCase.SQLITE_OPEN,
          passed = true,
          message = "opened path=${file.path} size=${stat.st_size}",
          durationMs = SystemClock.elapsedRealtime() - started,
      )
    } catch (error: Throwable) {
      TestResult(
          testCase = TestCase.SQLITE_OPEN,
          passed = false,
          message = "open failed: ${error.javaClass.simpleName}: ${error.message}",
          durationMs = SystemClock.elapsedRealtime() - started,
          error = error.stackTraceToString(),
      )
    } finally {
      if (!args.keepArtifacts) {
        SQLiteDatabase.deleteDatabase(file)
        dir.delete()
      }
    }
  }
}
