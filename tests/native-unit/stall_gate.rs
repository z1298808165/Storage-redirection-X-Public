//! `stall_persistence_gate` 与 `stall_scene_thread_idle` 的判据用例。
//!
//! 机制背景：内核 sysfs `waiting`（`fc->num_waiting`）含**正在 dispatch 中的请求**，
//! 静默期后第一条请求的 0→1 边沿瞬间「waiting=1 且无完成时长已超阈值」天然成立，
//! 单次快照必然误报（2026-12-07 模拟器实证：静置下每 300 秒一轮 candidate/probe/
//! verdict，全部 alive，70 条误报最早追溯到 12/05）。判据必须双向覆盖：
//! 瞬时快照不放行（判据 1）、持续积压放行（判据 2）、恢复复位（判据 3）、
//! 开机风暴的秒级慢请求仍可检出（判据 4）。

use super::{HOST_STALL_MIN_PERSIST_MS, stall_persistence_gate, stall_scene_thread_idle};

/// 判据 1（正向，误报消除）：静默期后一条亚秒请求——首个 tick 登记时刻、
/// 半秒后仍未完成不放行、下一 tick 已完成清零——全程不得放行。
#[test]
fn transient_blip_never_admits() {
    let t0 = 10_000;
    let (admitted, state) = stall_persistence_gate(None, true, t0);
    assert!(!admitted);
    assert_eq!(state, Some(t0));
    let (admitted, state) = stall_persistence_gate(state, true, t0 + 500);
    assert!(!admitted);
    assert_eq!(state, Some(t0));
    // 请求在下一 tick 前完成：waiting 回 0，状态复位，candidate 从未触发。
    let (admitted, state) = stall_persistence_gate(state, false, t0 + 1_000);
    assert!(!admitted);
    assert_eq!(state, None);
}

/// 判据 2（反向，真停摆保留）：waiting 持续 >0，跨过最小持续窗的那个 tick 放行；
/// 窗口前的最后一个 tick（899ms）仍不放行。
#[test]
fn persistent_stall_admits_after_min_window() {
    let t0 = 50_000;
    let (admitted, state) = stall_persistence_gate(None, true, t0);
    assert!(!admitted);
    assert_eq!(state, Some(t0));
    let (admitted, state) = stall_persistence_gate(state, true, t0 + HOST_STALL_MIN_PERSIST_MS - 1);
    assert!(!admitted);
    assert_eq!(state, Some(t0));
    let (admitted, state) = stall_persistence_gate(state, true, t0 + HOST_STALL_MIN_PERSIST_MS);
    assert!(admitted);
    assert_eq!(state, Some(t0));
}

/// 判据 3（恢复复位）：一次放行后 waiting 清零，状态必须复位——下一次停摆从
/// 零重新计时，不能继承上一轮的 first_seen。
#[test]
fn recovery_resets_state_for_next_stall() {
    let (admitted, state) = stall_persistence_gate(Some(1_000), false, 2_000);
    assert!(!admitted);
    assert_eq!(state, None);
    let (admitted, state) = stall_persistence_gate(state, true, 3_000);
    assert!(!admitted);
    assert_eq!(state, Some(3_000));
}

/// 判据 4（开机风暴的秒级慢请求）：卡 11 秒的 GETATTR 在第一个整 tick（1s）即
/// 放行——持续门只滤亚秒瞬态，不滤真实慢请求。
#[test]
fn boot_storm_slow_request_detected() {
    let t0 = 100_000;
    let (admitted, state) = stall_persistence_gate(None, true, t0);
    assert!(!admitted);
    let (admitted, state) = stall_persistence_gate(state, true, t0 + 1_000);
    assert!(admitted);
    assert_eq!(state, Some(t0));
}

/// 判据 5 的分类面：宿主「健康待命」的 wchan 归空闲；空值/0（running）与未知
/// wchan 一律归忙碌——宁可多给细节，不能漏掉正在 dispatch 的 worker。
#[test]
fn scene_thread_classification() {
    assert!(stall_scene_thread_idle("fuse_dev_do_read"));
    assert!(stall_scene_thread_idle("futex_wait_queue"));
    assert!(stall_scene_thread_idle("do_epoll_wait"));
    assert!(stall_scene_thread_idle("do_sys_poll"));
    assert!(stall_scene_thread_idle("__skb_wait_for_more_packets"));
    // binder worker 等新事务是健康待命（两种内核形态都收录）。
    assert!(stall_scene_thread_idle("binder_thread_read"));
    assert!(stall_scene_thread_idle("binder_wait_for_work"));
    // running / 读取失败 / 未知内核函数：全部按忙碌处理。
    assert!(!stall_scene_thread_idle(""));
    assert!(!stall_scene_thread_idle("0"));
    assert!(!stall_scene_thread_idle("ext4_sync_fs"));
    assert!(!stall_scene_thread_idle("fuse_simple_request"));
}
