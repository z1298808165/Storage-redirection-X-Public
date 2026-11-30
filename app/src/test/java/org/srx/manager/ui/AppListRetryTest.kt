package org.srx.manager.ui

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 应用列表重试判据：只有"这一次没读到"的失败才重试，逻辑错误与页面取消不重试。 */
class AppListRetryTest {
  @Test
  fun ioFailuresAreRetried() {
    assertTrue(isTransientAppListError(IOException("连接应用查询服务超时（30000ms）")))
    assertTrue(isTransientAppListError(IOException("读取应用清单超时")))
    assertTrue(isTransientAppListError(SocketTimeoutException("pipe")))
    assertTrue(isTransientAppListError(IOException("读取应用配置失败 (124) 命令执行超时")))
  }

  @Test
  fun serviceInvariantFailuresAreRetried() {
    // 服务端 check() 失败（应用正在安装卸载、用户清单刚好在变）重读一次通常就正常。
    assertTrue(isTransientAppListError(IllegalStateException("用户清单无效")))
    assertTrue(isTransientAppListError(IllegalStateException("应用归属无效：com.example")))
  }

  @Test
  fun wrappedCauseKeepsTransientClassification() {
    // 服务端异常经 Binder 回来可能被包一层，真正的类型在 cause 里。
    assertTrue(isTransientAppListError(RuntimeException(IOException("pipe 被打断"))))
  }

  @Test
  fun cancellationIsNeverRetried() {
    // CancellationException 是 IllegalStateException 的子类，必须单独排除：
    // 否则切页/切用户取消掉的加载会被当成瞬时失败重试。
    assertFalse(isTransientAppListError(CancellationException("页面已离开")))
    // 被包一层时同样不能重试：真链路上取消未必在最外层。
    assertFalse(isTransientAppListError(RuntimeException(CancellationException("页面已离开"))))
  }

  @Test
  fun programmingErrorsAreNotRetried() {
    assertFalse(isTransientAppListError(IllegalArgumentException("无效的用户 ID")))
    assertFalse(isTransientAppListError(NullPointerException()))
  }

  @Test
  fun retryDelayFollowsConfiguredBudget() {
    assertEquals(400L, appListRetryDelayMs(failures = 0, elapsedMs = 0))
    assertEquals(1_200L, appListRetryDelayMs(failures = 1, elapsedMs = 0))
    // 次数用完：数组长度就是重试上限。
    assertNull(appListRetryDelayMs(failures = 2, elapsedMs = 0))
    // 负值不该越界（数组取值走 getOrNull）。
    assertNull(appListRetryDelayMs(failures = -1, elapsedMs = 0))
  }

  @Test
  fun slowAttemptsAreNotRetried() {
    assertEquals(400L, appListRetryDelayMs(failures = 0, elapsedMs = 5_000))
    assertNull(appListRetryDelayMs(failures = 0, elapsedMs = 5_001))
  }
}
