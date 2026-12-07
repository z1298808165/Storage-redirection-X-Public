package org.srx.manager.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 对配置写入做同包防抖与全局串行；合并尚未开始的同包保存，不取消已开始的写入。 */
internal class AppConfigWrites(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 350,
) {
  private val waiting = mutableMapOf<String, Job>()
  private val generations = mutableMapOf<String, Long>()
  private val stateLock = Any()
  private val writes = Mutex()

  /** 延迟保存；新一代请求会让该包尚未开始的旧任务跳过。 */
  fun schedule(pkg: String, action: suspend () -> Unit) {
    val generation =
        synchronized(stateLock) { ((generations[pkg] ?: 0) + 1).also { generations[pkg] = it } }
    lateinit var job: Job
    job =
        scope.launch(start = CoroutineStart.LAZY) {
          try {
            delay(debounceMs)
            writes.withLock {
              if (synchronized(stateLock) { generations[pkg] == generation }) action()
            }
          } finally {
            synchronized(stateLock) { if (waiting[pkg] === job) waiting.remove(pkg) }
          }
        }
    synchronized(stateLock) { waiting[pkg] = job }
    job.start()
  }

  /** 等待该包排队的保存结束，并等待共享写入锁释放。 */
  suspend fun await(pkg: String) {
    while (true) {
      val job = synchronized(stateLock) { waiting[pkg] } ?: break
      job.join()
    }
    writes.withLock {}
  }

  /** 使该包尚未开始的旧保存失效，并在共享写入锁内执行替换操作。 */
  suspend fun <T> replace(pkg: String, action: suspend () -> T): T {
    synchronized(stateLock) { generations[pkg] = (generations[pkg] ?: 0) + 1 }
    return writes.withLock { action() }
  }

  suspend fun <T> replacePackages(packages: Set<String>?, action: suspend () -> T): T {
    synchronized(stateLock) {
      generations.replaceAll { key, prior ->
        if (packages == null || key.substringBefore(':') in packages) prior + 1 else prior
      }
    }
    return writes.withLock { action() }
  }
}
