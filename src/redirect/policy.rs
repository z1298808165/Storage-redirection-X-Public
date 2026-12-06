// 系统代写与共享 UID 策略
use crate::platform::module_paths::SYSTEM_WRITER_UIDS_FILE;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{BufRead, BufReader};
use std::sync::{LazyLock, Mutex};
use std::time::UNIX_EPOCH;

const MEDIA_PROVIDER_GOOGLE: &str = "com.google.android.providers.media.module";
const MEDIA_PROVIDER_AOSP: &str = "com.android.providers.media.module";
const MEDIA_PROVIDER_LEGACY: &str = "com.android.providers.media";
const DOWNLOAD_PROVIDER: &str = "com.android.providers.downloads";
const DOWNLOAD_PROVIDER_UI: &str = "com.android.providers.downloads.ui";
pub(crate) const EXTERNAL_STORAGE_PROVIDER: &str = "com.android.externalstorage";
const MTP_PACKAGE: &str = "com.android.mtp";

struct SharedUidState {
    // appId 仅用于跨用户的配置分组；请求身份始终使用完整 UID。
    app_id_by_package: HashMap<String, i32>,
    uids_by_package: HashMap<(String, i32), i32>,
    packages_by_uid: HashMap<i32, Vec<String>>,
    system_writer_shared_uids: HashSet<i32>,
    uid_file_path: String,
    last_fingerprint: u64,
    is_loaded: bool,
}

impl Default for SharedUidState {
    fn default() -> Self {
        Self {
            app_id_by_package: HashMap::new(),
            uids_by_package: HashMap::new(),
            packages_by_uid: HashMap::new(),
            system_writer_shared_uids: HashSet::new(),
            uid_file_path: SYSTEM_WRITER_UIDS_FILE.to_string(),
            last_fingerprint: 0,
            is_loaded: false,
        }
    }
}

static SHARED_UID_STATE: LazyLock<Mutex<SharedUidState>> =
    LazyLock::new(|| Mutex::new(SharedUidState::default()));

pub fn is_system_writer_package(package_name: &str) -> bool {
    is_system_writer_candidate(package_name)
}

/// 旧版 / OEM 把下载提供器与媒体提供器合跑在 zygote 的共用进程里，进程名不是包名
/// （HyperOS/MIUI 实测仍在跑 `android.process.media`，uid 与下载提供器同组）。
///
/// 这类进程同样承担"代写"职责：它写公共目录时，`File.mkdirs()` /
/// `File.getCanonicalPath()` 都在它自己的进程里先跑，若没有 system-writer
/// profile，对映射请求路径未注入就只能是 ENOENT（2026-10-26 A17 场景 39：
/// 下载在 `Helpers.generateSaveFile` 阶段直接 FILE_ERROR）。
///
/// 只认进程名，**不**把进程名当包名参与配置解析：配置归属仍由
/// `resolve_config_package_for_uid` 按 uid 组映射到真实包。
pub fn is_legacy_writer_process_name(process_name: &str) -> bool {
    process_name == "android.process.media"
}

pub fn is_media_provider_package(package_name: &str) -> bool {
    is_media_provider_candidate(package_name)
}

/// MediaProvider（媒体 FUSE 服务端）在指定用户的完整 UID；未安装或未知返回 -1。
///
/// 原生语义（2026-12-04 全新 wipe-data A15 实测基线）：标准公共目录由 MP 首次
/// 挂卷时以自身 uid 直接建在后端，组经父目录 setgid 继承为 media_rw；公共属主
/// 归一链必须把这一状态视为合法结果而非漂移。
// quality-allow(lint-suppression): 仅 bin 侧 daemon_monitor 公共归一链消费，
// lib 独立编译视角为死代码（与 media_provider_record_package 同因）。
#[allow(dead_code)]
pub fn get_media_provider_uid_in_user(user_id: i32) -> i32 {
    for package in [
        MEDIA_PROVIDER_GOOGLE,
        MEDIA_PROVIDER_AOSP,
        MEDIA_PROVIDER_LEGACY,
    ] {
        let uid = get_uid_for_package_in_user(package, user_id);
        if uid >= 0 {
            return uid;
        }
    }
    -1
}

