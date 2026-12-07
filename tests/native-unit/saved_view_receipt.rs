use super::*;

#[test]
fn replacement_preserves_access_flags_and_independent_submounts() {
    let old = "7 1 0:31 / /saved ro,nosuid,nodev,noexec - fuse /dev/fuse rw,user_id=0";
    let new = "9 1 0:42 / /storage ro,nosuid,nodev,noexec shared:33 master:33 - fuse /dev/fuse rw,user_id=0";
    let permits = |rows: &str| replaceable_parked_tree(rows, "/saved", 7, "/storage", 9);
    let table = format!("{old}\n{new}");
    assert!(permits(&table));
    for other in [
        new.replace("ro,", "rw,"),
        new.replace(",nodev", ""),
        new.replace("user_id=0", "user_id=10"),
        new.replace("/dev/fuse", "/dev/other"),
    ] {
        assert!(!permits(&format!("{old}\n{other}")));
    }
    let saved_child = "11 7 0:83 / /saved/child rw - tmpfs tmpfs rw";
    let current_child = "12 9 0:36 / /storage/child rw - tmpfs tmpfs rw";
    assert!(!permits(&format!("{table}\n{saved_child}")));
    assert!(permits(&format!("{table}\n{current_child}")));
}

#[test]
fn saved_view_receipt_binds_the_exact_saved_system_mount() {
    let namespace = crate::mount_ledger::NamespaceIdentity { dev: 24, ino: 812 };
    let mount = crate::mount_ledger::LiveMount {
        mount_id: 934,
        parent_mount_id: 901,
        dev: "0:41".into(),
        source: "/dev/fuse".into(),
        fs_type: "fuse".into(),
        root: "/0".into(),
    };
    let receipt =
        saved_view_receipt_contents("/storage/emulated/0", 0, namespace, "boot-a", &mount);
    assert!(receipt.contains("namespace=24:812\n"));
    assert!(receipt.contains("mount_id=934\n"));
    assert!(receipt.contains("dev=0:41\n"));
    assert!(receipt.contains("target=/storage/emulated/0\n"));

    let different_mount = crate::mount_ledger::LiveMount {
        mount_id: 935,
        ..mount.clone()
    };
    assert_ne!(
        receipt,
        saved_view_receipt_contents(
            "/storage/emulated/0",
            0,
            namespace,
            "boot-a",
            &different_mount,
        )
    );
    assert_ne!(
        receipt,
        saved_view_receipt_contents("/storage/emulated/0", 0, namespace, "boot-b", &mount,)
    );
    assert_ne!(
        receipt,
        saved_view_receipt_contents(
            "/storage/emulated/0",
            0,
            crate::mount_ledger::NamespaceIdentity { dev: 24, ino: 813 },
            "boot-a",
            &mount,
        )
    );
    assert_ne!(
        receipt,
        saved_view_receipt_contents("/mnt/user/0/emulated", 0, namespace, "boot-a", &mount,)
    );
}
