package org.srx.manager.data

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.srx.manager.root.RootProcessStarter
import org.srx.manager.root.RootShell

class AppListRefreshTest {
  @get:Rule val temp = TemporaryFolder()

  @Test
  fun failedRefreshKeepsLastConfirmedSnapshot() = runBlocking {
    assumeTrue(File("/bin/sh").canExecute())
    val pkg = "com.example.ten"
    val moduleDir = File(temp.root, "module").apply { mkdirs() }
    val configDir = File(moduleDir, "config").apply { mkdirs() }
    val folder = File(configDir, "apps").apply { mkdirs() }
    val file =
        File(folder, "$pkg.json").apply { writeText("""{"users":{"10":{"enabled":true}}}""") }
    val context =
        object : ContextWrapper(null) {
          override fun getCacheDir() = temp.root

          override fun getPackageName() = "org.srx.manager"
        }
    val shell =
        RootShell(
            RootProcessStarter { args ->
              val command =
                  args
                      .last()
                      .replace(ModuleDir, moduleDir.path)
                      .replace("/data/local/tmp", temp.root.path)
              ProcessBuilder("/bin/sh", "-c", command).start()
            }
        )
    var failure: String? = "service disconnected"
    var resultUser: UserIdentity? = null
    var installed = true
    val calls = mutableListOf<Pair<Set<String>, Boolean>>()
    val inventory =
        object : PackageInventory {
          override suspend fun listUsers() = listOf(UserIdentity(0, 0L), UserIdentity(10, 10L))

          override suspend fun query(
              user: UserIdentity,
              names: Set<String>,
              all: Boolean,
          ): InventoryResult {
            assertEquals(10, user.id)
            calls.add(names to all)
            failure?.let { throw IOException(it) }
            return InventoryResult(
                resultUser ?: user,
                if (installed)
                    mapOf(
                        pkg to
                            PackageEntry(
                                "Example",
                                false,
                                ApplicationInfo().apply {
                                  packageName = pkg
                                  uid = 1010001
                                },
                            )
                    )
                else emptyMap(),
            )
          }
        }
    val repo = SrxRepository(context, shell, inventory)
    assertThrows(IOException::class.java) { runBlocking { repo.loadInstalledApps("10") } }
    assertNull(repo.readCachedAppList("10", 10L))
    failure = null
    assertTrue(repo.loadInstalledApps("10").single().isEnabled)
    val snapshot = File(temp.root, "app_list/user_10.json")
    val old = snapshot.readBytes()
    for (reason in
        listOf(
            "user removed",
            "pipe truncated",
            "service disconnected",
            "inventory omitted an installed package",
        )) {
      failure = reason
      assertThrows(IOException::class.java) { runBlocking { repo.loadInstalledApps("10") } }
      assertArrayEquals(old, snapshot.readBytes())
      assertTrue(repo.readCachedAppList("10", 10L)!!.single().isInstalled)
    }
    assertNull(repo.readCachedAppList("0", 0L))
    failure = null
    val queryCount = calls.size
    assertThrows(IOException::class.java) {
      runBlocking { repo.loadInstalledApps("10", identity = UserIdentity(0, 0L)) }
    }
    assertEquals(queryCount, calls.size)
    resultUser = UserIdentity(0, 0L)
    assertThrows(IOException::class.java) { runBlocking { repo.loadInstalledApps("10") } }
    assertArrayEquals(old, snapshot.readBytes())
    assertTrue(repo.readCachedAppList("10", 10L)!!.single().isInstalled)
    assertThrows(IOException::class.java) {
      runBlocking { repo.loadInstalledAppsForPackages(setOf(pkg), "10") }
    }
    val queryCountBeforeInvalidUser = calls.size
    assertThrows(IOException::class.java) {
      runBlocking { repo.loadInstalledAppsForPackages(setOf(pkg), "10x") }
    }
    assertEquals(queryCountBeforeInvalidUser, calls.size)
    resultUser = null
    installed = false
    assertTrue(repo.loadInstalledApps("10").single().isMissing)
    assertEquals(setOf(pkg) to true, calls.last())
    assertTrue(repo.loadInstalledAppsForPackages(setOf(pkg), "10").single().isMissing)
    assertEquals(setOf(pkg) to false, calls.last())
    installed = true
    assertTrue(repo.loadInstalledApps("10").single().isEnabled)
    val valid = snapshot.readBytes()
    file.writeText("{")
    assertThrows(IOException::class.java) { runBlocking { repo.loadInstalledApps("10", true) } }
    assertArrayEquals(valid, snapshot.readBytes())
    assertTrue(file.delete())
    installed = false
    assertTrue(repo.loadInstalledApps("10", true).isEmpty())
    assertEquals(emptyList<InstalledApp>(), repo.readCachedAppList("10", 10L))
  }
}
