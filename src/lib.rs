#![cfg(target_os = "android")]
#![feature(
    file_nonblocking,
    is_ok_err_or,
    iter_map_windows,
    iter_next_chunk,
    unix_process_user_group_ids
)]
//! Android 专用 native core，包含 Zygisk 入口和存储 hook。
//!
//! 模块图把生命周期回调连接到配置、重定向、挂载、监视和 Java/JNI hook 组件。
#![allow(clippy::missing_safety_doc)]
#![allow(unsafe_op_in_unsafe_fn)]
#![allow(clippy::missing_const_for_thread_local)]

mod config;
// quality-allow(lint-suppression): 该模块的 daemon 侧回包函数只被 srx_daemon 二进制使用，lib 目标共享编译。
#[allow(dead_code)]
mod daemon_identity_query;
mod domain;
mod zn_api;
// quality-allow(lint-suppression): fuse_host 由 srx_daemon 二进制通过路径模块使用，lib 目标仅共享编译该模块。
#[allow(dead_code)]
mod fuse_host;
mod fuse_host_control;
mod fuse_redirect;
mod fuse_session;
mod fuse_terminate;
mod hook;
mod java_hook;
mod legacy_mount_marker;
mod lifecycle;
mod logging;
mod metadata_repair;
mod module_mount_source;
mod monitor;
mod mount;
mod mount_intent;
mod mount_ledger;
mod platform;
mod redirect;
mod runtime_control;
mod runtime_stats;
mod system_fuse_view;
mod zygisk;
