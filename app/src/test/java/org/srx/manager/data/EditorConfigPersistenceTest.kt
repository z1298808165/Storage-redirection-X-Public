package org.srx.manager.data

import android.content.ContextWrapper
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

class EditorConfigPersistenceTest {
  @get:Rule val temp = TemporaryFolder()
  private val pkg = "com.example.editor"
  private val original =
      """{"users":{"0":{"enabled":false,"read_only_paths":["Download/owner"]},"10":{"enabled":true,"path_mappings":{"Download/A":"Download/B"}}},"future_option":42}"""

  private fun repository(): SrxRepository {
    assumeTrue(File("/bin/sh").canExecute())
    File(temp.root, "module/config/apps").mkdirs()
    val shell =
        RootShell(
            RootProcessStarter { args ->
              val command =
                  args
                      .last()
                      .replace(ModuleDir, File(temp.root, "module").path)
                      .replace("/data/local/tmp", temp.root.path)
              ProcessBuilder("/bin/sh", "-c", command).start()
            }
        )
    return SrxRepository(
        object : ContextWrapper(null) {
          override fun getCacheDir() = temp.root
        },
        shell,
    )
  }

  private fun row() =
      AppListSnapshotCodec.decode(
              "10",
              10L,
              """{"version":3,"user":"10","serial":10,"apps":[{"packageName":"$pkg","label":"Editor","configured":true,"enabled":true}]}""",
          )!!
          .single()

  @Test
  fun snapshotEditRoundTripsBothUsersAndUnknownFields() = runBlocking {
    val repo = repository()
    val apps = File(temp.root, "module/config/apps")
    val file = File(apps, "$pkg.json").apply { writeText(original) }
    val config = repo.readEditorConfig(row())
    val profile = config.users.getValue("10")
    assertEquals(mapOf("Download/A" to "Download/B"), profile.pathMappings)
    val updated = config.copy(users = config.users + ("10" to profile.copy(enabled = false)))
    assertEquals(updated, repo.saveEditorProfile(pkg, "10", updated.users.getValue("10")))
    assertEquals(updated, repo.readEditorConfig(row()))
    assertEquals(listOf("Download/owner"), updated.users.getValue("0").readOnlyPaths)
    assertTrue(file.readText().contains("future_option"))
  }

  @Test
  fun onlyConfirmedAbsenceCreatesADefaultProfile() = runBlocking {
    val repo = repository()
    val apps = File(temp.root, "module/config/apps")
    assertEquals(mapOf("10" to UserProfile(enabled = false)), repo.readEditorConfig(row()).users)
    val file = File(apps, "$pkg.json")
    for (text in listOf("", "{")) {
      file.writeText(text)
      assertThrows(IllegalArgumentException::class.java) {
        runBlocking { repo.readEditorConfig(row()) }
      }
      assertEquals(text, file.readText())
    }
    assertTrue(file.delete())
    assertTrue(file.mkdir())
    assertThrows(IOException::class.java) { runBlocking { repo.readEditorConfig(row()) } }
    Unit
  }

  @Test
  fun editorSavesPreserveOtherUsersAndUnknownFields() = runBlocking {
    val repo = repository()
    val file = File(temp.root, "module/config/apps/$pkg.json")
    file.writeText(original)
    val second = repo.readEditorConfig(row()).users.getValue("10")
    repo.saveEditorProfile(pkg, "0", UserProfile(enabled = true))
    val merged = repo.saveEditorProfile(pkg, "10", second.copy(enabled = false))
    assertTrue(merged.users.getValue("0").enabled)
    assertFalse(merged.users.getValue("10").enabled)
    assertTrue(file.readText().contains("future_option"))
  }
}
