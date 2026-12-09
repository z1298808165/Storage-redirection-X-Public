import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


class ManagerIconPersistentFrroTest(unittest.TestCase):
    def test_persistent_overlay_uses_manager_owner_for_existing_users(self) -> None:
        build = read("app/build.gradle.kts")
        overlayable = read("app/src/main/res/values/overlayable.xml")
        persistent = read(
            "app/src/main/java/org/srx/manager/data/SrxPersistentIconOverlay.kt"
        )
        service = read(
            "app/src/main/java/org/srx/manager/data/AppInventoryService.kt"
        )

        self.assertIn('applicationId = "org.srx.manager"', build)
        self.assertIn('<overlayable name="ThemeIcon">', overlayable)
        for resource in ("ic_tile", "ic_bar", "ic_dot_top", "ic_dot_bottom"):
            self.assertIn(f'<item type="color" name="{resource}" />', overlayable)
        self.assertIn("FabricatedOverlay\\$Builder", persistent)
        self.assertIn("newInstance(packageName, OverlayName, packageName)", persistent)
        self.assertIn("OverlayManagerTransaction\\$Builder", persistent)
        self.assertIn("registerFabricatedOverlay", persistent)
        self.assertIn("setEnabled", persistent)
        self.assertIn("userIds.forEach", persistent)
        self.assertLess(
            persistent.index("registerFabricatedOverlay"),
            persistent.index("setEnabled"),
        )
        self.assertIn('managerClass.getMethod("commit"', persistent)
        self.assertNotIn("com.android.shell", persistent)
        self.assertIn("Build.VERSION_CODES.UPSIDE_DOWN_CAKE", persistent)
        self.assertIn("SrxPersistentIconOverlay.apply", service)
        self.assertIn("iconOverlayUserIds(packageName)", service)
        self.assertIn("selectInstalledIconOverlayUsers", service)
        self.assertIn("lookup(packageManager, packageName, user)", service)
        self.assertLess(
            service.index("SrxPersistentIconOverlay.apply"),
            service.index("buildIconOverlayApplyScript(packageName, colors)"),
        )

    def test_boot_replay_and_module_config_are_not_part_of_persistent_path(self) -> None:
        manifest = read("app/src/main/AndroidManifest.xml")
        boot = read("assets/zygisk_module/service.d/boot.sh")

        self.assertNotIn("RECEIVE_BOOT_COMPLETED", manifest)
        self.assertNotIn("SrxBootReceiver", manifest)
        self.assertNotIn("manager_icon_overlay", boot)
        self.assertNotIn("reapply_manager_icon_overlay", boot)


if __name__ == "__main__":
    unittest.main()
