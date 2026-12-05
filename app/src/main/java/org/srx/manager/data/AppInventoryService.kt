package org.srx.manager.data

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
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
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.srx.manager.IconOverlayLogTag
import org.srx.manager.root.isSafePackageName

/**
 * 图标配色资源与它对应的 overlay 名。
 *
 * 合成一个列表而不是两个平行数组：两者必须一一对应，拆成两份时任何一边增删都会静默错位。 顺序同时是 `colors` 数组的顺序（tile / bar / dot_top /
 * dot_bottom），改动要同步 [SrxIconPalette]。
 */
private val ICON_OVERLAYS =
    listOf(
        "ic_tile" to "srx_icon_tile",
        "ic_bar" to "srx_icon_bar",
        "ic_dot_top" to "srx_icon_top",
        "ic_dot_bottom" to "srx_icon_bottom",
    )

private val ICON_OVERLAY_OWNERS = listOf("com.android.shell", "android", "root")

/**
 * `cmd overlay fabricate` 命令行里的 CONFIG 参数（配置位掩码）。
 *
 * 取 AOSP 示例里的通用值 `0x1c`：覆盖对所有配置生效，深色模式与不同密度下都不会退回兜底色。 改这个值必须重新验证浅色/深色与各密度下的实际取图结果——位掩码写错时 `cmd
 * overlay lookup` 仍然返回新色， 只有真正去取图标时才看得出来。
 */
private const val OVERLAY_CONFIG_FLAGS = "0x1c"

class AppInventoryService : RootService() {
  private val writer = Executors.newSingleThreadExecutor()

  /**
   * 用 fabricated RRO 改写目标包图标的 4 个颜色。
   *
   * 这条链路比在应用进程里裸调 su 可靠：RootService 本来就跑在 root 域， `/system/bin/cmd` 能正常执行。 一个 overlay
   * 名只能承载一个资源，同名重发是整条替换，正好用来做改色。
   *
   * 全部命令拼成**一条** su 脚本执行：每条命令单独 spawn 一次 `su` 都要 fork + 提权， 4 个资源 × 2~3
   * 条就是十几次，桌面图标要等一秒多才变；合成一条只有一次进程开销。 同一个 overlay 名可以重复 enable（已启用时返回 0），所以不需要先判断状态。
   */
  private fun writeIconOverlay(packageName: String, colors: IntArray) {
    val script = buildString {
      ICON_OVERLAYS.forEachIndexed { index, (resource, name) ->
        val argb = String.format("0x%08X", colors[index])
        append("/system/bin/cmd overlay fabricate --target-name ThemeIcon --target ")
        append(packageName)
        append(" --name ")
        append(name)
        append(' ')
        append(packageName)
        append(":color/")
        append(resource)
        append(' ')
        append(OVERLAY_CONFIG_FLAGS)
        append(' ')
        append(argb)
        append("; ")
        // 不 disable：实测只 fabricate 就会立即改变解析值（lookup 立刻返回新色），
        // 而 disable→enable 会让**目标包自身**的资源被判定失效，正在运行的界面会跟着重建——
        // 那正是"改完色回到 APP 一直闪"的来源。enable 保留只是为了把被系统禁用/清掉的 overlay 重新挂上。
        // 归属包随调用者 uid 变化（shell / android / root 都见过），用 || 链在一次 shell 里逐个回退。
        append(
            ICON_OVERLAY_OWNERS.joinToString(" || ") {
              "/system/bin/cmd overlay enable --user 0 $it:$name"
            }
        )
        append("; ")
      }
    }
    runSu(script, mergeError = true)
  }

  /**
   * 切一次 activity-alias，让包管理器发一次 PACKAGE_CHANGED（AOSP 系桌面据此重读图标）。
   *
   * 实测 MIUI 桌面不理会这个通知，所以它只是「便宜的先试一下」，真正生效的是重启桌面进程 （见
   * [restartLauncherProcess]）。按当前状态取反，保证每次都是一次真实状态变化。
   */
  private fun refreshLauncherIcon(packageName: String) {
    runCatching {
      val pm = getSystemService(PackageManager::class.java) ?: return
      val component = ComponentName(packageName, "$packageName.IconRefresh")
      val enabled =
          pm.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
      pm.setComponentEnabledSetting(
          component,
          if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
          } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
          },
          PackageManager.DONT_KILL_APP,
      )
    }
  }

  /**
   * 让桌面重新读图标：结束桌面进程，由系统立刻拉起。**只在用户手动点「刷新桌面图标」时调用**： 自动重启会让主页在用户眼前闪一下（实测连改几次颜色还会把桌面连续重启到起不来），代价太大。
   *
   * 桌面把图标位图缓存在进程内存里，只对包级事件（安装/卸载/覆盖安装）或进程重启重读： PACKAGE_CHANGED、伪造的
   * PACKAGE_REPLACED、`install-existing`、MIUI 的 ICON_CHANGED 广播、 以及「换 activity-alias 让桌面重读」全都实测无效（换
   * alias 会重读，但读的是桌面里那份 已经缓存、未应用 RRO 的 Resources，得到的是兜底色）。代价是主页重绘一次。
   */
  private fun restartLauncherProcess() {
    runSu(
        // 用 HOME 活动的实现包，不写死 com.miui.home，其它 ROM 同样适用。
        "p=\$(cmd package resolve-activity --brief -a android.intent.action.MAIN" +
            " -c android.intent.category.HOME | tail -1 | cut -d/ -f1); " +
            "kill -9 \$(pidof \$p) 2>/dev/null; true",
        mergeError = true,
    )
  }

  /** 按 [ICON_OVERLAYS] 的顺序读出实际解析到的 4 个颜色；同样只用一次 su，读不到按 0 处理。 */
  private fun readIconColors(packageName: String): List<Int> {
    val script =
        ICON_OVERLAYS.joinToString("; ") { (resource, _) ->
          "/system/bin/cmd overlay lookup $packageName $packageName:color/$resource"
        }
    val lines = runSu(script, mergeError = false).second.trim().lines()
    return ICON_OVERLAYS.indices.map { index ->
      lines.getOrNull(index)?.trim()?.removePrefix("#")?.toLongOrNull(16)?.toInt() ?: 0
    }
  }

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
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor() to output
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
        override fun applyIconOverlay(packageName: String, colors: IntArray): Boolean {
          if (colors.size != ICON_OVERLAYS.size) return false
          if (!isSafePackageName(packageName)) return false
          val target = colors.toList()
          // 先读现状：已经一致就什么都不做，避免无谓地改写 overlay 触发进程重建。
          // 顺带把"桌面残留一个旧颜色"这种状态纠正过来。
          if (readIconColors(packageName) == target) return true
          writeIconOverlay(packageName, colors)
          // 写后校验：`cmd overlay enable` 的退出码是 0 不代表资源真的换成新色（归属包猜错、
          // overlay 没启用时同样是 0）。只有「解析出来的颜色 == 目标色」才算成功——否则调用方
          // 会把它记成已同步，本进程内再也不重试，表现就是"过了很久图标也不变"。
          val applied = readIconColors(packageName)
          if (applied != target) {
            Log.w(IconOverlayLogTag, "写入后颜色未生效：期望=$target 实际=$applied")
            return false
          }
          refreshLauncherIcon(packageName)
          return true
        }

        override fun restartLauncher() {
          restartLauncherProcess()
        }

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
