package org.srx.manager.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SrxIconOverlayScriptTest {
  @Test
  fun parseColorsPreservesOrder() {
    val parsed =
        parseIconOverlayColors(
            """
            #ff001122
            #fffefcf8
            #ff334455
            """
        )

    assertEquals(listOf(0xff001122.toInt(), 0xfffefcf8.toInt(), 0xff334455.toInt(), 0), parsed)
  }

  @Test
  fun persistentOverlayUsesOneIdentityForExistingUsers() {
    assertEquals("srx_theme_icon", SrxPersistentIconOverlay.OverlayName)
    assertEquals("ThemeIcon", IconOverlayableName)
    assertEquals(4, IconOverlayResources.size)
    assertEquals(
        listOf("ic_tile", "ic_bar", "ic_dot_top", "ic_dot_bottom"),
        IconOverlayResources.map { it.first },
    )
  }

  @Test
  fun persistentOverlaySkipsUsersWithoutInstalledTarget() {
    val selected = selectInstalledIconOverlayUsers(listOf(0, 999)) { user -> user == 0 }

    assertArrayEquals(intArrayOf(0), selected)
  }

  @Test
  fun legacyApplyScriptCoversAllResources() {
    val script =
        buildIconOverlayApplyScript(
            "org.srx.manager",
            intArrayOf(
                0xff001122.toInt(),
                0xfffefcf8.toInt(),
                0xff334455.toInt(),
                0xff667788.toInt(),
            ),
        )

    val resourceNames = listOf("ic_tile", "ic_bar", "ic_dot_top", "ic_dot_bottom")
    resourceNames.forEach { resource -> assertTrue(script.contains(":color/$resource")) }
    listOf("srx_icon_tile", "srx_icon_bar", "srx_icon_top", "srx_icon_bottom").forEach { overlay ->
      assertTrue(script.contains("--name $overlay"))
    }
    assertTrue(script.contains("0xFF001122"))
    assertTrue(script.contains("0xFFFEFCF8"))
  }

  @Test
  fun lookupScriptCoversAllResources() {
    val script = buildIconOverlayLookupScript("org.srx.manager")
    assertEquals(4, Regex("overlay lookup").findAll(script).count())
    IconOverlayResources.forEach { (resource, _) -> assertTrue(script.contains("color/$resource")) }
  }
}
