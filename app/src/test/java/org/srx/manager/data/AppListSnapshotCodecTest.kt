package org.srx.manager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListSnapshotCodecTest {
  private fun sampleApps() =
      listOf(
          InstalledApp(
              packageName = "com.example.enabled",
              label = "已启用",
              isSystem = false,
              appInfo = null,
              profileEnabled = true,
              isInstalled = true,
              userId = "999",
          ),
          InstalledApp(
              packageName = "com.example.disabled",
              label = "已配置未启用",
              isSystem = false,
              appInfo = null,
              profileEnabled = false,
              isInstalled = true,
              userId = "999",
          ),
          InstalledApp(
              packageName = "com.example.plain",
              label = "未配置",
              isSystem = true,
              appInfo = null,
              isInstalled = true,
              userId = "999",
          ),
      )

  @Test
  fun roundTripKeepsRenderStateWithoutConfigContent() {
    val encoded = AppListSnapshotCodec.encode("999", 999L, sampleApps(), 1_700_000_000_000L)
    val decoded = AppListSnapshotCodec.decode("999", 999L, encoded) ?: error("decode failed")

    assertEquals(3, decoded.size)
    val enabled = decoded.first { it.packageName == "com.example.enabled" }
    assertTrue(enabled.isEnabled)
    assertTrue(enabled.isConfigured)
    assertTrue(!decoded.first { it.packageName == "com.example.disabled" }.isEnabled)
    val plain = decoded.first { it.packageName == "com.example.plain" }
    assertTrue(plain.isSystem)
    assertTrue(!plain.isConfigured)
    assertEquals(true, enabled.profileEnabled)
    assertNull(enabled.javaClass.declaredFields.firstOrNull { it.name == "config" })
  }

  @Test
  fun decodeRejectsOtherUser() {
    val encoded = AppListSnapshotCodec.encode("999", 999L, sampleApps(), 0L)

    assertNull(AppListSnapshotCodec.decode("0", 0L, encoded))
    assertNull(AppListSnapshotCodec.decode("999", 998L, encoded))
  }

  @Test
  fun decodeRejectsUnconfirmedInventory() {
    val fields =
        """"user":"0","serial":0,"apps":[{"packageName":"com.example.app","label":"App","configured":true,"installed":false}]"""
    for (version in listOf("", "\"version\":1,", "\"version\":2,", "\"version\":9,")) {
      assertNull(AppListSnapshotCodec.decode("0", 0L, "{$version$fields}"))
    }
  }

  @Test
  fun decodeDropsUnsafePackageNames() {
    val encoded =
        AppListSnapshotCodec.encode(
            "0",
            0L,
            listOf(
                InstalledApp(
                    packageName = "com.example.ok",
                    label = "ok",
                    isSystem = false,
                    appInfo = null,
                    userId = "0",
                )
            ),
            0L,
        )

    val decoded = AppListSnapshotCodec.decode("0", 0L, encoded) ?: error("decode failed")
    assertEquals(listOf("com.example.ok"), decoded.map { it.packageName })
    assertNull(AppListSnapshotCodec.decode("0;rm", 0L, encoded))
  }

  @Test
  fun decodeToleratesCorruptedPayload() {
    assertNull(AppListSnapshotCodec.decode("0", 0L, "not-json"))
  }
}
