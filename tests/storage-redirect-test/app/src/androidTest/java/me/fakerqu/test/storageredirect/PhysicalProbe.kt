package me.fakerqu.test.storageredirect

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry

internal fun physicalProbe(script: String): List<String> {
  val pipes =
      InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("su 0 sh")
  return ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { reader ->
    ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use { writer ->
      writer.write("( set -e; $script\n) 2>&1; printf '\\nprobe_status=%d\\n' \"\$?\"\n")
    }
    val lines = reader.readLines()
    check(lines.lastOrNull() == "probe_status=0") { "物理文件探测失败：$lines" }
    lines.dropLast(1).filter { it.isNotEmpty() }
  }
}
