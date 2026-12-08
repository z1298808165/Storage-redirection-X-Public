package org.srx.manager.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 解析 `.ebpf_state` 首行里的 `reason=` 短语：界面靠它区分"内核不支持"与"探针残留"。 */
class MonitorBackendReasonTest {
  @Test
  fun parsesReasonFromUnavailableLine() {
    assertEquals(
        "stale_probes",
        parseMonitorBackendReason("unavailable reason=stale_probes attempts=3"),
    )
    assertEquals("errno_17", parseMonitorBackendReason("unavailable reason=errno_17 attempts=3"))
    assertEquals("no_tracefs", parseMonitorBackendReason("unavailable reason=no_tracefs"))
  }

  @Test
  fun parsesReasonFromStoppedLine() {
    assertEquals("config_switch", parseMonitorBackendReason("stopped reason=config_switch"))
    assertEquals("thread_exit", parseMonitorBackendReason("stopped reason=thread_exit hooks=18"))
  }

  @Test
  fun returnsEmptyWhenReasonAbsent() {
    assertEquals("", parseMonitorBackendReason("ok hooks=18 critical=5/5 attempts=1"))
    assertEquals("", parseMonitorBackendReason("degraded hooks=16 critical=4/5 attempts=2"))
    // hooks=/critical= 也是 kv 字段，但只有 reason= 才是失败原因，不能误取。
    assertEquals("", parseMonitorBackendReason("stopped hooks=18"))
    assertEquals("", parseMonitorBackendReason(""))
  }

  @Test
  fun ignoresTrailingTokens() {
    // 值本身是单短语：后面若还有别的字段，必须只取 reason= 那一段。
    assertEquals("config_switch", parseMonitorBackendReason("stopped reason=config_switch extra=1"))
  }
}
