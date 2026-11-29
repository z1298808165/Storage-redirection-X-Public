package org.srx.manager.data

import android.content.pm.ApplicationInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.srx.manager.root.isSafePackageName

/** 单个包在指定 Android 用户下的显示信息与 PackageManager 元数据。 */
internal data class PackageEntry(val label: String, val system: Boolean, val info: ApplicationInfo)

/** 用户 ID 与 serial 共同标识一次 Android 用户身份。 */
internal data class UserIdentity(val id: Int, val serial: Long)

internal data class InventoryResult(val user: UserIdentity, val packages: Map<String, PackageEntry>)

/** 将 Binder 返回的扁平 ID/serial 数组还原为用户列表，并拒绝不完整或重复身份。 */
internal fun parseUserIdentities(values: LongArray): List<UserIdentity> {
  if (values.isEmpty() || values.size % 2 != 0) throw IOException("用户清单格式无效")
  return values
      .asList()
      .chunked(2)
      .map { (id, serial) ->
        if (id !in 0..Int.MAX_VALUE || serial < 0) throw IOException("用户身份无效")
        UserIdentity(id.toInt(), serial)
      }
      .also { users ->
        if (users.map { it.id }.distinct().size != users.size) throw IOException("用户清单包含重复 ID")
      }
}

/** 按 Android 用户读取应用清单的边界；实现可替换以测试查询与失败路径。 */
internal interface PackageInventory {
  fun close() {}

  suspend fun listUsers(): List<UserIdentity>

  suspend fun query(user: UserIdentity, names: Set<String>, all: Boolean): InventoryResult
}

/**
 * 经 pipe 传输应用清单的内部协议。
 *
 * 记录以用户 ID、serial、条数开头，以结束标记及 EOF 结束；缺项或尾随数据都使整份清单失败。
 */
internal object InventoryWire {
  private const val End = 0x53525831
  private const val MaxRow = 1024 * 1024

  /** 写入一份用户身份固定、记录数先行且带结束标记的清单。 */
  fun write(out: DataOutputStream, user: UserIdentity, rows: Map<String, PackageEntry>) {
    out.writeInt(user.id)
    out.writeLong(user.serial)
    out.writeInt(rows.size)
    for ((name, row) in rows) {
      val parcel = android.os.Parcel.obtain()
      val bytes =
          try {
            row.info.writeToParcel(parcel, 0)
            parcel.marshall()
          } finally {
            parcel.recycle()
          }
      out.writeUTF(name)
      out.writeUTF(row.label)
      out.writeBoolean(row.system)
      out.writeInt(bytes.size)
      out.write(bytes)
    }
    out.writeInt(End)
  }

  /** 读取并校验清单身份、记录边界、结束标记及 EOF。 */
  fun read(input: DataInputStream, user: UserIdentity): InventoryResult {
    if (input.readInt() != user.id || input.readLong() != user.serial) throw IOException("用户身份已变化")
    val count = input.readInt()
    if (count !in 0..100000) throw IOException("应用清单长度无效")
    val rows = LinkedHashMap<String, PackageEntry>()
    repeat(count) {
      val name = input.readUTF()
      val label = input.readUTF()
      val system = input.readBoolean()
      val size = input.readInt()
      if (!isSafePackageName(name) || rows.containsKey(name) || size !in 1..MaxRow)
          throw IOException("应用记录无效")
      val bytes = ByteArray(size).also(input::readFully)
      val parcel = android.os.Parcel.obtain()
      val info =
          try {
            parcel.unmarshall(bytes, 0, size)
            parcel.setDataPosition(0)
            ApplicationInfo.CREATOR.createFromParcel(parcel)
          } catch (error: RuntimeException) {
            throw IOException("应用元数据无效", error)
          } finally {
            parcel.recycle()
          }
      if (info.packageName != name || info.uid < 0 || info.uid / 100000 != user.id)
          throw IOException("应用归属错误：$name")
      rows[name] = PackageEntry(label, system, info)
    }
    if (input.readInt() != End || input.read() != -1) throw IOException("应用清单不完整")
    return InventoryResult(user, rows)
  }
}