pub fn media_provider_package_aliases(package_name: &str) -> Vec<&'static str> {
    if !is_media_provider_candidate(package_name) {
        return Vec::new();
    }

    let aliases = [
        MEDIA_PROVIDER_GOOGLE,
        MEDIA_PROVIDER_AOSP,
        MEDIA_PROVIDER_LEGACY,
    ];
    let mut ordered = Vec::with_capacity(aliases.len());
    for alias in aliases {
        if alias == package_name {
            ordered.push(alias);
            break;
        }
    }
    for alias in aliases {
        if alias != package_name {
            ordered.push(alias);
        }
    }
    ordered
}

#[allow(dead_code)]
pub fn media_provider_record_package() -> String {
    for candidate in [
        MEDIA_PROVIDER_AOSP,
        MEDIA_PROVIDER_GOOGLE,
        MEDIA_PROVIDER_LEGACY,
    ] {
        if get_app_id_for_package(candidate) >= 0 {
            return candidate.to_string();
        }
    }
    MEDIA_PROVIDER_AOSP.to_string()
}

// 媒体链路中间进程：MediaProvider、代写 provider/service，以及系统文件/照片选择 UI。
pub fn is_media_intermediate_package(package_name: &str) -> bool {
    if package_name.is_empty() {
        return false;
    }

    if is_media_provider_candidate(package_name) {
        return true;
    }

    is_file_monitor_bridge_package(package_name) || is_file_monitor_ui_package(package_name)
}

/// 归因用「中间层」判定：与 [`is_media_intermediate_package`] 的唯一区别是**不含**
/// 文件/照片选择类 UI 包（DocumentsUI、PhotoPicker、下载 UI 等）。
///
/// 为什么必须区分：那份 UI 名单原本只回答「specialize 时要不要给这个进程装 hook」，
/// 它不回答「它能不能成为写入的发起方」。把它复用到归因上会主动丢弃真实源头——
/// 真机实测（HyperOS A16）相册选择器生成的 `Pictures/.thumbnails/thumb*.tmp` 共
/// 941 条记录，caller_uid 明确指向 `com.android.photopicker`（单包、uid 唯一），
/// 却因为命中 UI 名单被当成中间层丢弃，全部落成未知来源。选择器自己写缩略图，
/// 它就是发起方。
///
/// 媒体提供器与监视桥接（MTP/外置存储）仍算中间层：它们的写入是替别的应用代写，
/// 采信它们会把「谁发起」彻底抹掉。
pub fn is_attribution_intermediate_package(package_name: &str) -> bool {
    if package_name.is_empty() {
        return false;
    }

    if is_media_provider_candidate(package_name) {
        return true;
    }

    is_file_monitor_bridge_package(package_name)
}

/// RRO / overlay 资源包判定。
///
/// 这类包只有资源与清单，不含可执行代码，不可能成为文件写入的发起者；但它们在
/// 系统里会占用低段 uid（真机见过 `com.google.android.networkstack.overlay` 占
/// uid 10000、`com.android.carrierconfig.overlay.product.platform` 占 10044），
/// 一旦被 uid 反查或路径词元匹配命中，就会把真实源头覆盖成一个资源包。
pub fn is_overlay_or_rro_package(package_name: &str) -> bool {
    if package_name.is_empty() {
        return false;
    }
    let normalized = package_name.to_ascii_lowercase();
    normalized.contains(".overlay")
        || normalized.starts_with("android.frameworkres.overlay")
        || normalized.ends_with(".overlayable")
}

// 文件监视桥接中间层。它们常参与 SAF、下载与 MTP 流程，但也会影响安装应用、
// 设置和文件管理器启动。
pub fn is_file_monitor_bridge_package(package_name: &str) -> bool {
    if package_name.is_empty() {
        return false;
    }

    package_name == DOWNLOAD_PROVIDER
        || package_name == MTP_PACKAGE
        || package_name == EXTERNAL_STORAGE_PROVIDER
}

