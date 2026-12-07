package me.fakerqu.mediafileapi

import android.Manifest.permission.READ_MEDIA_IMAGES
import android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class SelectedPhotosTest {
  @Test
  fun grantsOnlyTheSelectedAlbumItem() {
    val inst = InstrumentationRegistry.getInstrumentation()
    val context = inst.targetContext
    val album = requireNotNull(InstrumentationRegistry.getArguments().getString("fixtureAlbum"))
    require(Regex("SrxAudit-[a-f0-9]{32}").matches(album))
    fun AccessibilityNodeInfo.named(vararg names: String) =
        text?.toString() in names || contentDescription?.toString() in names
    fun click(
        label: String,
        acceptDirectPicker: Boolean = false,
        match: (AccessibilityNodeInfo) -> Boolean,
    ) {
      val end = SystemClock.elapsedRealtime() + 15000
      val visible = mutableSetOf<String>()
      do {
        val root = inst.uiAutomation.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (
            acceptDirectPicker &&
                pkg in setOf("com.google.android.photopicker", "com.android.photopicker")
        )
            return
        if (
            root != null &&
                (pkg.endsWith(".permissioncontroller") ||
                    pkg.endsWith(".photopicker") ||
                    pkg.endsWith(".providers.media.module"))
        ) {
          visible.clear()
          visible.add(pkg)
          val pending = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
          val hits = mutableListOf<AccessibilityNodeInfo>()
          val dismiss = mutableListOf<AccessibilityNodeInfo>()
          var hasAccessNotice = false
          while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (node.isVisibleToUser && visible.size < 40) {
              visible.add(
                  listOfNotNull(node.viewIdResourceName, node.text, node.contentDescription)
                      .joinToString(":")
              )
            }
            if (
                node.isVisibleToUser &&
                    node.named("Manage the photos and videos ${context.packageName} has access to")
            )
                hasAccessNotice = true
            if (node.isVisibleToUser && (match(node) || node.named("Dismiss"))) {
              generateSequence(node) { it.parent }
                  .firstOrNull { it.isClickable && it.isEnabled }
                  ?.let { if (node.named("Dismiss")) dismiss.add(it) else hits.add(it) }
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let(pending::add)
          }
          if (
              hasAccessNotice &&
                  dismiss
                      .distinct()
                      .singleOrNull()
                      ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
          ) {
            SystemClock.sleep(100)
            continue
          }
          if (
              hits.distinct().singleOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ==
                  true
          )
              return
        }
        SystemClock.sleep(100)
      } while (SystemClock.elapsedRealtime() < end)
      error("No unique actionable picker control: $label; $visible")
    }
    ActivityScenario.launch(SelectedPhotosActivity::class.java).use { screen ->
      assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(READ_MEDIA_IMAGES))
      assertEquals(
          PackageManager.PERMISSION_DENIED,
          context.checkSelfPermission(READ_MEDIA_VISUAL_USER_SELECTED),
      )
      screen.onActivity { it.selectPhotos() }
      click("partial access", acceptDirectPicker = true) {
        it.viewIdResourceName?.endsWith(":id/permission_allow_selected_button") == true ||
            it.text?.toString() in setOf("Select photos", "Select photos and videos")
      }
      click("albums") { it.named("Albums", "Collections") }
      click("favorites:$album") {
        it.text?.toString() in setOf("Favorites", "Favourites", "收藏夹", "收藏") ||
            it.contentDescription?.toString()?.substringBefore(',')?.trim() in
                setOf("Favorites", "Favourites", "收藏夹", "收藏")
      }
      click("only image in fixture album") {
        it.viewIdResourceName?.endsWith(":id/icon_thumbnail") == true ||
            it.contentDescription?.startsWith("Photo taken") == true
      }
      click("confirm selection") {
        it.viewIdResourceName?.endsWith(":id/button_add") == true ||
            it.named("Done", "Allow", "Add", "Add (1)", "Allow (1)")
      }
      val end = SystemClock.elapsedRealtime() + 10000
      while (
          context.checkSelfPermission(READ_MEDIA_VISUAL_USER_SELECTED) !=
              PackageManager.PERMISSION_GRANTED
      ) {
        check(SystemClock.elapsedRealtime() < end) { "No partial media grant" }
        SystemClock.sleep(100)
      }
      assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(READ_MEDIA_IMAGES))
    }
  }
}
