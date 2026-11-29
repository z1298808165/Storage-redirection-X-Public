use super::*;

fn begin(cache: &mut SnapshotCache, dir: &str, now: i64) -> u64 {
    for _ in 1..DIR_ENUMERATE_AFTER_ROWS {
        assert!(matches!(
            cache.observe(dir, b"item", now),
            Observation::PerRow
        ));
    }
    match cache.observe(dir, b"item", now) {
        Observation::Enumerate(token) => token,
        _ => panic!("missing scan owner"),
    }
}

#[test]
fn sparse_observations_stay_bounded() {
    let mut cache = SnapshotCache::default();
    for i in 0..512 {
        assert!(matches!(
            cache.observe(&i.to_string(), b"item", i),
            Observation::PerRow
        ));
        assert!(cache.dirs.len() <= DIR_SNAPSHOT_MAX_DIRS);
    }
    assert_eq!(cache.dirs.len(), DIR_SNAPSHOT_MAX_DIRS);
    assert!(!cache.dirs.contains_key("0"));
}

#[test]
fn scan_result_cannot_replace_a_newer_generation() {
    let mut cache = SnapshotCache::default();
    let token = begin(&mut cache, "one", 0);
    for _ in 0..8 {
        assert!(matches!(
            cache.observe("one", b"item", 1),
            Observation::PerRow
        ));
    }
    let next = begin(&mut cache, "one", DIR_SNAPSHOT_TTL_MS);
    assert_ne!(next, token);
    assert!(!cache.finish("one", token, DirSnapshotState::Missing { at_ms: 1 }));
    assert!(cache.finish(
        "one",
        next,
        DirSnapshotState::Listed {
            names: HashSet::from([b"item".to_vec()]),
            at_ms: DIR_SNAPSHOT_TTL_MS
        }
    ));
    assert!(matches!(
        cache.observe("one", b"item", DIR_SNAPSHOT_TTL_MS + 1),
        Observation::Answer { exists: true }
    ));
    assert!(matches!(
        cache.observe("one", b"other", DIR_SNAPSHOT_TTL_MS + 1),
        Observation::Answer { exists: false }
    ));
}

#[test]
fn unlisted_directories_use_per_row_checks_until_expiry() {
    let mut cache = SnapshotCache::default();
    let token = begin(&mut cache, "one", 0);
    assert!(cache.finish("one", token, DirSnapshotState::Unlisted { at_ms: 0 }));
    for _ in 0..64 {
        assert!(matches!(
            cache.observe("one", b"item", 1),
            Observation::PerRow
        ));
    }
    assert_ne!(token, begin(&mut cache, "one", DIR_SNAPSHOT_TTL_MS));
}

#[test]
fn evicted_scan_cannot_commit_into_reinserted_directory() {
    let mut cache = SnapshotCache::default();
    let token = begin(&mut cache, "original", 100);
    for i in 0..DIR_SNAPSHOT_MAX_DIRS {
        cache.observe(&format!("other-{i}"), b"x", 101);
    }
    let next = begin(&mut cache, "original", 102);
    assert_ne!(token, next);
    assert!(!cache.finish("original", token, DirSnapshotState::Missing { at_ms: 102 }));
    assert!(cache.finish("original", next, DirSnapshotState::Missing { at_ms: 102 }));
}
