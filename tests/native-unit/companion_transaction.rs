#[test]
fn busy_mount_transaction_is_nonblocking_and_released_with_its_guard() {
    let pid = std::process::id().cast_signed();
    let guard = crate::fuse_session::try_mount_transaction(pid).expect("first lock");
    assert!(crate::fuse_session::try_mount_transaction(pid).is_none());
    drop(guard);
    assert!(crate::fuse_session::try_mount_transaction(pid).is_some());
}
