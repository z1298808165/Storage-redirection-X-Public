package org.srx.manager.data

import android.content.ContextWrapper
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppListSnapshotStoreTest {
  @get:Rule val cache = TemporaryFolder()

  private val store by lazy {
    AppListSnapshotStore(
        object : ContextWrapper(null) {
          override fun getCacheDir(): File = cache.root
        }
    )
  }

  private fun app(installed: Boolean) =
      InstalledApp(
          packageName = "com.example.app",
          label = "Example",
          isSystem = false,
          appInfo = null,
          profileEnabled = true,
          isInstalled = installed,
          userId = "10",
      )

  @Test
  fun snapshotKeepsSerialAndConfirmedEmptyList() = runBlocking {
    store.write("10", 88L, listOf(app(true)))
    assertTrue(store.read("10", 88L)!!.single().isInstalled)
    assertNull(store.read("10", 89L))
    assertNull(store.read("0", 88L))
    store.write("10", 88L, emptyList())
    assertEquals(emptyList<InstalledApp>(), store.read("10", 88L))
  }

  @Test
  fun rejectsLegacyAndOtherUserSnapshots() {
    val apps = listOf(app(false))
    val valid = AppListSnapshotCodec.encode("10", 88L, apps, 1L)
    assertEquals(
        "com.example.app",
        AppListSnapshotCodec.decode("10", 88L, valid)!!.single().packageName,
    )
    for (version in 1..2) {
      val stale = valid.replace("\"version\":3", "\"version\":$version")
      assertNull(AppListSnapshotCodec.decode("10", 88L, stale))
    }
  }
}