// SAF 来源识别复用 native 文件监视，只对真实存储/下载桥进程安装 monitor profile。
// 不把 MTP 与 UI shell 纳入，避免扩大系统 provider 影响面。
pub fn is_saf_native_monitor_bridge_package(package_name: &str) -> bool {
    package_name == DOWNLOAD_PROVIDER || package_name == EXTERNAL_STORAGE_PROVIDER
}

pub fn is_file_monitor_ui_package(package_name: &str) -> bool {
    if package_name.is_empty() {
        return false;
    }

    let normalized = package_name.to_ascii_lowercase();
    normalized == DOWNLOAD_PROVIDER_UI
        || normalized.contains(".documentsui")
        || normalized.contains(".photopicker")
        || normalized.contains(".filemanager")
        || normalized.contains("fileexplorer")
        || normalized.ends_with(".myfiles")
}

/// 需要注入以取得 SAF 保存发起方的文件选择器。
///
/// 发起应用只出现在选择器的 `launchedFromUid` 里；provider 与 MediaProvider
/// 侧能看到的最多只是选择器自己。这里只放行 AOSP 与 Google 两个已知实现，
/// 其余 UI 进程继续走 daemon-only bypass。
pub fn is_saf_picker_package(package_name: &str) -> bool {
    matches!(
        package_name,
        "com.google.android.documentsui" | "com.android.documentsui"
    )
}

pub fn get_system_writer_name(_package_name: &str) -> &'static str {
    "MediaProvider"
}

// 指纹变更时重新加载
pub fn refresh_shared_uid_cache() {
    let mut state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    refresh_shared_uid_cache_locked(&mut state, false);
}

// 系统代写进程通过 Zygisk 保留的模块目录 FD 读取配置，避免依赖最终 mount namespace
// 中可能不可见的 /data/adb/modules 路径。
pub fn set_shared_uid_config_dir(config_dir: &str) {
    if config_dir.is_empty() {
        return;
    }

    let uid_file_path = uid_file_path_for_config_dir(config_dir);
    let mut state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    let source_changed = state.uid_file_path != uid_file_path;
    if source_changed {
        state.uid_file_path = uid_file_path;
    }
    refresh_shared_uid_cache_locked(&mut state, source_changed);
}

fn refresh_shared_uid_cache_locked(state: &mut SharedUidState, force: bool) {
    let fingerprint = compute_uid_file_fingerprint(&state.uid_file_path);
    if !force && state.is_loaded && fingerprint == state.last_fingerprint {
        return;
    }
    load_shared_uid_cache(state, fingerprint);
}

pub fn get_shared_group_members(package_name: &str) -> Vec<String> {
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    let Some(app_id) = state.app_id_by_package.get(package_name) else {
        return vec![];
    };
    let mut members = state
        .packages_by_uid
        .iter()
        .filter(|(full_uid, _)| **full_uid % 100000 == *app_id)
        .flat_map(|(_, names)| names.iter().cloned())
        .collect::<Vec<_>>();
    members.sort();
    members.dedup();
    if members.len() < 2 {
        members.clear();
    }
    members
}

pub fn is_shared_group_package(package_name: &str) -> bool {
    !get_shared_group_members(package_name).is_empty()
}

pub fn get_packages_for_uid(uid: i32) -> Vec<String> {
    if uid < 0 {
        return vec![];
    }
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    state.packages_by_uid.get(&uid).cloned().unwrap_or_default()
}

pub fn get_all_package_names() -> Vec<String> {
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    let mut packages = state.app_id_by_package.keys().cloned().collect::<Vec<_>>();
    packages.sort();
    packages.dedup();
    packages
}

pub fn get_app_id_for_package(package_name: &str) -> i32 {
    if package_name.is_empty() {
        return -1;
    }
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    state
        .app_id_by_package
        .get(package_name)
        .copied()
        .unwrap_or(-1)
}

/// 返回指定用户已安装包的完整 UID；不存在时返回 -1，不借用其它用户的安装记录。
pub fn get_uid_for_package_in_user(package_name: &str, user_id: i32) -> i32 {
    if package_name.is_empty() || user_id < 0 {
        return -1;
    }
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    state
        .uids_by_package
        .get(&(package_name.to_owned(), user_id))
        .copied()
        .unwrap_or(-1)
}

