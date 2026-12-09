package org.srx.manager.data

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.UserManager
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.srx.manager.IconOverlayLogTag
import org.srx.manager.root.isSafePackageName

class AppInventoryService : RootService() {
  private val writer = Executors.newSingleThreadExecutor()

  private companion object {
    const val ROOT_COMMAND_TIMEOUT_SECONDS = 15L
  }

  /**
   * 让桌面重新读图标：结束桌面进程，由系统立刻拉起。**只在用户手动点「刷新桌面图标」时调用**： 自动重启会让主页在用户眼前闪一下（实测连改几次颜色还会把桌面连续重启到起不来），代价太大。
   *
   * 桌面把图标位图缓存在进程内存里，只对包级事件（安装/卸载/覆盖安装）或进程重启重读： PACKAGE_CHANGED、伪造的
   * PACKAGE_REPLACED、`install-existing`、MIUI 的 ICON_CHANGED 广播、 以及「换 activity-alias 让桌面重读」全都实测无效（换
   * alias 会重读，但读的是桌面里那份 已经缓存、未应用 RRO 的 Resources，得到的是兜底色）。代价是主页重绘一次。
   */
  private fun restartLauncherProcess(): Boolean =
      runSu(
              // 用 HOME 活动的实现包，不写死 com.miui.home，其它 ROM 同样适用。
              "p=\$(cmd package resolve-activity --brief -a android.intent.action.MAIN" +
                  " -c android.intent.category.HOME | tail -1 | cut -d/ -f1); " +
                  "[ -n \"\$p\" ] || exit 1; " +
                  "pids=\$(pidof \"\$p\") || exit 1; " +
                  "kill -9 \$pids",
              mergeError = true,
          )
          .first == 0

  /** 按 [IconOverlayResources] 的顺序读出实际解析到的四个颜色。 */
  private fun readIconColors(packageName: String): List<Int> =
      parseIconOverlayColors(
          runSu(buildIconOverlayLookupScript(packageName), mergeError = false).second
      )

