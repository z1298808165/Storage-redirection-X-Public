package org.srx.manager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 写入会话归并的最严判据： 覆盖同线程/跨线程/跨分钟/请求与观察同会话/跨时段归并/操作与身份分键/坏时间戳/排序。 归并键 = 应用组 + 归一目标路径 +
 * 归一操作，作用于整份日志（一文件一行，复刻 inotifyd 观感）。
 */
class MonitorLogSessionTest {

  private fun entry(
      timestamp: String,
      packageName: String = "idm.plus",
      operation: String = "open:write",
      path: String = "/storage/emulated/0/Download/target.apk",
      backendPath: String = "",
      eventRole: String = "request",
      callerPid: Int? = null,
      filterOperation: String = "",
      identifyMethod: String = "caller",
  ): LogEntry =
      LogEntry(
          timestamp = timestamp,
          timeText = timestamp.takeIf { it.length >= 16 }?.substring(11, 16) ?: "--:--",
          processPackage = packageName,
          callerPackage = "",
          packageName = packageName,
          label = packageName,
          operation = operation,
          action = "",
          path = path,
          ok = true,
          backendPath = backendPath,
          eventRole = eventRole,
          callerPid = callerPid,
          filterOperation = filterOperation,
          identifyMethod = identifyMethod,
      )

  private fun build(entries: List<LogEntry>): List<MonitorLogSession> =
      buildMonitorLogSessions(entries, appKeyResolver = { it.packageName to "0" })

