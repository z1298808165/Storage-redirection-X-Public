package org.srx.manager.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.srx.manager.data.EbpfMonitorState

/**
 * 「实际生效」状态行文案的回归守卫。
 *
 * 现场现象（2026-12-08 真机）：切到 eBPF 的瞬间先显示"已回退 inotify（内核不支持 kprobe）"，几秒后又变成"实际生效：eBPF"。根因是状态文件此刻还是上一会话写的
 * `stopped reason=config_switch`，而旧实现把所有非 running 一律说成内核不支持。 这里钉住：只有 `no_tracefs`
 * 才允许把原因归给内核，其余（正在启动、探针残留、 具体 errno、线程退出）都必须如实描述。
 */
class MonitorBackendStatusTextTest {
  private fun state(
      running: Boolean,
      degraded: Boolean = false,
      detail: String = "",
      reason: String = "",
  ) = EbpfMonitorState(running = running, degraded = degraded, detail = detail, reason = reason)

  @Test
  fun missingStateIsUnknown() {
    val status = monitorBackendStatusText(null)
    assertEquals(MonitorBackendSeverity.Unknown, status.severity)
    assertTrue(status.text.contains("未知"))
  }

  @Test
  fun runningStateIsHealthy() {
    val status =
        monitorBackendStatusText(state(true, detail = "ok hooks=18 critical=5/5 attempts=1"))
    assertEquals(MonitorBackendSeverity.Healthy, status.severity)
    assertEquals("实际生效：eBPF", status.text)
  }

  @Test
  fun degradedStateWarnsAboutMissingHooks() {
    val status = monitorBackendStatusText(state(true, degraded = true))
    assertEquals(MonitorBackendSeverity.Degraded, status.severity)
    assertTrue(status.text.contains("可能不全"))
  }

  @Test
  fun configSwitchIsStartingNotUnsupported() {
    val status = monitorBackendStatusText(state(false, detail = "stopped reason=config_switch"))
    assertEquals(MonitorBackendSeverity.Starting, status.severity)
    assertTrue(status.text.contains("启动中"))
    assertFalse(status.text.contains("不支持"))
    assertFalse(status.text.contains("已回退"))
  }

  @Test
  fun onlyNoTracefsBlamesTheKernel() {
    val unsupported = monitorBackendStatusText(state(false, reason = "no_tracefs"))
    assertEquals(MonitorBackendSeverity.Fallback, unsupported.severity)
    assertTrue(unsupported.text.contains("tracefs"))
    // 其余回退原因都不得把锅甩给内核能力。
    listOf("stale_probes", "errno_17", "thread_exit", "", "something_new").forEach { reason ->
      val status = monitorBackendStatusText(state(false, detail = "x", reason = reason))
      assertEquals(MonitorBackendSeverity.Fallback, status.severity)
      assertFalse("reason=$reason 不应被描述成内核不支持", status.text.contains("不支持"))
    }
  }

  @Test
  fun staleProbesTellsUserToRetry() {
    val status = monitorBackendStatusText(state(false, reason = "stale_probes"))
    assertTrue(status.text.contains("残留"))
    assertTrue(status.text.contains("再试"))
  }

  @Test
  fun errnoIsShownForFieldDiagnosis() {
    val status = monitorBackendStatusText(state(false, reason = "errno_17"))
    assertTrue(status.text.contains("errno=17"))
  }

  @Test
  fun threadExitIsDistinguishedFromConfigSwitch() {
    val status = monitorBackendStatusText(state(false, reason = "thread_exit"))
    assertTrue(status.text.contains("采集线程"))
    assertEquals(MonitorBackendSeverity.Fallback, status.severity)
  }

  @Test
  fun unknownReasonFallsBackToRawDetail() {
    val status = monitorBackendStatusText(state(false, detail = "unavailable reason=? attempts=3"))
    assertTrue(status.text.contains("unavailable reason=? attempts=3"))
  }
}