  /**
   * 在 su 域执行一条命令，返回（退出码, 标准输出）。
   *
   * RootService 跑在 `u:r:ksu:s0` 域，这个域下直接 exec `/system/bin/cmd` 改不了 overlay（实测命令返回非 0、 overlay
   * 也没建）。再套一层 su 切到 `u:r:su:s0` 才生效——同样的命令用 adb root 手动跑是通过的。
   */
  private fun runSu(command: String, mergeError: Boolean): Pair<Int, String> =
      runCatching {
            // 用单引号包裹整条命令；命令内的单引号按 shell 规则写成 '\''（本函数的入参都是包名/资源名，实际不会出现）。
            val quoted = "'" + command.replace("'", "'\\''") + "'"
            val process =
                ProcessBuilder("/system/bin/sh", "-c", "su -c $quoted")
                    .redirectErrorStream(mergeError)
                    .start()
            if (!process.waitFor(ROOT_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
              process.destroyForcibly()
              process.waitFor(2, TimeUnit.SECONDS)
              Log.w(IconOverlayLogTag, "root shell 超时：${command.take(80)}")
              124 to ""
            } else {
              process.exitValue() to process.inputStream.bufferedReader().readText()
            }
          }
          .getOrDefault(-1 to "")

  private fun users(): List<UserIdentity> {
    HiddenApiBypass.addHiddenApiExemptions(
        "Landroid/os/UserManager;",
        "Landroid/content/pm/PackageManager;",
        "Landroid/app/ApplicationPackageManager;",
    )
    val manager = getSystemService(UserManager::class.java)
    val result = UserManager::class.java.getMethod("getAliveUsers").invoke(manager) as List<*>
    return result
        .map {
          val info = requireNotNull(it)
          val id = info.javaClass.getField("id").getInt(info)
          val serial = info.javaClass.getField("serialNumber").getInt(info).toLong()
          UserIdentity(id, serial)
        }
        .also {
          check(
              it.isNotEmpty() &&
                  it.all { user -> user.id >= 0 && user.serial >= 0 } &&
                  it.map { user -> user.id }.distinct().size == it.size
          ) {
            "用户清单无效"
          }
        }
  }

  /** 只包含目标 App 已安装且当前可解析的用户；OEM 克隆用户可能运行但并未安装目标包。 */
  private fun iconOverlayUserIds(packageName: String): IntArray =
      selectInstalledIconOverlayUsers(users().map { it.id }) { user ->
        lookup(packageManager, packageName, user) != null
      }

  private fun lookup(pm: PackageManager, name: String, user: Int): ApplicationInfo? =
      try {
        pm.javaClass
            .getMethod(
                "getApplicationInfoAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            .invoke(pm, name, 0, user) as ApplicationInfo
      } catch (error: InvocationTargetException) {
        if (error.cause is PackageManager.NameNotFoundException) null else throw error
      }

  private fun queryRows(
      userId: Int,
      expectedSerial: Long,
      names: Set<String>,
      all: Boolean,
  ): InventoryResult {
    val user =
        users().firstOrNull { it.id == userId && it.serial == expectedSerial }
            ?: error("用户 $userId 已变化或不存在")
    val pm = packageManager
    val entries = LinkedHashMap<String, PackageEntry>()
    fun add(info: ApplicationInfo) {
      val name = info.packageName
      check(
          isSafePackageName(name) &&
              name !in entries &&
              info.uid >= 0 &&
              info.uid / 100000 == user.id
      ) {
        "应用归属无效：$name"
      }
      // 标签不在这里解析：loadLabel 会为每个应用创建 Resources，把 APK 的资源页映射
      // 常驻进这个长期存活的 root 进程（实测模拟器 203 个包约 90MB，且 AssetManager
      // 缓存进程级持有、永不释放，还会累积已卸载 APK 的陈旧映射）。label 一律传包名，
      // 由主进程结合本地快照与 PackageManager 解析（见 SrxRepository.resolveAppLabel）。
      entries[name] =
          PackageEntry(
              name,
              info.flags and
                  (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
              info,
          )
    }
    if (all) {
      val apps =
          pm.javaClass
              .getMethod(
                  "getInstalledApplicationsAsUser",
                  Int::class.javaPrimitiveType,
                  Int::class.javaPrimitiveType,
              )
              .invoke(pm, 0, user.id) as List<*>
      apps.forEach { add(it as ApplicationInfo) }
    }
    for (name in names - entries.keys) {
      val info = lookup(pm, name, user.id) ?: continue
      check(info.packageName == name && !all) { "应用清单遗漏：$name" }
      add(info)
    }
    check(user in users()) { "用户 $userId 已删除或身份已变化" }
    return InventoryResult(user, entries)
  }

  override fun onBind(intent: Intent): IBinder =
      object : IAppInventory.Stub() {
        @Synchronized
        override fun applyIconOverlay(packageName: String, colors: IntArray): Boolean {
          if (colors.size != IconOverlayResources.size) return false
          if (!isSafePackageName(packageName)) return false
          val target = colors.toList()
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (
                !SrxPersistentIconOverlay.apply(
                    this@AppInventoryService,
                    packageName,
                    colors,
                    iconOverlayUserIds(packageName),
                )
            ) {
              return false
            }
          } else {
            if (readIconColors(packageName) == target) return true
            runSu(buildIconOverlayApplyScript(packageName, colors), mergeError = true)
          }
          // 写后校验：只有解析出来的颜色等于目标色才算成功，避免把临时 overlay 的退出码当成生效证据。
          val applied = readIconColors(packageName)
          if (applied != target) {
            Log.w(IconOverlayLogTag, "写入后颜色未生效：期望=$target 实际=$applied")
            return false
          }
          toggleIconRefreshComponent(packageManager, packageName)
          return true
        }

        override fun restartLauncher(): Boolean = restartLauncherProcess()

        override fun listUsers(): LongArray {
          val identity = Binder.clearCallingIdentity()
          return try {
            users().flatMap { listOf(it.id.toLong(), it.serial) }.toLongArray()
          } finally {
            Binder.restoreCallingIdentity(identity)
          }
        }

        override fun query(
            userId: Int,
            userSerial: Long,
            packages: Array<String>,
            all: Boolean,
        ): ParcelFileDescriptor {
          require(userId >= 0 && packages.all(::isSafePackageName))
          val pipes = ParcelFileDescriptor.createReliablePipe()
          submitInventoryWrite(writer, pipes[1]) { writePipe ->
            val result = queryRows(userId, userSerial, packages.toSet(), all)
            val output = DataOutputStream(FileOutputStream(writePipe.fileDescriptor).buffered())
            InventoryWire.write(output, result.user, result.packages)
            output.flush()
          }
          return pipes[0]
        }
      }

  override fun onDestroy() {
    writer.shutdownNow()
    super.onDestroy()
  }
}

internal fun submitInventoryWrite(
    executor: Executor,
    pipe: ParcelFileDescriptor,
    write: (ParcelFileDescriptor) -> Unit,
) {
  // 写入异常通过 reliable pipe 传给读取端；无论成功与否都关闭服务端描述符。
  val task = Runnable {
    try {
      write(pipe)
    } catch (error: Exception) {
      closeInventoryPipeWithError(pipe, error)
    } finally {
      closeInventoryPipe(pipe)
    }
  }
  try {
    executor.execute(task)
  } catch (error: RuntimeException) {
    closeInventoryPipeWithError(pipe, error)
    closeInventoryPipe(pipe)
  }
}

private fun closeInventoryPipeWithError(pipe: ParcelFileDescriptor, error: Exception) {
  try {
    pipe.closeWithError(error.cause?.message ?: error.message ?: "应用查询失败")
  } catch (_: IOException) {} catch (_: RuntimeException) {}
}

private fun closeInventoryPipe(pipe: ParcelFileDescriptor) {
  try {
    pipe.close()
  } catch (_: IOException) {} catch (_: RuntimeException) {}
}