  /** 判据 1：同线程同分钟重复 open 同路径 → 单会话。 */
  @Test
  fun coalescesSameThreadSameMinuteReopens() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:45:52", callerPid = 9349),
                entry("2026-12-05T21:45:55", callerPid = 9349),
                entry("2026-12-05T21:45:58", callerPid = 9349),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(3, sessions.single().count)
    assertEquals(1, sessions.single().distinctThreadCount)
  }

  /** 判据 2：跨分钟同键 → 同一会话。 */
  @Test
  fun mergesCrossMinuteSameKeyEntries() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:45:55"),
                entry("2026-12-05T21:46:03"),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(2, sessions.single().count)
  }

  /** 判据 3：8 线程并发开同一路径 → 单会话且线程数 = 8。 */
  @Test
  fun countsDistinctThreadsInOneSession() {
    val entries = (1..8).map { entry("2026-12-05T21:45:55", callerPid = 9340 + it) }
    val sessions = build(entries)
    assertEquals(1, sessions.size)
    assertEquals(8, sessions.single().distinctThreadCount)
    assertEquals(8, sessions.single().count)
  }

  /** 判据 4：请求行（anchor 落盘路径）与 eBPF 观察行（/data/media 落盘路径）→ 同一会话并分别计数。 */
  @Test
  fun mergesRequestWithEbpfObservationByRealTarget() {
    val sessions =
        build(
            listOf(
                entry(
                    "2026-12-05T21:45:55",
                    backendPath =
                        "/data/adb/modules/storage.redirect.x/real_media_anchor/0/Download/target.apk",
                ),
                entry(
                    "2026-12-05T21:45:56",
                    eventRole = "observation",
                    backendPath = "/data/media/0/Download/target.apk",
                    identifyMethod = "executor",
                ),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(1, sessions.single().requestCount)
    assertEquals(1, sessions.single().observationCount)
    assertEquals(
        "/storage/emulated/0/Download/target.apk",
        sessions.single().targetPath,
    )
  }

  /** 判据 5：同键跨长时段（远超任何会话窗）仍归并——「一文件一行」不按时段切分。 */
  @Test
  fun mergesSameKeyAcrossLongGaps() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:45:00"),
                entry("2026-12-05T21:47:00"),
                entry("2026-12-05T23:10:00"),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(3, sessions.single().count)
    assertEquals("2026-12-05T23:10:00", sessions.single().latestEntry.timestamp)
    assertEquals("2026-12-05T21:45:00", sessions.single().earliestEntry.timestamp)
  }

  /** 判据 6：同路径不同操作（open vs mkdir）→ 不同会话。 */
  @Test
  fun separatesDifferentOperations() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:45:00", operation = "mkdir"),
                entry("2026-12-05T21:45:01"),
            )
        )
    assertEquals(2, sessions.size)
    assertEquals(setOf("mkdir", "create"), sessions.map { it.operation }.toSet())
  }

  /** 判据 7：不同应用同路径 → 不同会话。 */
  @Test
  fun separatesDifferentAppsOnSamePath() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:45:00", packageName = "app.one"),
                entry("2026-12-05T21:45:01", packageName = "app.two"),
            )
        )
    assertEquals(2, sessions.size)
  }

  /** 判据 8：时间戳缺失/解析失败的条目与同键条目正常归并，不抛异常、不独立成段。 */
  @Test
  fun mergesUnparseableTimestampsBySameKey() {
    val sessions =
        build(
            listOf(
                entry(""),
                entry("not-a-time"),
                entry("2026-12-05T21:45:00"),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(3, sessions.single().count)
  }

  /** 判据 9：会话按最近活动时间倒序；成员在会话内保持最新在前。 */
  @Test
  fun ordersSessionsByLatestActivity() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05T21:40:00", path = "/storage/emulated/0/Download/old.apk"),
                entry("2026-12-05T21:50:00", path = "/storage/emulated/0/Download/new.apk"),
                entry("2026-12-05T21:50:05", path = "/storage/emulated/0/Download/new.apk"),
            )
        )
    assertEquals(2, sessions.size)
    assertEquals("/storage/emulated/0/Download/new.apk", sessions.first().targetPath)
    assertEquals("2026-12-05T21:50:05", sessions.first().latestEntry.timestamp)
    assertEquals("2026-12-05T21:50:00", sessions.first().earliestEntry.timestamp)
    assertEquals("2026-12-05T21:40:00", sessions.last().latestEntry.timestamp)
  }

  /** 空列表直接返回空，不建任何会话。 */
  @Test
  fun returnsEmptyForEmptyInput() {
    assertTrue(build(emptyList()).isEmpty())
  }

  /**
   * 模块日志的真实时间戳是空格分隔（`2026-12-05 19:18:00`），不是 ISO 的 `T`。 解析必须兼容两种写法，否则归并判定与排序全部失效 （2026-12-05 模拟器实测
   * 402 条折叠为 402 组即源于此）。
   */
  @Test
  fun parsesSpaceSeparatedTimestamps() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05 21:45:50"),
                entry("2026-12-05 21:45:54"),
                entry("2026-12-05 21:45:59"),
                entry("2026-12-05 21:46:03"),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(4, sessions.single().count)
    assertEquals("21:45", sessions.single().earliestEntry.timeText)
    assertEquals("21:46", sessions.single().latestEntry.timeText)
  }

  /** `T` 分隔与空格分隔混排时仍按同一时间轴归并，不因格式差异各自成段。 */
  @Test
  fun keepsMixedTimestampFormatsInSameTimeline() {
    val sessions =
        build(
            listOf(
                entry("2026-12-05 21:45:00"),
                entry("2026-12-05T21:45:05"),
            )
        )
    assertEquals(1, sessions.size)
  }

  /** 逐字节相同的重复条目（典型：多线程同秒写同一文件）按同一归并键折成单会话； 会话键按构造唯一，不存在 LazyColumn 重复 key（2026-12-05 手机端闪退回归）。 */
  @Test
  fun identicalEntriesMergeIntoOneSession() {
    val sessions =
        build(
            listOf(
                entry(""),
                entry(""),
                entry("not-a-time"),
                entry("2026-12-05T21:45:00"),
                entry("2026-12-05T21:47:00"),
            )
        )
    assertEquals(1, sessions.size)
    assertEquals(5, sessions.single().count)
    val keys = sessions.map { it.contentKey() }
    assertEquals(keys.size, keys.toSet().size)
  }
}
