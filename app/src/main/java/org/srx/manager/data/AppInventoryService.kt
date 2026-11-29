package org.srx.manager.data

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.UserManager
import com.topjohnwu.superuser.ipc.RootService
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.srx.manager.root.isSafePackageName

/** 在 RootService 中读取指定 Android 用户的 PackageManager 清单，并经可靠 pipe 返回结果。 */
class AppInventoryService : RootService() {
  private val writer = Executors.newSingleThreadExecutor()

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
      val label =
          try {
            info.loadLabel(pm).toString().ifBlank { name }
          } catch (_: android.content.res.Resources.NotFoundException) {
            name
          }
      entries[name] =
          PackageEntry(
              label,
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
