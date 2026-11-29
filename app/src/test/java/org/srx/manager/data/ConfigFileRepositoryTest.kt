package org.srx.manager.data

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.srx.manager.root.ShellResult

class ConfigFileRepositoryTest {
  @Test
  fun refusesToReplaceAnAppConfigWhenReadingItFails() = runBlocking {
    val shell = CapturingShell(ShellResult(1, "", "permission denied"))
    val repository = ConfigFileRepository(RootFileStore(shell)) {}

    assertThrows(IOException::class.java) {
      runBlocking { repository.write("$AppsDir/com.example.app.json", "{\"users\":{}}") }
    }
    assertEquals(1, shell.invocations.size)
    assertTrue(shell.invocations.single().command.contains("permission denied").not())
  }
}