pub fn get_fresh_uid_for_package_in_user(package_name: &str, user_id: i32) -> i32 {
    refresh_shared_uid_cache();
    get_uid_for_package_in_user(package_name, user_id)
}

// 格式: "pkg1,pkg2,pkg3"
pub fn get_shared_uid_packages_string(uid: i32) -> String {
    let packages = get_packages_for_uid(uid);
    if packages.len() < 2 {
        return String::new();
    }
    packages.join(",")
}

pub fn is_shared_uid_process(uid: i32) -> bool {
    if uid < 0 {
        return false;
    }
    let state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    state.system_writer_shared_uids.contains(&uid)
}

pub(crate) fn is_media_provider_candidate(package_name: &str) -> bool {
    package_name == MEDIA_PROVIDER_GOOGLE
        || package_name == MEDIA_PROVIDER_AOSP
        || package_name == MEDIA_PROVIDER_LEGACY
}

// 系统代写者：MediaProvider 是 FUSE 服务端，下载提供器是下载链路的写入执行者。
//
// 下载提供器曾经只按 monitor bridge 处理（它写公共目录时最终经过 MediaProvider）。
// 但 FUSE 服务端的路径改写救不了**客户端进程内**的路径判定：
// `File.mkdirs()` / `File.getCanonicalPath()` 都在下载提供器进程里先跑，
// 对映射请求路径（应用视图里的 bind 挂载点）未注入就只能是 ENOENT / 非目录，
// 于是下载在 `Helpers.generateSaveFile` 阶段直接 FILE_ERROR
// （2026-10-26 A17 场景 39：`Failed to create parent` → 修好目录落盘后
// 立刻暴露 `Failed to generate filename: No such file or directory`）。
// 给下载提供器 system-writer profile 后，它的 stat/realpath/open 都按发起者
// 映射解析，不再依赖 bind 是否传播进它的 mount namespace。
fn is_system_writer_candidate(package_name: &str) -> bool {
    is_media_provider_candidate(package_name) || package_name == DOWNLOAD_PROVIDER
}

fn trim_ascii(value: &str) -> String {
    let trimmed = value.trim_matches(|c| c == ' ' || c == '\t' || c == '\n' || c == '\r');
    trimmed.to_string()
}

// 格式: "包名:UID"
pub(crate) fn parse_line(line: &str) -> Option<(String, i32)> {
    let trimmed = trim_ascii(line);
    if trimmed.is_empty() || trimmed.starts_with('#') {
        return None;
    }

    let separator = trimmed.find(':')?;
    let package_value = trim_ascii(&trimmed[..separator]);
    let uid_value = trim_ascii(&trimmed[separator + 1..]);
    if package_value.is_empty() || uid_value.is_empty() {
        return None;
    }

    if !uid_value.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }

    let uid = uid_value.parse::<i32>().ok()?;
    if uid < 0 {
        return None;
    }
    Some((package_value, uid))
}

fn uid_file_path_for_config_dir(config_dir: &str) -> String {
    SYSTEM_WRITER_UIDS_FILE.replacen(crate::platform::module_paths::CONFIG_DIR, config_dir, 1)
}

// 基于 mtime 与文件大小
fn compute_uid_file_fingerprint(uid_file_path: &str) -> u64 {
    let Ok(meta) = std::fs::metadata(uid_file_path) else {
        return 0;
    };
    let size = meta.len();
    let modified = meta
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_nanos() as u64)
        .unwrap_or(0);
    size ^ modified
}

