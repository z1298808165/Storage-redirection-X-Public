package org.srx.manager.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.srx.manager.data.InstalledApp
import org.srx.manager.data.LogEntry

class LogsScreenAggregationTest {
  private fun entry(
      processPackage: String,
      packageName: String = processPackage,
      callerPackage: String = packageName,
      watchPackage: String = "",
      callerPid: Int? = null,
      path: String = "/storage/emulated/0/Download/第三方下载/1DMP/storage.redirect.x-v2.3.2-ci.7.zip",
      identifyMethod: String = "caller",
      eventRole: String = "request",
      source: String = "",
  ): LogEntry =
      LogEntry(
          timestamp = "2026-11-28 11:36:32",
          timeText = "11:36",
          processPackage = processPackage,
          callerPackage = callerPackage,
          packageName = packageName,
          label = packageName,
          operation = "open",
          action = "",
          path = path,
          ok = true,
          watchPackage = watchPackage,
          identifyMethod = identifyMethod,
          identifyReliability = "high",
          callerPid = callerPid,
          eventRole = eventRole,
          filterOperation = "open:write",
          source = source,
      )

  private fun appIndex(vararg packages: String): Map<Pair<String, String>, InstalledApp> =
      packages.associate {
        ("0" to it) to InstalledApp(packageName = it, label = it, isSystem = false, appInfo = null)
      }

  @Test
  fun sameSecondOpensFromDifferentPidsGetDistinctKeys() {
    // 同一秒内 IDM 的两个下载线程各开一个 fd：内容指纹相同（指纹不含 callerPid）。
    val entries = listOf(entry(IdmProcess, callerPid = 25851), entry(IdmProcess, callerPid = 25852))

    val keys = buildLogEntryKeys(entries)

    assertEquals(entries.size, keys.toSet().size)
    assertEquals(entries[0].contentKey(), keys[0])
    assertEquals("${entries[1].contentKey()}#1", keys[1])
  }

  @Test
  fun identicalEntriesGetDistinctKeys() {
    val entries = listOf(entry(IdmProcess, callerPid = 25851), entry(IdmProcess, callerPid = 25851))

    val keys = buildLogEntryKeys(entries)

    assertEquals(entries.size, keys.toSet().size)
    assertNotEquals(keys[0], keys[1])
  }

  @Test
  fun appendingNewerEntryKeepsExistingKeys() {
    val older = entry(IdmProcess, callerPid = 25851, path = "/storage/emulated/0/Download/a.zip")
    val latest = entry(IdmProcess, callerPid = 25852, path = "/storage/emulated/0/Download/b.zip")
    val before = buildLogEntryKeys(listOf(older))
    val after = buildLogEntryKeys(listOf(latest, older))

    assertEquals(listOf(before.single()), listOf(after[1]))
  }

  @Test
  fun subProcessRecordGroupsUnderItsApplication() {
    val apps = appIndex(IdmPackage, "com.android.providers.media.module")

    val groupKey = entry(IdmProcess, packageName = IdmPackage).aggregateGroupKey(apps, "0").second

    assertEquals(IdmPackage, groupKey)
  }

  @Test
  fun mainProcessAndSubProcessShareOneGroup() {
    val apps = appIndex(IdmPackage)
    val main = entry(IdmPackage).aggregateGroupKey(apps, "0").second
    val service = entry(IdmProcess).aggregateGroupKey(apps, "0").second

    assertEquals(main, service)
  }

  @Test
  fun callerPackageWinsWhenWriterPackageIsNotInstalled() {
    val apps = appIndex("com.example.editor")

    val groupKey =
        entry(
                "com.android.providers.media.module",
                packageName = "com.android.providers.media.module",
                callerPackage = "com.example.editor",
            )
            .aggregateGroupKey(apps, "0")
            .second

    assertEquals("com.example.editor", groupKey)
  }

  @Test
  fun identityWithoutInstalledAppKeepsItsOwnGroup() {
    val apps = appIndex(IdmPackage)
    val unattributed = entry("com.android.providers.media.module")

    val groupKey = unattributed.aggregateGroupKey(apps, "0").second

    assertEquals("com.android.providers.media.module", groupKey)
    assertNotEquals(IdmPackage, groupKey)
  }

  @Test
  fun blankIdentityUsesWriterPackage() {
    val apps = appIndex(IdmPackage)

    val groupKey =
        entry(processPackage = IdmProcess, packageName = "", callerPackage = "-")
            .aggregateGroupKey(apps, "0")
            .second

    assertEquals(IdmPackage, groupKey)
  }

  @Test
  fun ebpfUidObservationWithPackageNameIsAttributed() {
    // eBPF 后端的观察记录（uid→唯一包解析）必须显示真实来源应用，
    // 不能落进「文件系统观察」兜底（ishtar 日志里 QQ 记录的显示问题）。
    val attributed =
        entry(
            processPackage = "com.tencent.mobileqq",
            identifyMethod = "ebpf_uid",
            eventRole = "observation",
            source = "ebpf",
        )
    assertTrue(isAttributedFilesystemObservation(attributed))
  }

  @Test
  fun executorObservationNonPackageStaysUnattributed() {
    // executor 兜底的包名可能是原生身份（vold 无点、companion 名含空格），
    // 不具备包形态时仍按「文件系统观察」显示。
    val vold =
        entry(
            processPackage = "vold",
            identifyMethod = "executor",
            eventRole = "observation",
            source = "ebpf",
        )
    val companion =
        entry(
            processPackage = "zn-zygisk-companion64 storage.redirect.x",
            packageName = "zn-zygisk-companion64 storage.redirect.x",
            identifyMethod = "executor",
            eventRole = "observation",
            source = "ebpf",
        )
    assertFalse(isAttributedFilesystemObservation(vold))
    assertFalse(isAttributedFilesystemObservation(companion))
  }

  @Test
  fun executorObservationWithPackageNameIsAttributed() {
    // daemon 侧 executor 兜底已经过 uid==事件 uid 校验 + cmdline 解析，
    // 包形态的执行者（系统应用）应显示为对应应用。
    val attributed =
        entry(
            processPackage = "com.xiaomi.mirror",
            identifyMethod = "executor",
            eventRole = "observation",
            source = "ebpf",
        )
    assertTrue(isAttributedFilesystemObservation(attributed))
  }

  @Test
  fun mediaProviderEbppfObservationShowsWriterApp() {
    // eBPF 记录的包名是 uid→唯一包解析出的真实写盘者：媒体存储写 .thumbnails/.nomedia
    // 这类自身维护动作，直接显示「媒体存储」而不是「文件系统观察」。
    val mp =
        entry(
            processPackage = "com.android.providers.media.module",
            identifyMethod = "ebpf_uid",
            eventRole = "observation",
            source = "ebpf",
        )
    assertTrue(isAttributedFilesystemObservation(mp))
    // 旧链路（inotify/path_owner）的中间层代写仍维持拦截（issue #2 语义）。
    val legacy =
        entry(
            processPackage = "com.android.providers.media.module",
            identifyMethod = "owner_uid",
            eventRole = "observation",
            source = "fuse",
        )
    assertFalse(isAttributedFilesystemObservation(legacy))
  }

  private companion object {
    private const val IdmPackage = "idm.internet.download.manager.plus"
    private const val IdmProcess = "$IdmPackage:DownloadService"
  }
}
