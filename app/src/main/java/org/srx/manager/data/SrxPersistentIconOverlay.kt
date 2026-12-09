package org.srx.manager.data

import android.content.Context
import android.os.Build
import android.util.Log
import android.util.TypedValue
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.srx.manager.IconOverlayLogTag

/**
 * 系统级持久 FabricatedOverlay。
 *
 * Android 14 起 OverlayManager 会把 FRRO 注册项持久化到设置，并在下次开机恢复；这不依赖广播、模块脚本或桌面进程重启。 事务以管理包为 owner 注册一条
 * overlay，再在同一事务里逐个启用给所有已安装管理 App 的现存用户。四条颜色资源共用一个 overlay，避免部分用户只拿到一半配色。
 */
/** 过滤出目标 App 已安装的用户；OEM 克隆用户可能运行，但目标包并未安装。 */
internal fun selectInstalledIconOverlayUsers(
    userIds: List<Int>,
    isInstalled: (Int) -> Boolean,
): IntArray {
  require(
      userIds.isNotEmpty() && userIds.all { it >= 0 } && userIds.distinct().size == userIds.size
  )
  return userIds.filter(isInstalled).toIntArray()
}

internal object SrxPersistentIconOverlay {
  internal const val OverlayName = "srx_theme_icon"

  private const val FabricatedOverlayClass = "android.content.om.FabricatedOverlay"
  private const val FabricatedOverlayBuilderClass = "android.content.om.FabricatedOverlay\$Builder"
  private const val TransactionBuilderClass =
      "android.content.om.OverlayManagerTransaction\$Builder"
  private const val OverlayIdentifierClass = "android.content.om.OverlayIdentifier"
  private const val OverlayManagerClass = "android.content.om.OverlayManager"
  private val ColorType = TypedValue.TYPE_INT_COLOR_ARGB8

  private data class FabricatedOverlayHandle(val value: Any, val type: Class<*>)

  /**
   * 原子注册并启用持久 FRRO。
   *
   * 注册与启用放在同一事务里：任一用户启用失败时系统会回滚整次事务，不会留下“已注册但未生效”的半成品状态。 owner 使用当前管理包名；正式包即
   * `org.srx.manager`，调试包沿用其实际包名，避免 UID 与包名不匹配。
   */
  fun apply(
      context: Context,
      packageName: String,
      colors: IntArray,
      userIds: IntArray,
  ): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
    if (colors.size != IconOverlayResources.size) return false
    if (userIds.isEmpty() || userIds.any { it < 0 } || userIds.distinct().size != userIds.size) {
      return false
    }
    return runCatching {
          // OverlayManagerTransaction 与 OverlayManager 在 SDK stub 中是隐藏 API，运行时改用反射调用。
          HiddenApiBypass.addHiddenApiExemptions("Landroid/content/om/")
          val overlay = buildOverlay(packageName, colors)
          val transaction = buildTransaction(packageName, overlay, userIds)
          commit(context, transaction)
          true
        }
        .getOrElse { error ->
          Log.e(
              IconOverlayLogTag,
              "写入系统级图标 FRRO 失败：owner=$packageName",
              rootCause(error),
          )
          false
        }
  }

  private fun buildOverlay(packageName: String, colors: IntArray): FabricatedOverlayHandle {
    val builderClass = Class.forName(FabricatedOverlayBuilderClass)
    val builder =
        builderClass
            .getConstructor(String::class.java, String::class.java, String::class.java)
            .newInstance(packageName, OverlayName, packageName)
    builderClass
        .getMethod("setTargetOverlayable", String::class.java)
        .invoke(builder, IconOverlayableName)
    val setResourceValue =
        builderClass.getMethod(
            "setResourceValue",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
    IconOverlayResources.forEachIndexed { index, (resource, _) ->
      setResourceValue.invoke(
          builder,
          "$packageName:color/$resource",
          ColorType,
          colors[index],
          null,
      )
    }
    val overlay = requireNotNull(builderClass.getMethod("build").invoke(builder)) { "构造 FRRO 失败" }
    return FabricatedOverlayHandle(overlay, Class.forName(FabricatedOverlayClass))
  }

  private fun buildTransaction(
      packageName: String,
      overlay: FabricatedOverlayHandle,
      userIds: IntArray,
  ): Any {
    val identifierClass = Class.forName(OverlayIdentifierClass)
    val identifier =
        identifierClass
            .getConstructor(String::class.java, String::class.java)
            .newInstance(packageName, OverlayName)
    val transactionBuilderClass = Class.forName(TransactionBuilderClass)
    val transactionBuilder = transactionBuilderClass.getConstructor().newInstance()
    transactionBuilderClass
        .getMethod("registerFabricatedOverlay", overlay.type)
        .invoke(transactionBuilder, overlay.value)
    val setEnabled =
        transactionBuilderClass.getMethod(
            "setEnabled",
            identifierClass,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    // AOSP 不接受 USER_ALL 作为 enable 目标；逐用户写入后仍由同一事务原子提交。
    userIds.forEach { userId -> setEnabled.invoke(transactionBuilder, identifier, true, userId) }
    return requireNotNull(transactionBuilderClass.getMethod("build").invoke(transactionBuilder)) {
      "构造 overlay 事务失败"
    }
  }

  private fun commit(context: Context, transaction: Any) {
    val managerClass = Class.forName(OverlayManagerClass)
    val manager =
        managerClass.getConstructor(Context::class.java).newInstance(context.applicationContext)
    managerClass.getMethod("commit", transaction.javaClass).invoke(manager, transaction)
  }

  private fun rootCause(error: Throwable): Throwable {
    var current = error
    while (current.cause != null && current.cause !== current) current = current.cause!!
    return current
  }
}