fn load_shared_uid_cache(state: &mut SharedUidState, fingerprint: u64) {
    let file = File::open(&state.uid_file_path);
    let Ok(file) = file else {
        handle_uid_cache_open_failure(state, fingerprint);
        return;
    };

    let mut app_id_by_package = HashMap::new();
    let mut uids_by_package = HashMap::new();
    let mut packages_by_uid: HashMap<i32, Vec<String>> = HashMap::new();

    let reader = BufReader::new(file);
    for line in reader.lines() {
        let Ok(line) = line else {
            return;
        };
        if line.trim().is_empty() || line.trim_start().starts_with('#') {
            continue;
        }
        let Some((package, uid)) = parse_line(&line) else {
            return;
        };
        let app_id = uid % 100000;
        if app_id_by_package
            .insert(package.clone(), app_id)
            .is_some_and(|old| old != app_id)
            || uids_by_package
                .insert((package.clone(), uid / 100000), uid)
                .is_some_and(|old| old != uid)
        {
            return;
        }
        packages_by_uid.entry(uid).or_default().push(package);
    }

    for packages in packages_by_uid.values_mut() {
        packages.sort();
        packages.dedup();
    }

    let mut system_writer_shared_uids = HashSet::new();
    for (uid, packages) in &packages_by_uid {
        if packages.len() < 2 {
            continue;
        }
        if packages.iter().any(|name| is_system_writer_candidate(name)) {
            system_writer_shared_uids.insert(*uid);
        }
    }

    state.app_id_by_package = app_id_by_package;
    state.uids_by_package = uids_by_package;
    state.packages_by_uid = packages_by_uid;
    state.system_writer_shared_uids = system_writer_shared_uids;
    state.last_fingerprint = fingerprint;
    state.is_loaded = true;
}

fn handle_uid_cache_open_failure(state: &mut SharedUidState, fingerprint: u64) {
    if state.is_loaded && !state.app_id_by_package.is_empty() {
        state.last_fingerprint = fingerprint;
        return;
    }

    state.app_id_by_package.clear();
    state.uids_by_package.clear();
    state.packages_by_uid.clear();
    state.system_writer_shared_uids.clear();
    state.last_fingerprint = fingerprint;
    state.is_loaded = true;
}

/// 仅测试注入：直接写入 uid↔包名映射（与 load_shared_uid_cache 同构）。
#[cfg(test)]
pub(crate) fn set_shared_uid_entries_for_tests(entries: &[(i32, &[&str])]) {
    let mut state = SHARED_UID_STATE
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    let mut app_id_by_package = HashMap::new();
    let mut uids_by_package = HashMap::new();
    let mut packages_by_uid: HashMap<i32, Vec<String>> = HashMap::new();
    for (uid, packages) in entries {
        for package in packages.iter() {
            app_id_by_package.insert((*package).to_string(), *uid % 100000);
            uids_by_package.insert(((*package).to_string(), *uid / 100000), *uid);
            packages_by_uid
                .entry(*uid)
                .or_default()
                .push((*package).to_string());
        }
    }
    for packages in packages_by_uid.values_mut() {
        packages.sort();
        packages.dedup();
    }
    state.app_id_by_package = app_id_by_package;
    state.uids_by_package = uids_by_package;
    state.packages_by_uid = packages_by_uid;
    state.last_fingerprint = 0;
    state.is_loaded = true;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_monitor_ui_detects_system_and_oem_file_shells() {
        assert!(is_file_monitor_ui_package("com.android.documentsui"));
        assert!(is_file_monitor_ui_package("com.android.photopicker"));
        assert!(is_file_monitor_ui_package(
            "com.android.providers.downloads.ui"
        ));
        assert!(is_file_monitor_ui_package("com.coloros.filemanager"));
        assert!(is_file_monitor_ui_package(
            "com.mi.android.globalFileExplorer"
        ));
        assert!(is_file_monitor_ui_package("com.sec.android.app.myfiles"));
        assert!(!is_file_monitor_ui_package(
            "com.android.providers.downloads"
        ));
    }

    #[test]
    fn media_intermediate_includes_file_ui_for_attribution() {
        assert!(is_media_intermediate_package(
            "com.android.providers.media.module"
        ));
        assert!(is_media_intermediate_package(
            "com.android.providers.downloads"
        ));
        assert!(is_media_intermediate_package("com.android.externalstorage"));
        assert!(is_media_intermediate_package("com.coloros.filemanager"));
    }
}
