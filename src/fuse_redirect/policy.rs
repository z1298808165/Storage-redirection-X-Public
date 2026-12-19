use crate::domain::{PathMapping, sort_path_mappings_shortest_request_first};
use crate::mount_ledger::NamespaceIdentity;
use crate::platform::{fs, module_paths, paths};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, RwLock};

use super::FuseRedirectConfig;
use super::backend_overlay;

#[cfg(test)]
#[path = "../../tests/native-unit/fuse_monitor.rs"]
mod monitor_tests;

/// 系统代写代理会话：平台用来代其它应用写私有目录的受信 provider。
///
/// 仅覆盖 FUSE 会话侧的包名判定；共享 UID 组成员（如 media uid 下的
/// soundpicker）不在其列，它们的会话仍保持隔离语义。
fn is_system_write_delegate_session(package_name: &str) -> bool {
    crate::redirect::policy::is_media_provider_package(package_name)
        || crate::redirect::policy::is_file_monitor_bridge_package(package_name)
}

const FILE_MONITOR_LOG_TAG: &str = "FileMonitorOp";

/// 应用 uid 起点：低于它的 uid（shell/system/媒体服务等）走系统直通回退与
/// 请求者归因；应用 UID 的完整用户编号另由策略解析。
pub(crate) const ANDROID_APP_UID_START: i32 = 10000;

pub(super) use crate::platform::proc_identity::RequestIdentity as RequesterIdentity;
/// 映射链最多解析的跳数。
///
/// 正常配置只有 0~2 跳（父映射结果再命中子映射）；上限既是手写配置成环（`A→B` 与 `B→A`）
/// 的兜底，也避免在请求热路径上出现无界循环。
const MAX_MAPPING_HOPS: usize = 8;

const READ_ONLY_DENY_EXTRA: &str = "deny_reason=read_only_rule";

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum AndroidPrivateCategory {
    Data,
    Obb,
}

#[derive(Debug)]
struct AndroidPrivatePath {
    category: AndroidPrivateCategory,
    package: Option<String>,
}

/// `Android/data|obb` 路径在宿主视图上的原生语义类别。
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum AndroidPrivateAccess {
    /// 非私有路径、自有包、同 UID 组或系统直通/代写会话：按常规策略解析。
    Allowed,
    /// 裸 `Android/data` / `Android/obb` 目录节点：原生允许 stat 与 access(F_OK|X_OK)，
    /// 列目录与读/写探测按 EACCES。
    BareNode,
    /// 其他应用包目录：原生整体 ENOENT。
    Foreign,
}

/// 判断 Unicode 码点是否属于内核 casefold 的默认可忽略集合。
///
/// 这份集合与 native FuseFixer 的 `IsDefaultIgnorableCodePoint` 保持一致；只
/// 用于 Android/data|obb 的前 2~3 段判定，避免零宽字符让宿主策略误判路径。
fn is_default_ignorable_code_point(ch: char) -> bool {
    ch == '\u{00AD}'
        || ch == '\u{034F}'
        || ch == '\u{061C}'
        || ('\u{115F}'..='\u{1160}').contains(&ch)
        || ('\u{17B4}'..='\u{17B5}').contains(&ch)
        || ('\u{180B}'..='\u{180E}').contains(&ch)
        || ('\u{200B}'..='\u{200F}').contains(&ch)
        || ('\u{202A}'..='\u{202E}').contains(&ch)
        || ('\u{2060}'..='\u{206F}').contains(&ch)
        || ch == '\u{3164}'
        || ('\u{FE00}'..='\u{FE0F}').contains(&ch)
        || ch == '\u{FEFF}'
        || ch == '\u{FFA0}'
        || ('\u{FFF0}'..='\u{FFF8}').contains(&ch)
        || ('\u{1BCA0}'..='\u{1BCA3}').contains(&ch)
        || ('\u{1D173}'..='\u{1D17A}').contains(&ch)
        || ('\u{E0000}'..='\u{E0FFF}').contains(&ch)
}

fn canonical_android_component(component: &str) -> String {
    let stripped: String = component
        .chars()
        .filter(|ch| !is_default_ignorable_code_point(*ch))
        .collect();
    stripped.chars().flat_map(char::to_lowercase).collect()
}
const DUPLICATE_MONITOR_CREATE_WINDOW_MS: i64 = 1500;
const MAX_RECENT_MONITOR_CREATES: usize = 256;
static NAMESPACE_POLICY_FALLBACKS: AtomicU64 = AtomicU64::new(0);
static NAMESPACE_POLICY_MISSES: AtomicU64 = AtomicU64::new(0);

static RECENT_MONITOR_CREATES: LazyLock<Mutex<HashMap<String, i64>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// 跨应用只读别名兜底的会话表句柄：共享宿主进程内所有已登记应用的策略。
///
/// 由 [`SharedPolicyTable::register`] 首次按 uid 登记时挂入，始终指向同一份活表，
/// 应用策略的新增与覆盖对兜底解析即时可见。scoped 独立会话进程不经过按 uid 登记，
/// 表中「其它应用」集合为空，跨应用兜底自然不生效，行为与改动前一致。
static CROSS_SESSION_POLICY_TABLE: LazyLock<Mutex<Option<SharedPolicyTable>>> =
    LazyLock::new(|| Mutex::new(None));

/// 跨应用只读别名兜底的交接信号窗口与容量。
///
/// 应用 A 通过 FileProvider 等机制把 fd 交给应用 B 之前，必须先在自己的 FUSE 会话里
/// 以映射视图路径打开同一个文件；这条访问记录就是「B 正被 A 调用」的唯一可观测等价
/// 信号（FUSE 层看不到 intent/binder 调用链）。窗口取 60 秒：交接在毫秒级完成，
/// 窗口只用于吸收 B 侧多轮探测与重试的间隔；容量上限防止长会话进程内无界增长。
const CROSS_APP_HANDOFF_TTL_MS: i64 = 60_000;
const CROSS_APP_HANDOFF_CAPACITY: usize = 256;
static RECENT_CROSS_APP_HANDOFFS: LazyLock<Mutex<HashMap<String, i64>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

pub(super) struct BackendPath {
    pub(super) rel: String,
    pub(super) path: PathBuf,
    pub(super) is_read_only: bool,
    pub(super) is_shared_public_backend: bool,
    pub(super) is_app_private_backend: bool,
}

/// 原生 scoped storage 下应用 uid 允许按系统公共视图访问的公共媒体集合（存储根一级目录）。
///
/// MediaProvider 对普通应用的 FUSE 写放行范围是「应用自有私有目录 + 公共媒体集合」；
/// 读路径也必须保持同一真实公共 backend，否则文件刚写入系统视图，后续重新 lookup
/// 却会切回应用沙盒。宿主会话的数据面直连 f2fs，必须在读写路由两端复用这层判据。
/// 自定义一级目录（例如 `alipay/`、`tencent/`）仍不属于公共集合，除非显式配置放行。
const NATIVE_PUBLIC_MEDIA_TOP_DIRS: &[&str] = &[
    "Download",
    "DCIM",
    "Pictures",
    "Movies",
    "Music",
    "Documents",
    "Audiobooks",
    "Recordings",
    "Alarms",
    "Notifications",
    "Podcasts",
    "Ringtones",
];

/// 判断视图路径是否落在原生公共媒体集合内。
///
/// 只认存储根一级目录名（`Download/...`、`DCIM/...` 等）；存储根本身、`Android/`
/// 与其它自定义一级目录（`alipay/`、`tencent/` 等）不属于公共集合，与原生
/// MediaProvider 的拒绝范围一致。
fn is_native_public_media_path(storage_path: &str) -> bool {
    let Some(rest) = storage_path.strip_prefix("/storage/emulated/") else {
        return false;
    };
    let Some(slash) = rest.find('/') else {
        return false;
    };
    let top = rest[slash + 1..].split('/').next().unwrap_or("");
    NATIVE_PUBLIC_MEDIA_TOP_DIRS.contains(&top)
}

/// `Android/media/<包名>` 子树按原生共享语义放行写操作。
///
/// MediaProvider 对 `Android/media` 的原生判定是同 user 内跨应用共享（读写均放行，
/// 这正是本模块 MP hook 侧 `should_allow_own_android_private_path_access` 恢复的
/// 语义）。写门控若不放行该子树，文件管理器/插件对**其它应用** media 目录的写入
/// 会被误拦（2026-10-27 issue #2 用户复测实证：MT 管理器写
/// `Android/media/com.eg.android.AlipayGphone/Sen/` 与
/// `Android/media/byseven.forest.sen/` 被拒报 ENOENT，Sen 插件配置随之失效）。
fn is_shared_media_subtree_write_path(storage_path: &str) -> bool {
    let owner = paths::extract_android_private_path_owner(storage_path);
    !owner.is_empty()
        && paths::is_valid_package_name(&owner)
        && storage_path.contains(&format!("/Android/media/{owner}"))
}

/// 共享 UID 组内跨包名的私有目录写放行。
///
/// sharedUserId 应用（如微博主进程与 `com.sina.weibo.image` 共享 uid 10374）的各
/// 进程以各自包名发起存储请求，原生 MediaProvider 按 **uid** 判定自有目录访问；
/// 宿主会话策略按包名登记，若只比较包名会把同 uid 兄弟进程对自己组内
/// `Android/data/<主包名>` 的写误拦（2026-10-27 实证：微博图片进程写主进程缓存
/// 与 `wlog` 全部被拒，`wlog` 的 mmap 文件创建失败后继续使用旧映射即 SIGBUS，
/// 图片大图加载失败同源）。这里把路径属主包名解析为 uid，与本会话 uid 一致即放行。
fn is_same_uid_private_write_path(storage_path: &str, session_uid: i32) -> bool {
    if paths::extract_user_id_from_storage_path(storage_path) != session_uid / 100000 {
        return false;
    }
    let owner = paths::extract_android_private_path_owner(storage_path);
    if owner.is_empty() || !paths::is_valid_package_name(&owner) {
        return false;
    }
    package_uid(&owner).is_some_and(|app_id| app_id % 100000 == session_uid % 100000)
}

type PackageUidCache = Option<((u64, u64), HashMap<String, i32>)>;

/// 宿主单独缓存 PM 生成的快照，不继承 daemon 使用的共享 UID 锁。
pub(super) fn package_uid(package: &str) -> Option<i32> {
    static CACHE: LazyLock<Mutex<PackageUidCache>> = LazyLock::new(|| Mutex::new(None));
    let meta = std::fs::metadata(module_paths::SYSTEM_WRITER_UIDS_FILE).ok()?;
    let version = (
        meta.modified()
            .ok()?
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?
            .as_nanos() as u64,
        meta.len(),
    );
    let mut guard = CACHE.lock().ok()?;
    if guard.as_ref().is_none_or(|(key, _)| *key != version) {
        let content = std::fs::read_to_string(module_paths::SYSTEM_WRITER_UIDS_FILE).ok()?;
        let map = content
            .lines()
            .filter_map(crate::redirect::policy::parse_line)
            .collect();
        *guard = Some((version, map));
    }
    guard.as_ref()?.1.get(package).copied()
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum BackendKind {
    Real,
    Redirect,
    /// 他包 Android 私有目录对当前应用不可见：`resolve_relative` 返回 None
    /// （lookup 回 ENOENT）。裸 `Android/data|obb` 目录节点不走 Denied，而是保持
    /// Real 可见性，由 callbacks 在 opendir/access 上按原生语义分级 EACCES。
    Denied,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum OperationKind {
    Read,
    Write,
}

struct BackendDecision {
    kind: BackendKind,
    is_read_only: bool,
    /// 命中 sandboxed_paths 的重定向：监视/直通会话的重定向根是存储根本身，
    /// 此时 backend 必须落到该应用私有 sdcard 沙盒根，否则 native 层创建会
    /// 绕过沙盒直落真实路径（2026-10-21 用户反馈的 .xlDownload 侧漏）。
    is_sandbox: bool,
    /// 本应用经自身映射命中的目标路径（未命中为 `None`）。
    ///
    /// 决策阶段已算出该值，调用方直接复用：`resolve_mapping` 要遍历全部映射并逐条
    /// 做前缀匹配，此前一次路由里会被调用三次（只读判定、命中判定、后端解析各一次）。
    own_mapping_target: Option<String>,
}

#[derive(Clone, Default)]
struct RuleIndex {
    exact: HashSet<String>,
    wildcard: Vec<String>,
}

impl RuleIndex {
    fn new(rules: &[String]) -> Self {
        let mut index = Self::default();
        for rule in rules {
            if !paths::contains_wildcards(rule) && !rule.contains("//") {
                index
                    .exact
                    .insert(paths::match_key(rule.trim_end_matches('/')));
            } else {
                index.wildcard.push(rule.clone());
            }
        }
        index
    }

    fn matches(&self, storage_path: &str) -> bool {
        if self.matches_exact(storage_path) {
            return true;
        }
        self.wildcard
            .iter()
            .any(|rule| paths::matches(rule, storage_path, true))
    }

    /// 精确规则命中判定：沿祖先链逐层回溯，命中任一层即算命中。
    ///
    /// `matches_any` 在单次请求里会被调用六到八次（只读、排除、沙箱、放行各一套索引），
    /// 而目录扫描还要按条目数再乘一遍。此前每回溯一层都调用一次 `paths::match_key`
    /// （`to_ascii_lowercase` 分配），一条深层相册路径要分配十几次；这里改为整条路径
    /// 只小写化一次，回溯阶段全部在切片上完成。纯 ASCII 小写路径直接跳过这次分配。
    fn matches_exact(&self, storage_path: &str) -> bool {
        if self.exact.is_empty() {
            return false;
        }
        let trimmed = storage_path.trim_end_matches('/');
        if !trimmed.bytes().any(|byte| byte.is_ascii_uppercase()) {
            return self.matches_exact_lowered(trimmed);
        }
        let lowered = paths::match_key(trimmed);
        self.matches_exact_lowered(&lowered)
    }

    fn matches_exact_lowered(&self, lowered_path: &str) -> bool {
        let mut candidate = lowered_path;
        loop {
            if self.exact.contains(candidate) {
                return true;
            }
            let Some(separator) = candidate.rfind('/') else {
                return false;
            };
            if separator == 0 {
                return false;
            }
            candidate = &candidate[..separator];
        }
    }
}

#[derive(Clone)]
pub(super) struct RulePrefix {
    pub(super) rel: String,
    /// `rel` 对应的存储路径，在构造时算出。
    ///
    /// 该值由 `storage_root` 与 `rel` 决定，策略建成后即为常量；而 `is_virtual_dir`
    /// 会被目录扫描按条目数反复调用，若在循环内重新拼接，每个目录项都要为每条规则
    /// 多分配一次字符串。
    pub(super) storage_path: String,
    pub(super) full_prefix: bool,
}

#[derive(Clone)]
pub(super) struct RedirectPolicy {
    pub(super) package_name: String,
    pub(super) uid: i32,
    pub(super) user_id: i32,
    pub(super) storage_root: String,
    pub(super) mount_rel: String,
    /// 视图根是否已上提一层（P5-c）：`…/emulated` 为 true，`…/emulated/<user>` 为 false。
    ///
    /// 上提后每个请求的相对路径都多一段 `<user>`，解析入口据此剥段；未上提时保持原口径。
    /// 由挂载点形态唯一决定，避免另开一份配置开关与真实挂载点漂移。
    pub(super) view_lifted: bool,
    pub(super) real_root: PathBuf,
    // 应用自有私有目录（Android/data|media|obb）专用的真实后端根，固定指向 /data/media/<user>。
    // real_root 通常是 real_storage anchor，而该 anchor 优先 bind 到 /storage/emulated/<user>，
    // 也就是叠在系统 MediaProvider FUSE 之上；MediaProvider 对 Android/media/<pkg> 下的文件
    // rename 会返回 ERANGE，导致依赖“写临时文件再改名”原子替换的应用安装或保存失败。
    // 私有目录本身不进 MediaStore 索引，直连 f2fs 既能绕开该缺陷又不损失系统语义。
    pub(super) private_real_root: PathBuf,
    pub(super) redirect_root: PathBuf,
    /// 重定向根的视图形态（相对存储根，如 `Android/data/<pkg>/sdcard`）。
    ///
    /// 应用视图对重定向根自身的再进入（视图里出现同名子树）与根下同后端路径内容一致，
    /// 但决策路径不同，镜像子树会被反复再映射、逐层自嵌套（真机实测 70+ 层直到
    /// ENAMETOOLONG）。`backend_for_relative` 用它把再进入路径折叠回根下解析。
    /// 直通/监视会话的重定向根就是存储根，此处为空串，不折叠。
    pub(super) redirect_view_rel: String,
    /// 本应用自有私有目录（`Android/data|media|obb/<pkg>`）的规则形态，构造期算好。
    ///
    /// `is_own_private_storage_path` 在每次只读路由里被调用两到三次，目录扫描还要
    /// 按条目数再乘一遍；若在判定里 `format!` 出这三条前缀，一个深层目录项就要多出
    /// 三次字符串分配。规则由包名决定、策略建成后即为常量，因此上移到构造期。
    own_private_roots: [String; 3],
    /// 公共后端根的三族形态（`/data/media/<user>`、`tmp/real_storage/<user>`、
    /// `real_root` 锚点），供 `is_shared_public_backend_path` 判定归属。
    ///
    /// 同样与请求无关，构造期算好可免去每次判定里的 `format!` 与 `to_string_lossy`。
    shared_public_roots: [String; 3],
    /// 六套规则（放行/排除/只读/只读排除/沙箱/沙箱排除）归一化后的字面量路径全集，
    /// 供 `children_route_uniformly` 做目录级短路判定。
    all_literal_rule_paths: Vec<String>,
    /// 任一规则或映射含通配符时为真：通配与文本前缀关系不可靠，目录级短路直接放弃。
    has_wildcard_rules: bool,
    pub(super) rule_prefixes: Vec<RulePrefix>,
    pub(super) allowed_real_paths: Vec<String>,
    pub(super) read_only_paths: Vec<String>,
    allowed_real_index: RuleIndex,
    excluded_real_index: RuleIndex,
    sandboxed_index: RuleIndex,
    sandboxed_excluded_index: RuleIndex,
    read_only_index: RuleIndex,
    read_only_excluded_index: RuleIndex,
    pub(super) path_mappings: Vec<PathMapping>,
    pub(super) is_mapping_mode_only: bool,
    pub(super) is_monitor_only: bool,
    /// 监视/直通会话的沙盒 backend 根（该应用私有 sdcard 根）；普通重定向会话为 None。
    pub(super) sandbox_backend_root: Option<PathBuf>,
    pub(super) is_file_monitor_enabled: bool,
    /// 一律拒绝：路径决策全部失败，调用方据此返回 `ENOENT`。
    ///
    /// 只用于宿主共享会话的"未登记 uid"回退——宁可让调用方读不到、写不进，也不能让它
    /// 直接落到真实存储上。普通策略恒为 `false`。
    deny_all: bool,
    /// 系统 uid 回退标记：标识本策略是宿主共享会话给系统 uid 的直通视图。
    ///
    /// package_name 仍是宿主包名；监视使用本次请求者快照，不把宿主当作来源。
    pub(super) is_system_fallback: bool,
    /// 本策略由哪份配置构建（[`crate::fuse_redirect::config::fuse_config_policy_fingerprint`]）。
    /// 宿主共享会话跨配置 reload 时，异常回包（EROFS/ENOENT）带上它即可直接判定
    /// 「当时生效的是旧策略还是新策略」。
    pub(super) fingerprint: u64,
}

/// 会话策略注册表：把「一个 FUSE 会话绑定单一应用」扩展为「按调用方 uid 解析」。
///
/// FUSE 请求头自带调用方 uid（`fuser::Request::uid()` 直接读输入头的 uid 字段），
/// 共享宿主会话要让同一个挂载点同时服务多个应用，策略解析就不能再是「会话级常量」，
/// 必须改成「每请求按 uid 查表」。
///
/// 阶段 1 只建立查表能力并保持数据面行为不变：注册表仅登记会话默认策略，
/// `for_uid` 对任何 uid 都回退到它，因此结果与改造前直读 `FuseRedirectFs.policy` 完全一致。
/// 阶段 2 引入 `srx_fuse_host` 共享会话后，`by_uid` 才会被挂载点填成多应用表。
pub(super) struct PolicyRegistry {
    /// 会话创建时绑定的策略；用于与调用方身份无关的会话级语义（日志、`init`、`statfs`）。
    session: Arc<RedirectPolicy>,
    /// 系统 uid（非应用 uid）请求的回退策略：仅宿主共享会话构造。
    ///
    /// 系统 uid（shell/system/媒体服务等）不是沙盒逃逸对象——它们本就持有系统级
    /// 存储权限， denying 只会让 shell 管理操作与系统服务写入在宿主会话上无差别
    /// 失败（2026-10-25 CI A13/A14 实证：shell 的 mkdir 被拒，场景 40 连记录都
    /// 没有）。给这一区间放行会话直通视图，与 MP FuseDaemon 对系统 uid 的处理
    /// 语义一致；未登记的应用 uid 仍一律拒绝。
    system_fallback: Option<Arc<RedirectPolicy>>,
    /// 按调用方 uid 预解析的策略表。
    ///
    /// scoped 会话建成后不再变化；宿主共享会话需要在运行期内按 uid 接收应用策略，所以
    /// 这张表必须能在会话对象之外继续写入：宿主会话把句柄交给控制通道，由它按需登记。
    by_uid: SharedPolicyTable,
    /// uid 未命中时的回退策略。
    ///
    /// scoped 会话回退到会话策略（与改造前一致）；**宿主共享会话回退到"一律拒绝"**：
    /// 宿主会话服务的是完整存储视图，如果让未登记 uid 回退到直通策略，那个调用方就会看到
    /// 真实存储、写入也会直接落到真实位置（沙盒失效），而这类越权落点无法靠事后清理恢复。
    /// 因此宿主会话按设计拒绝未登记调用方，而不是放行。
    fallback: Arc<RedirectPolicy>,
}

/// 宿主会话运行期可写、FUSE 回调侧只读的按 uid 策略表句柄。
///
/// 回调热路径只取读锁，未命中时回退会话默认策略，因此登记前后都不改变单应用的既有语义。
#[derive(Clone)]
pub(crate) struct SharedPolicyTable {
    by_uid: Arc<RwLock<HashMap<u32, Arc<RedirectPolicy>>>>,
    by_namespace: NamespacePolicyTable,
}

#[derive(Clone)]
struct NamespacePolicyTable(Arc<RwLock<HashMap<NamespaceIdentity, NamespacePolicyEntry>>>);

/// namespace 维度的策略登记：记下登记时的应用进程实例，用于识别已退出的条目。
struct NamespacePolicyEntry {
    policy: Arc<RedirectPolicy>,
    app_pid: i32,
    app_start_time_ticks: Option<u64>,
}

/// namespace 表达到该规模后，插入前先清理登记进程已退出的条目。
///
/// 每个应用进程实例登记一条，宿主会话常驻，不清理会随应用启停无界增长；nsfs inode
/// 在命名空间销毁后还可能被复用，陈旧条目会让新 namespace 的 root 请求命中旧应用策略。
/// 阈值以下不清理：应用主进程退出后其 root 子进程仍可能持有同一 namespace 接续访问，
/// 只在表规模异常时才牺牲这类接续（回退 deny_all，fail-closed）。
const NAMESPACE_POLICY_PRUNE_THRESHOLD: usize = 256;

impl NamespacePolicyTable {
    fn insert(
        &self,
        namespace: NamespaceIdentity,
        policy: Arc<RedirectPolicy>,
        app_pid: i32,
        app_start_time_ticks: Option<u64>,
    ) -> Option<usize> {
        let mut namespaces = self.0.write().ok()?;
        if namespaces.len() >= NAMESPACE_POLICY_PRUNE_THRESHOLD
            && !namespaces.contains_key(&namespace)
        {
            let before = namespaces.len();
            namespaces.retain(|_, entry| match entry.app_start_time_ticks {
                Some(ticks) => crate::platform::is_process_instance_alive(entry.app_pid, ticks),
                None => false,
            });
            log::info!(
                "fuse policy namespace pruned before={} after={}",
                before,
                namespaces.len()
            );
        }
        namespaces.insert(
            namespace,
            NamespacePolicyEntry {
                policy,
                app_pid,
                app_start_time_ticks,
            },
        );
        Some(namespaces.len())
    }

    fn get(&self, namespace: &NamespaceIdentity) -> Option<Arc<RedirectPolicy>> {
        let namespaces = self.0.read().ok()?;
        namespaces
            .get(namespace)
            .map(|entry| Arc::clone(&entry.policy))
    }
}

impl SharedPolicyTable {
    /// 按 uid 登记或覆盖一份策略，并记录该应用 mount namespace 对应的策略。
    ///
    /// root 子进程通常继承应用的 mount namespace，但其 FUSE 请求 uid 已变成 0；namespace
    /// 索引只绑定当前应用进程实例，不把 uid 0 全局放行给某个应用。
    pub(crate) fn register(&self, config: FuseRedirectConfig) -> Option<usize> {
        let uid = u32::try_from(config.uid).ok()?;
        let app_pid = config.app_pid;
        let app_start_time_ticks = config.app_start_time_ticks;
        let namespace = registered_mount_namespace(&config);
        let policy = Arc::new(RedirectPolicy::new(config)?);
        let mut table = self.by_uid.write().ok()?;
        table.insert(uid, Arc::clone(&policy));
        drop(table);
        // 首次按 uid 登记时把活表句柄挂入进程级静态：跨应用只读别名兜底从这份表
        // 派生「其它应用的映射规则」。重复赋值无副作用，句柄内的 Arc 指向同一份表。
        if let Ok(mut handle) = CROSS_SESSION_POLICY_TABLE.lock() {
            *handle = Some(self.clone());
        }
        if let Some(namespace) = namespace {
            self.by_namespace.insert(
                namespace,
                Arc::clone(&policy),
                app_pid,
                app_start_time_ticks,
            )?;
            log::info!(
                "fuse policy namespace registered uid={} ns={}:{} pkg={}",
                uid,
                namespace.dev,
                namespace.ino,
                policy.package_name
            );
        } else {
            // 应用进程尚未启动或已退出时取不到命名空间，是全量登记扫描中的正常形态；
            // 每次扫描都会复现，按详细日志记录，避免日常日志被扫描轨迹占满。
            log::debug!(
                "fuse policy namespace unavailable uid={} app_pid={}",
                uid,
                app_pid
            );
        }
        Some(self.by_uid.read().ok()?.len())
    }

    /// 只登记 mount namespace 维度的策略，不写按 uid 的全局表。
    ///
    /// 供 daemon 自身（uid=0）的直通登记使用：按 [`PolicyRegistry::for_request`] 的查找
    /// 顺序，uid=0 一旦进按 uid 表就会盖住**所有** root 调用方（任何 namespace 的 root
    /// FUSE 请求都先按 uid 命中），破坏「未登记 uid 一律 deny_all」的 fail-closed 边界。
    /// 只写 namespace 表时，其它 namespace 的 uid=0 请求仍然走 deny_all 回退。
    /// 返回 namespace 表大小（>0 即登记成功，供控制通道应答）。
    pub(crate) fn register_namespace_only(&self, config: FuseRedirectConfig) -> Option<usize> {
        let namespace = registered_mount_namespace(&config)?;
        let (app_pid, app_start_time_ticks) = (config.app_pid, config.app_start_time_ticks);
        let policy = Arc::new(RedirectPolicy::new(config)?);
        let (ns_dev, ns_ino, package_name) =
            (namespace.dev, namespace.ino, policy.package_name.clone());
        let table = self
            .by_namespace
            .insert(namespace, policy, app_pid, app_start_time_ticks)?;
        log::info!(
            "fuse policy namespace registered (ns-only) ns={}:{} pkg={} table={}",
            ns_dev,
            ns_ino,
            package_name,
            table
        );
        Some(table)
    }
}

impl PolicyRegistry {
    /// 用会话策略构造注册表。
    ///
    /// `deny_unregistered` 为真时（宿主共享会话），uid 未命中的回退是一份"一律拒绝"策略。
    pub(super) fn new(policy: RedirectPolicy, deny_unregistered: bool) -> Self {
        let session = Arc::new(policy);
        let fallback = if deny_unregistered {
            Arc::new(session.copied_as_deny_all())
        } else {
            Arc::clone(&session)
        };
        let system_fallback = if deny_unregistered {
            Some(Arc::new(session.copied_as_system_fallback()))
        } else {
            None
        };
        Self {
            session,
            by_uid: SharedPolicyTable {
                by_uid: Arc::new(RwLock::new(HashMap::new())),
                by_namespace: NamespacePolicyTable(Arc::new(RwLock::new(HashMap::new()))),
            },
            fallback,
            system_fallback,
        }
    }

    /// 会话绑定策略；用于与调用方身份无关的会话级语义（`init` / `statfs`）。
    pub(super) fn session(&self) -> &RedirectPolicy {
        self.session.as_ref()
    }

    /// 按调用方 uid 与 mount namespace 解析策略；未命中时回退到 [`Self::fallback`]。
    ///
    /// root 子进程通常继承应用的 mount namespace，但其 FUSE 请求 uid 已变成 0。共享宿主
    /// 不能把 uid 0 全局登记到某个应用，否则其它 root 进程会获得错误应用的策略；这里仅在
    /// uid 未命中且请求 uid 为 root 时，用请求 pid 的 mount namespace 精确回到发起该请求的应用策略。
    pub(super) fn for_request(&self, uid: u32, pid: u32) -> Arc<RedirectPolicy> {
        if let Ok(table) = self.by_uid.by_uid.read()
            && let Some(policy) = table.get(&uid)
        {
            return Arc::clone(policy);
        }
        // 未登记请求轨迹（2026-10-25 CI A14 场景 40 排查）：shell mkdir 在宿主
        // 会话上零记录且 system fallback 日志零命中，需要区分「请求未到达引擎」
        // 与「到达但走了未预期分支」。限频打印（64 次一次 + 首次），覆盖所有
        // 未命中请求。
        {
            static UNRESOLVED_TRACE: AtomicU64 = AtomicU64::new(0);
            let seen = UNRESOLVED_TRACE.fetch_add(1, Ordering::Relaxed) + 1;
            if seen == 1 || seen.is_multiple_of(64) {
                log::info!(
                    "fuse policy request trace uid={} pid={} session_pkg={} fallback_deny={}",
                    uid,
                    pid,
                    self.session.package_name,
                    self.fallback.is_deny_all()
                );
            }
        }
        if uid == 0 {
            let namespace = request_mount_namespace(pid);
            if let Some(namespace) = namespace
                && let Some(policy) = self.by_uid.by_namespace.get(&namespace)
            {
                let count = NAMESPACE_POLICY_FALLBACKS.fetch_add(1, Ordering::Relaxed) + 1;
                if count == 1 || count.is_multiple_of(256) {
                    log::info!(
                        "fuse policy namespace fallback uid={} pid={} ns={}:{} pkg={} count={}",
                        uid,
                        pid,
                        namespace.dev,
                        namespace.ino,
                        policy.package_name,
                        count
                    );
                }
                return policy;
            }
            let count = NAMESPACE_POLICY_MISSES.fetch_add(1, Ordering::Relaxed) + 1;
            if count == 1 || count.is_multiple_of(256) {
                let namespace_text = namespace.map_or_else(
                    || "unavailable".to_string(),
                    |value| format!("{}:{}", value.dev, value.ino),
                );
                log::warn!(
                    "fuse policy namespace miss uid={} pid={} ns={} count={}",
                    uid,
                    pid,
                    namespace_text,
                    count
                );
            }
        }
        // 系统 uid（1..应用 uid 起点）请求走系统直通回退：shell/system/媒体服务
        // 的存储访问不经过应用沙盒（本就持有系统级权限），deny_all 回退会让系统
        // 管理操作与系统服务写入在宿主会话上无差别失败。uid 0 保持既有 namespace
        // 精确回退（root 子进程必须经 mount namespace 回到发起应用，不能全局放行）。
        if uid > 0
            && uid < ANDROID_APP_UID_START as u32
            && let Some(system_fallback) = self.system_fallback.as_ref()
        {
            static SYSTEM_FALLBACK_COUNT: AtomicU64 = AtomicU64::new(0);
            let count = SYSTEM_FALLBACK_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
            if count == 1 || count.is_multiple_of(256) {
                log::info!(
                    "fuse policy system fallback uid={} pid={} pkg={} count={}",
                    uid,
                    pid,
                    system_fallback.package_name,
                    count
                );
            }
            return Arc::clone(system_fallback);
        }
        Arc::clone(&self.fallback)
    }

    pub(super) fn for_uid_exact(&self, uid: u32) -> Option<Arc<RedirectPolicy>> {
        self.by_uid
            .by_uid
            .read()
            .ok()
            .and_then(|table| table.get(&uid).cloned())
    }

    /// 按包名反查已登记的属主策略，供宿主共享会话的「系统读取者」路径反解使用：
    /// MediaProvider 等系统读取者按路径访问 `Android/data/<pkg>/**` 时，需要用
    /// 目标应用的属主策略解析后端落点，否则 deny_all 回退必然 ENOENT。
    /// 表规模为已登记应用数（几十级），线性查找代价可忽略。
    pub(super) fn find_owner_policy_by_package(
        &self,
        package_name: &str,
    ) -> Option<Arc<RedirectPolicy>> {
        let table = self.by_uid.by_uid.read().ok()?;
        table
            .values()
            .find(|policy| policy.package_name == package_name)
            .cloned()
    }

    /// 取出可写表句柄，交给宿主会话的控制通道在运行期登记应用策略。
    pub(super) fn shared_table(&self) -> SharedPolicyTable {
        self.by_uid.clone()
    }
}

fn registered_mount_namespace(config: &FuseRedirectConfig) -> Option<NamespaceIdentity> {
    let expected_start = config.app_start_time_ticks?;
    if crate::platform::process_start_time_ticks(config.app_pid) != Some(expected_start) {
        return None;
    }
    crate::mount_ledger::namespace_identity(config.app_pid)
}

fn request_mount_namespace(pid: u32) -> Option<NamespaceIdentity> {
    let pid = i32::try_from(pid).ok()?;
    crate::mount_ledger::namespace_identity(pid)
}

impl RedirectPolicy {
    pub(super) fn new(config: FuseRedirectConfig) -> Option<Self> {
        // 指纹须在任何 config 字段被 move 前计算。
        let fingerprint = super::config::fuse_config_policy_fingerprint(&config);
        let user_id = config.user_id();
        let storage_root = paths::storage_user_root_for_user(user_id);
        let mount_root = super::config::fuse_mount_point(&config, user_id);
        let mount_rel = paths::relative_child_path(&mount_root, &storage_root)
            .unwrap_or("")
            .trim_matches('/')
            .to_string();
        let real_root = real_backend_root_for_config(&config, user_id);
        let view_lifted = Self::is_lifted_view_root(&mount_root);
        // 共享宿主直通和未配置应用的监视专用会话都不做任何重定向，`redirect_target`
        // 可以是整个存储根。按子路径推导重定向根对"根本身"返回 None，沿用普通流程会
        // 把这两类合法直通配置误判为非法，导致宿主策略拒绝 UID，应用看不到共享存储。
        // 两种模式都把重定向根指向真实根：即使某条路径意外走到重定向分支，落点仍是真实
        // 后端，不会凭空多出一层沙盒目录，也不需要创建任何目录。
        let redirect_storage = paths::resolve_user_path(
            &paths::resolve_placeholders(
                &paths::normalize(&config.redirect_target),
                &config.app_data_dir,
                &config.redirect_target,
            ),
            user_id,
        );
        let is_mapping_root_passthrough = config.is_mapping_mode_only
            && config.path_mappings.is_empty()
            && config.sandboxed_paths.is_empty()
            && paths::eq_ignore_case(&redirect_storage, &storage_root);
        let redirect_root_string = if config.is_passthrough_host
            || config.is_monitor_only
            || is_mapping_root_passthrough
        {
            real_root.to_string_lossy().to_string()
        } else {
            let redirect_root_string =
                paths::storage_to_data_media_for_user(&redirect_storage, user_id)
                    .unwrap_or_default();
            if redirect_root_string.is_empty() {
                log::error!("fuse redirect target invalid: {}", config.redirect_target);
                return None;
            }
            let redirect_root_uid = if crate::metadata_repair::enabled() {
                config.uid
            } else {
                -1
            };
            let existed_redirect_root = fs::is_directory(&redirect_root_string);
            if !fs::create_directory(&redirect_root_string, redirect_root_uid)
                && !fs::is_directory(&redirect_root_string)
            {
                // errno 区分失败类别：EACCES/EPERM/ENOKEY/ENOTCONN 是开机竞态
                // （sepolicy 未就绪、FBE CE 密钥未解锁，30 秒周期重试可自愈；
                // 真机实测开机 +15s 曾 42 包同秒 ENOKEY 失败），ENOTDIR/EEXIST
                // 则是路径被普通文件占用等配置或环境错误，需要用户侧介入。
                let errno = fs::last_create_directory_errno();
                if fs::errno_is_transient_boot_race(errno) {
                    log::warn!(
                        "fuse redirect target mkdir deferred (boot race): {} errno={} {}",
                        redirect_root_string,
                        errno,
                        crate::platform::errno::text(errno)
                    );
                } else {
                    log::error!(
                        "fuse redirect target mkdir failed: {} errno={} {}",
                        redirect_root_string,
                        errno,
                        crate::platform::errno::text(errno)
                    );
                }
                return None;
            }
            fix_mapped_dir_metadata(&redirect_root_string, config.uid);
            // 本次初始化新建的私有树重定向根按原生语义补 chmod：create_directory
            // 的 mkdir(0755) 受 daemon umask 与 setgid 继承影响，会落下 2750 这类
            // 非原生形态（2026-10-21 实测）；既有目录仍交 fix_mapped 的
            // keep-existing 守卫保留。
            if !existed_redirect_root
                && let Some(user_id) =
                    paths::extract_user_id_from_data_media_path(&redirect_root_string)
                && is_android_private_backend_path(&redirect_root_string, user_id)
            {
                let c_root = CString::new(redirect_root_string.as_str()).ok();
                if let Some(c_root) = c_root {
                    // SAFETY: c_root 在调用期间保持有效并以 NUL 结尾。
                    let _ = unsafe { libc::chmod(c_root.as_ptr(), 0o2770) };
                }
            }
            redirect_root_string
        };

        // 重定向根的视图形态（相对存储根）：sdcard 形态重定向时为
        // Android/data/<pkg>/sdcard。直通/监视会话的重定向根就是存储根，此处为空串。
        // 应用视图对重定向根自身的再进入由 backend_for_relative 折叠回根下解析。
        let redirect_view_rel = paths::relative_child_path(&redirect_storage, &storage_root)
            .unwrap_or_default()
            .trim_matches('/')
            .to_string();
        // 监视/直通会话的重定向根是存储根，sandboxed_paths 命中时宿主面需要把
        // backend 换到该应用私有 sdcard 沙盒根（否则 native 层创建绕过沙盒直落
        // 真实路径——2026-10-21 用户反馈的 .xlDownload 侧漏）。普通重定向会话的
        // 重定向根本身就是沙盒根，走既有 redirect_backend_for_rel 即可。
        let sandbox_backend_root = if config.is_mapping_mode_only && redirect_view_rel.is_empty() {
            Some(PathBuf::from(format!(
                "{}/Android/data/{}/sdcard",
                // 宿主面 backend 根必须走锚点：原路径可能被传播副本覆盖（见
                // data_media_user_root_for_current_ns 文档），沙盒直落解析同样
                // 会命中自家连接的 dentry 重验证。
                paths::data_media_user_root_for_current_ns(user_id),
                config.package_name
            )))
        } else {
            None
        };

        let mut path_mappings = resolve_path_mappings(
            &config.path_mappings,
            user_id,
            &storage_root,
            &config.app_data_dir,
            &config.redirect_target,
        );
        sort_path_mappings_shortest_request_first(&mut path_mappings);

        let rule_prefixes =
            build_rule_prefixes(&config, &path_mappings, user_id, &storage_root, &mount_root);

        // FUSE 与 namespace fallback 保持一致：通配只读规则收敛到具体父目录，
        // 确保通配根目录下未命中具体子目录的访问仍不会绕过只读边界。
        let normalized_read_only_paths = super::normalize_rule_list(
            crate::fuse_redirect::config::expand_namespace_fallback_rules(
                config.uid,
                &config.read_only_paths,
            ),
            user_id,
        );
        let (read_only_paths, read_only_excluded_paths) =
            paths::split_exclusion_rules(&normalized_read_only_paths);
        let read_only_excluded_paths =
            paths::overlapping_exclusion_rules(&read_only_paths, &read_only_excluded_paths);

        let allowed_real_paths = super::normalize_rule_list(config.allowed_real_paths, user_id);
        let excluded_real_paths = super::normalize_rule_list(config.excluded_real_paths, user_id);
        let (sandboxed_includes, sandboxed_excludes) =
            paths::split_exclusion_rules(&config.sandboxed_paths);
        let sandboxed_paths = super::normalize_rule_list(sandboxed_includes, user_id);
        let sandboxed_excluded_paths = super::normalize_rule_list(sandboxed_excludes, user_id);
        let allowed_real_index = RuleIndex::new(&allowed_real_paths);
        let excluded_real_index = RuleIndex::new(&excluded_real_paths);
        let sandboxed_index = RuleIndex::new(&sandboxed_paths);
        let sandboxed_excluded_index = RuleIndex::new(&sandboxed_excluded_paths);
        let read_only_index = RuleIndex::new(&read_only_paths);
        let read_only_excluded_index = RuleIndex::new(&read_only_excluded_paths);
        // 判定期常量上移（见字段文档）：这两组根与请求无关，只在策略建成时算一次。
        let own_private_roots = [
            format!("Android/data/{}", config.package_name),
            format!("Android/media/{}", config.package_name),
            format!("Android/obb/{}", config.package_name),
        ];
        let shared_public_roots = [
            paths::data_media_user_root_for_user(user_id),
            real_storage_anchor_for_user(user_id),
            real_root.to_string_lossy().to_string(),
        ];
        let all_literal_rule_paths: Vec<String> = allowed_real_paths
            .iter()
            .chain(excluded_real_paths.iter())
            .chain(read_only_paths.iter())
            .chain(read_only_excluded_paths.iter())
            .chain(sandboxed_paths.iter())
            .chain(sandboxed_excluded_paths.iter())
            .cloned()
            .collect();
        let has_wildcard_rules = all_literal_rule_paths
            .iter()
            .any(|rule| paths::contains_wildcards(rule))
            || path_mappings
                .iter()
                .any(|mapping| paths::contains_wildcards(&mapping.request_path));

        Some(Self {
            package_name: config.package_name,
            uid: config.uid,
            user_id,
            storage_root,
            mount_rel,
            view_lifted,
            real_root,
            private_real_root: PathBuf::from(paths::data_media_user_root_for_current_ns(user_id)),
            redirect_root: PathBuf::from(redirect_root_string),
            redirect_view_rel,
            own_private_roots,
            shared_public_roots,
            all_literal_rule_paths,
            has_wildcard_rules,
            sandbox_backend_root,
            rule_prefixes,
            allowed_real_paths,
            read_only_paths,
            allowed_real_index,
            excluded_real_index,
            sandboxed_index,
            sandboxed_excluded_index,
            read_only_index,
            read_only_excluded_index,
            path_mappings,
            is_mapping_mode_only: config.is_mapping_mode_only,
            is_monitor_only: config.is_monitor_only,
            is_file_monitor_enabled: config.is_file_monitor_enabled,
            deny_all: false,
            is_system_fallback: false,
            fingerprint,
        })
    }

    /// 复制一份"一律拒绝"策略，用作宿主会话未登记 uid 的回退。
    ///
    /// 只复制规则数据并翻转拒绝标志，不重复执行构造期副作用（目录准备、元数据修复），
    /// 因此不会因为"多一份策略"而在存储上留下任何痕迹。
    fn copied_as_deny_all(&self) -> Self {
        Self {
            deny_all: true,
            ..self.clone()
        }
    }

    /// 系统 uid 直通回退策略：解除 deny_all 并打上系统回退标记。
    ///
    /// 生成物仅用于 [`PolicyRegistry::system_fallback`]；重定向规则、监视开关等
    /// 会话级语义与宿主会话一致，确保系统请求的落点/记录与宿主视图等价。
    fn copied_as_system_fallback(&self) -> Self {
        Self {
            deny_all: false,
            is_system_fallback: true,
            ..self.clone()
        }
    }

    pub(super) fn is_deny_all(&self) -> bool {
        self.deny_all
    }

    pub(super) fn backend_for_relative(
        &self,
        rel: &str,
        operation: OperationKind,
    ) -> Option<BackendPath> {
        let resolved = self.resolve_relative(rel, operation);
        self.probe_lifted_view_resolution(rel, operation, resolved.as_ref());
        resolved
    }

    /// 视图根上提后，视图根下非本用户子树（`obb`、其它用户号）的直通解析。
    ///
    /// 这些子树在基线视图里是**普通目录**（不是独立挂载），必须能读到；它们在重定向视图里
    /// 没有对应后端，所以直通到系统视图，不经过任何重定向规则。
    ///
    /// 路径必须按"每个用户各自一个视图根"来落：
    /// - `obb` 属于**本用户**的 emulated 根 → `/mnt/user/<self>/emulated/obb/...`；
    /// - 其它用户号 `<u>` → `/mnt/user/<u>/emulated/...`（那才是该用户的视图根；
    ///   写成 `<self>/emulated/<u>` 会落到本用户视图里的同名字录，真机实测是空目录）。
    ///
    /// **不设只读**：本模块不改变系统原有能力。基线里普通应用能否读写这些位置由
    /// MediaProvider 自己的策略决定；这里若强行加只读，等于让正常应用失去它本来就有的
    /// 能力（真机 2026-11-02 实测：`obb` 在原系统里是可写的，只读直通会让 OBB 安装失败）。
    /// 该 rel 是否落在视图根下"非本用户"的直通子树（`obb` 或其它用户号）。
    ///
    /// 供 readdir 判断是否要绕过策略候选收集：直通子树在这两个策略后端上没有目录，
    /// 按常规收集恒为空，必须直接枚举直通后端。
    pub(super) fn is_foreign_view_rel(&self, rel: &str) -> bool {
        let head = rel.split('/').next().unwrap_or_default();
        head == "obb" || head.parse::<i32>().is_ok_and(|u| u != self.user_id)
    }

    fn passthrough_foreign_view_rel(&self, rel: &str) -> Option<BackendPath> {
        let rel = sanitize_relative(rel)?;
        if rel.is_empty() {
            return None;
        }
        let head = rel.split('/').next().unwrap_or_default();
        if head.is_empty() {
            return None;
        }
        // 直通目标是**系统视图根下的同一相对路径**：`obb` 与其它用户目录在系统视图里
        // 可能是独立挂载（`/storage/emulated/obb` 是 OBB 的 FUSE 挂载），按父视图拼路径
        // 取不到（真机实测 ENOENT）。会话进程自己的命名空间里 `/storage/emulated` 仍是
        // 系统 MediaProvider/OBB 视图，不会回到本会话（本会话挂在 FUSE_HOST_MOUNT_POINT）。
        // 只读：应用域自检实测基线行为——`obb` 写入失败（EFAULT）、其它用户目录可读 13 项
        // 但写入 EPERM。这里放开写会让应用拿到原生下没有的能力，属于"改变系统原有语义"，
        // 所以两者都按只读直通，与基线一致（OBB 安装走 `Android/obb/<pkg>`，不经过这里）。
        if head == "obb" {
            return Some(BackendPath {
                rel: rel.to_string(),
                path: PathBuf::from(paths::join("/storage/emulated", &rel)),
                is_read_only: true,
                is_shared_public_backend: false,
                is_app_private_backend: false,
            });
        }
        if let Some(other_user) = head.parse::<i32>().ok().filter(|u| *u != self.user_id) {
            // 其它用户：目标是**那个用户自己的视图根**（`/mnt/user/<u>/emulated/<u>`）。
            // 走 `/storage/emulated/<u>` 会落到本会话对系统视图的请求上（uid 0 无策略），
            // 应用域自检实测表现为"目录可进但列表为空"。
            let rest = rel.strip_prefix(head).unwrap_or("").trim_start_matches('/');
            let root = format!("/mnt/user/{other_user}/emulated/{other_user}");
            let path = if rest.is_empty() {
                root
            } else {
                paths::join(&root, rest)
            };
            return Some(BackendPath {
                rel: rel.to_string(),
                path: PathBuf::from(path),
                is_read_only: true,
                is_shared_public_backend: false,
                is_app_private_backend: false,
            });
        }
        None
    }

    /// 该挂载点是否已是"上提一层"的视图根（P5-c）。
    ///
    /// 判据只看挂载点形态：`…/emulated` 是上提后的视图根，`…/emulated/<user>` 是传统
    /// 用户目录级视图根。用形态而不是另开配置项，是为了让开关与真实挂载点不可能漂移。
    pub(super) fn is_lifted_view_root(mount_root: &str) -> bool {
        mount_root.trim_end_matches('/').ends_with("/emulated")
    }

    /// 视图根本身对应的相对路径段（P5：`…/emulated` 这一级）。
    ///
    /// 视图根上提一层后，挂载点从 `<alias>/emulated/<user>` 变成 `<alias>/emulated`，
    /// 于是每个请求的相对路径都多了一段 `<user>`：`Download/a` → `0/Download/a`。
    /// 这里给出"剥掉本用户段"的纯函数形式，既供真实解析使用，也供下面的等价性探针复用。
    ///
    /// 返回 `None` 表示首段不是本用户（其它用户目录、`obb` 等）：这些项在 P5 里直通系统
    /// 视图，不参与重定向解析，调用方必须显式区分，不能当成"空路径"处理。
    pub(super) fn lifted_view_rel<'a>(&self, rel: &'a str) -> Option<&'a str> {
        let trimmed = rel.trim_start_matches('/');
        let (head, rest) = match trimmed.split_once('/') {
            Some((head, rest)) => (head, rest),
            None => (trimmed, ""),
        };
        if head.is_empty() || head.parse::<i32>().ok() != Some(self.user_id) {
            return None;
        }
        Some(rest)
    }

    /// 等价性探针：把当前（视图根在用户目录级）的解析结果，与"视图根上提一层"口径下的
    /// 解析结果逐条比对，只在 debug 日志开启时工作。
    ///
    /// P5-c 的改动核心是让 `<user>/…` 与今天的 `…` 解析到同一个后端。这条探针就是切换前的
    /// 验收尺：真机上把规则铺满跑一轮，差异必须为 0，否则说明剥段会改变判定（自嵌套折叠、
    /// 映射源/目标、沙箱与只读判定都在这条路径上），切挂载点之前必须先修平。
    fn probe_lifted_view_resolution(
        &self,
        rel: &str,
        operation: OperationKind,
        legacy: Option<&BackendPath>,
    ) {
        if !crate::logging::is_debug_logging_enabled() || self.deny_all {
            return;
        }
        let lifted_rel = format!("{}/{}", self.user_id, rel.trim_start_matches('/'));
        let Some(stripped) = self.lifted_view_rel(&lifted_rel) else {
            log::warn!("p5 probe lift mismatch rel={} lifted={}", rel, lifted_rel);
            return;
        };
        if stripped != rel.trim_start_matches('/') {
            log::warn!(
                "p5 probe lift roundtrip rel={} lifted={} stripped={}",
                rel,
                lifted_rel,
                stripped
            );
            return;
        }
        let lifted = self.resolve_relative(stripped, operation);
        let same = match (legacy, lifted.as_ref()) {
            (None, None) => true,
            (Some(a), Some(b)) => a.path == b.path,
            _ => false,
        };
        if !same {
            log::warn!(
                "p5 probe diff rel={} legacy={:?} lifted={:?}",
                rel,
                legacy.map(|backend| backend.path.display().to_string()),
                lifted
                    .as_ref()
                    .map(|backend| backend.path.display().to_string())
            );
        }
    }

    /// 相对路径 → 后端路径的唯一实现（P5 前后口径共用，探针与真实解析都走这里）。
    fn resolve_relative(&self, rel: &str, operation: OperationKind) -> Option<BackendPath> {
        // 拒绝策略先于任何路径解析生效：所有调用点（lookup/getattr/create/write/readdir/…）
        // 都把 `None` 当作失败处理，因此未登记调用方既读不到真实内容，也写不进任何位置。
        if self.deny_all {
            return None;
        }
        // P5-c：视图根上提后，每个请求的相对路径都多一段 `<user>`。剥掉本用户段后与原口径
        // 等价（`p5 probe diff = 0` 已真机验证）。
        //
        // 三类剩余路径必须分开处理，混在一起就会出现"根目录 ENOENT"或"`obb` 凭空消失"：
        // - rel 为空：视图根自身，等价于本用户存储根（挂载点上的 dentry 就是它）；
        // - 首段是本用户：剥段后走原逻辑；
        // - 首段是 `obb` / 其它用户号：**直通**系统视图（它们在基线里是普通目录而不是独立
        //   挂载，若在这里 ENOENT，就与"隐藏"目标正好相反——基线能看到的东西我们看不到）。
        let rel = if self.view_lifted {
            match self.lifted_view_rel(rel) {
                Some(rest) => rest,
                None if rel.trim_matches('/').is_empty() => "",
                None => return self.passthrough_foreign_view_rel(rel),
            }
        } else {
            rel
        };
        let rel = sanitize_relative(rel)?;
        // 自嵌套折叠：应用视图对重定向根自身的再进入（如 sdcard 形态重定向下的
        // Android/data/<pkg>/sdcard/<rest>）与根下 <rest> 指向同一后端，但决策路径不同，
        // 镜像子树会被反复再映射、逐层自嵌套（真机实测 70+ 层直到 ENAMETOOLONG，
        // 文件监视树修复预算反复打满）。剥掉重定向根的视图前缀后按剩余路径解析，
        // 嵌套层与根层从此等价，物理层不再生长。
        let full_rel = self.full_storage_rel(&rel);
        let rel = self
            .strip_redirect_view_prefix(&full_rel)
            .map_or(rel, |stripped| self.rel_for_full_storage_rel(&stripped));
        let storage_path = self.storage_path_for_rel(&rel);
        let resolved_storage_path = paths::normalize(&storage_path);
        let decision = self.backend_decision(&resolved_storage_path, operation);
        let own_mapping_target = decision.own_mapping_target.as_deref();
        if own_mapping_target.is_some() {
            // 本应用经自身映射访问了该视图路径：登记交接信号。应用随后通过
            // FileProvider 等机制把该路径交给其它应用时，对方会话可以据此在
            // 窗口内完成跨应用只读解析（见下方跨应用别名兜底）。
            record_own_mapped_handoff(&resolved_storage_path);
        }
        // 应用 uid 的 Real 直写门控：宿主会话数据面直连 f2fs 后端，原生
        // MediaProvider 对「应用写自有私有目录/公共媒体集合之外」的拒绝判定被
        // 绕过，应用借此拿到 legacy 式的根目录写能力（2026-10-27 真机实证：
        // 支付宝在存储根创建 `alipay/`、微信创建 `tencent/`，原生下这些 mkdir
        // 会被 MP 拒绝）。这里按原生语义收紧：应用会话（非系统回退、非系统
        // 代写）的写操作只有落在自有私有目录、自身映射目标、配置放行目录、
        // 公共媒体集合、`Android/media` 共享子树或同 UID 组兄弟包名的私有目录
        // 时才允许 Real 直写，其余一律拒绝——与「完全不使用模块」时的原生行为
        // 对齐。读操作与系统会话不受影响。
        if decision.kind == BackendKind::Real
            && matches!(operation, OperationKind::Write)
            && !self.is_system_fallback
            && !is_system_write_delegate_session(&self.package_name)
            && own_mapping_target.is_none()
            && !self.is_own_private_storage_path(&resolved_storage_path)
            && !self.matches_any(&self.allowed_real_index, &resolved_storage_path)
            && !is_native_public_media_path(&resolved_storage_path)
            && !is_shared_media_subtree_write_path(&resolved_storage_path)
            && !is_same_uid_private_write_path(&resolved_storage_path, self.uid)
        {
            // 被拦的写多是应用反复重试同一个根目录 mkdir（支付宝/微信启动时都会刷），
            // 逐次落 warn 会挤占 running.log 的 2MB 轮转窗口；首条全量、之后每 256 次
            // 留一条并带累计计数，足以判定「谁在越权写、频率多高」。
            static WRITE_LEAK_BLOCKED_COUNT: AtomicU64 = AtomicU64::new(0);
            let seen = WRITE_LEAK_BLOCKED_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
            if seen == 1 || seen.is_multiple_of(256) {
                log::warn!(
                    "fuse host write leak blocked pkg={} uid={} path={} seen={}",
                    self.package_name,
                    self.uid,
                    resolved_storage_path,
                    seen
                );
            }
            return None;
        }
        let mut backend = match decision.kind {
            BackendKind::Denied => return None,
            BackendKind::Real => match &own_mapping_target {
                Some(mapped_target) => {
                    self.backend_path_for_storage(mapped_target, BackendKind::Real)?
                }
                None => self.real_backend_for_rel(&rel),
            },
            BackendKind::Redirect => {
                if decision.is_sandbox
                    && let Some(sandbox_root) = &self.sandbox_backend_root
                {
                    sandbox_root.join(&rel)
                } else {
                    self.redirect_backend_for_rel(&rel)
                }
            }
        };

        // 跨应用只读别名兜底：应用 A 把自身映射视图形态的文件路径交给应用 B 时
        // （fd 的 d_path 保留 A 会话里的视图名），B 的会话没有 A 的映射规则，按该
        // 路径的 stat/open 全部落 ENOENT（真机：夸克把 QuarkDownloads 下的 APK 交给
        // R-安装，安装器读不到元数据，安装面板信息空白但安装本身走 fd 流不受影响）。
        // 这里在 B 的 Read 未命中真实后端时，以「A 最近经自身映射访问过同一路径或
        // 其祖先」为门控信号，按 A 的映射规则换算出真实后端路径完成只读解析：
        // - 写操作、目录列举候选集、自身映射命中与真实存在的路径都不受影响；
        // - 门控不命中时本分支零动作，无关应用拼出的视图路径依旧 ENOENT，与改动
        //   前完全一致；即便信号在窗口内，能读到的也只是真实后端上本就可见的内容。
        if matches!(operation, OperationKind::Read)
            && decision.kind == BackendKind::Real
            && own_mapping_target.is_none()
            && has_recent_cross_app_handoff(&resolved_storage_path)
            && !backend.exists()
            && let Some(alias_target) = self.resolve_cross_app_read_alias(&resolved_storage_path)
            && let Some(alias_backend) =
                self.backend_path_for_storage(&alias_target, BackendKind::Real)
            && alias_backend.exists()
        {
            log::debug!(
                "fuse cross-app alias read pkg={} uid={} path={} alias={} fp={:016x}",
                self.package_name,
                self.uid,
                resolved_storage_path,
                alias_backend.display(),
                self.fingerprint
            );
            backend = alias_backend;
        }

        // 分享应用传递的文件路径时，目标应用的 scoped FUSE 仍会套用自身的
        // sandboxed_paths。若发送方文件尚未在目标应用沙箱中建立同名副本，目标
        // 应用会得到一个存在的重定向目录，却无法打开实际文件，表现为 QQ/微信
        // 分享面板没有文件或发送失败。对只读的具体文件保留沙箱优先；仅当重定向
        // 后端不存在、真实文件存在且路径命中沙箱规则时，回退到公共真实后端，
        // 让 Android 已授予的 content/file URI 能在目标 namespace 中完成读取。
        if matches!(operation, OperationKind::Read)
            && decision.kind == BackendKind::Redirect
            && self.matches_any(&self.sandboxed_index, &resolved_storage_path)
            && !self.matches_any(&self.sandboxed_excluded_index, &resolved_storage_path)
        {
            let real_backend = self.real_backend_for_rel(&rel);
            if !backend.exists() && real_backend.is_file() {
                log::debug!(
                    "fuse share read fallback pkg={} path={} backend={}",
                    self.package_name,
                    resolved_storage_path,
                    real_backend.display()
                );
                backend = real_backend;
            }
        }

        let is_shared_public_backend = self.is_shared_public_backend_path(&backend);
        let is_app_private_backend = matches!(decision.kind, BackendKind::Real)
            && self.is_own_private_storage_path(&resolved_storage_path);
        Some(BackendPath {
            rel,
            path: backend,
            is_read_only: decision.is_read_only,
            is_shared_public_backend,
            is_app_private_backend,
        })
    }

    pub(super) fn resolve_mapping(&self, storage_path: &str) -> Option<String> {
        if self.path_mappings.is_empty() {
            return None;
        }
        // 链式映射：父映射的结果可能又命中另一条映射（场景 37 的契约「父映射结果继续命中
        // 子映射」）。bind 布局下两层挂载天然串联，而 FUSE 只在策略层解析，必须迭代到不动
        // 点——只换一跳的话，中间路径在后端并不存在，应用侧只会看到 ENOENT。
        //
        // 迭代有上限并检测双步振荡：映射是手写配置，`A→B` 与 `B→A` 这类环会让解析永不收敛。
        // 命中任意一条即算「映射命中」（与单跳语义一致），返回的是**末跳**目标——只读判定与
        // 直写门控都基于它，那才是真实落点。
        let mut current: Option<String> = None;
        let mut previous: Option<String> = None;
        let mut hit = false;
        for _ in 0..MAX_MAPPING_HOPS {
            let path = current.as_deref().unwrap_or(storage_path);
            let mut candidate: Option<(String, bool)> = None;
            for mapping in self.path_mappings.iter().rev() {
                if !paths::matches(&mapping.request_path, path, true) {
                    continue;
                }
                // 目标落在自己请求路径的**子树**内（自嵌套映射）时只能生效一次：bind 布局
                // 下这条规则只在可见路径挂一层，后端路径不会再被自身重新映射。
                // 判据必须按路径分段比较，不能按字符串前缀——`Download/SrtPriority` 与
                // `Download/SrtPriorityMapped` 仅共享前缀，并不是父子关系（场景 15 回归）。
                let self_nested = paths::is_same_or_child(
                    mapping.final_path.trim_end_matches('/'),
                    mapping.request_path.trim_end_matches('/'),
                );
                let next = paths::child_suffix(path, &mapping.request_path).map_or_else(
                    || mapping.final_path.clone(),
                    |suffix| format!("{}{}", mapping.final_path.trim_end_matches('/'), suffix),
                );
                candidate = Some((next, self_nested));
                break;
            }
            let Some((next, self_nested)) = candidate else {
                break;
            };
            hit = true;
            // 先落这一跳，再判断要不要继续：终止条件只决定「还有没有下一跳」，
            // 不能把已经解析出的落点丢掉（否则等同于映射未命中，写到请求路径上）。
            let stop = next == path || self_nested || previous.as_deref() == Some(next.as_str());
            previous = current;
            current = Some(next);
            if stop {
                break;
            }
        }
        if !hit {
            return None;
        }
        current.or_else(|| Some(storage_path.to_string()))
    }

    /// 在其它已登记应用策略的映射里解析跨应用只读别名目标。
    ///
    /// 遍历宿主进程按 uid 策略表中**其它应用**的 `path_mappings`，取请求侧命中的
    /// 最长规则换算目标路径；无匹配返回 `None`。调用方必须已确认 Read 兜底前提
    /// （自身映射未命中、真实后端不存在、交接信号在窗口内）。
    fn resolve_cross_app_read_alias(&self, storage_path: &str) -> Option<String> {
        let guard = CROSS_SESSION_POLICY_TABLE.lock().ok()?;
        let table = guard.as_ref()?;
        let by_uid = table.by_uid.read().ok()?;
        let mut matched: Option<(&PathMapping, usize)> = None;
        for (uid, policy) in by_uid.iter() {
            if *uid == self.uid.cast_unsigned() {
                continue;
            }
            for mapping in &policy.path_mappings {
                if !paths::matches(&mapping.request_path, storage_path, true) {
                    continue;
                }
                let request_len = mapping.request_path.len();
                let is_longer = match &matched {
                    Some((_, best_len)) => request_len > *best_len,
                    None => true,
                };
                if is_longer {
                    matched = Some((mapping, request_len));
                }
            }
        }
        let (mapping, _) = matched?;
        let Some(suffix) = paths::child_suffix(storage_path, &mapping.request_path) else {
            return Some(mapping.final_path.clone());
        };
        Some(format!(
            "{}{}",
            mapping.final_path.trim_end_matches('/'),
            suffix
        ))
    }

    fn is_read_only(&self, storage_path: &str, mapped_target: Option<&str>) -> bool {
        if let Some(mapped_target) = mapped_target {
            if self.matches_any(&self.excluded_real_index, mapped_target) {
                return false;
            }
            if self.matches_any(&self.read_only_excluded_index, mapped_target) {
                return false;
            }
            return self.matches_any(&self.read_only_index, mapped_target);
        }
        if self.matches_any(&self.excluded_real_index, storage_path) {
            return false;
        }
        if self.matches_any(&self.read_only_excluded_index, storage_path) {
            return false;
        }
        if self.matches_any(&self.read_only_index, storage_path) {
            return true;
        }
        // 通配只读规则在 FUSE 中也以其具体父目录作为安全边界；这样未命中
        // 通配子目录的访问不会因后端切换而落入私有重定向路径。
        self.read_only_paths.iter().any(|rule| {
            paths::contains_wildcards(rule)
                && paths::wildcard_policy_fallback_parent(rule, &self.storage_root)
                    .is_some_and(|parent| paths::is_same_or_child(storage_path, &parent))
        })
    }

    fn backend_decision(&self, storage_path: &str, operation: OperationKind) -> BackendDecision {
        // 映射解析只做一次：只读判定、沙盒优先级、后端解析三处都要用同一结果。
        let own_mapping_target = self.resolve_mapping(storage_path);
        let is_read_only = self.is_read_only(storage_path, own_mapping_target.as_deref());
        let mapping_hit = own_mapping_target.is_some();
        // sandboxed_paths 优先于监视/直通会话短路：系统代写组件（共享 media uid
        // 等监视会话）对配置沙盒路径的访问也必须重定向进私有沙盒，否则 native
        // 层创建会绕过沙盒直落真实路径。命中与排除的判定口径与下方
        // mapping_mode_only 分支保持一致。映射优先于沙盒（场景 15 契约）：命中
        // 映射规则的路径由 Real 分支按映射目标解析，沙盒只接管未命中映射的路径
        // ——此前沙盒判定整体前置曾把「映射+沙盒双命中」劫进私有沙盒根。
        let is_sandbox = self.is_mapping_mode_only
            && !mapping_hit
            && self.matches_any(&self.sandboxed_index, storage_path)
            && !self.matches_any(&self.sandboxed_excluded_index, storage_path);
        // 系统代写代理对其它应用私有目录的访问按真实落点放行（见
        // is_foreign_private_storage_path 注释）；放在 else-if 链的 Real 分支
        // 里统一收口，避免出现同体分支。
        let delegate_foreign_private = !is_sandbox
            && is_system_write_delegate_session(&self.package_name)
            && self.is_foreign_private_storage_path(storage_path);
        // 监视与仅映射会话原本会把 Android/data|obb 私有目录直接落到真实根。
        // 他包目录按原生语义整体拒绝（ENOENT）；裸 Android/data|obb 节点保持原生
        // 可见性（stat 成功，列目录与读写探测由 callbacks 回 EACCES），也不会被
        // sandboxed_paths 吸入沙盒；显式 path_mappings 命中时保持「映射优先」
        // （场景 15 契约），系统直通与代写会话例外。
        let android_private = if (self.is_monitor_only || self.is_mapping_mode_only) && !mapping_hit
        {
            self.android_private_access(storage_path)
        } else {
            AndroidPrivateAccess::Allowed
        };
        let kind = if android_private == AndroidPrivateAccess::Foreign {
            BackendKind::Denied
        } else if android_private == AndroidPrivateAccess::BareNode {
            BackendKind::Real
        } else if is_sandbox {
            BackendKind::Redirect
        } else if self.is_monitor_only
            || mapping_hit
            || self.is_own_private_storage_path(storage_path)
        {
            BackendKind::Real
        } else if self.is_mapping_mode_only {
            if self.is_foreign_private_storage_path(storage_path)
                && !is_system_write_delegate_session(&self.package_name)
            {
                BackendKind::Redirect
            } else {
                BackendKind::Real
            }
        } else if self.matches_any(&self.excluded_real_index, storage_path) {
            BackendKind::Redirect
        } else if self.matches_any(&self.read_only_excluded_index, storage_path)
            || self.matches_any(&self.allowed_real_index, storage_path)
            || self.is_shared_media_subtree_path(storage_path)
            || delegate_foreign_private
            // backend 路由必须与 Real 写入门控共用同一套原生公共目录判据。
            // 否则标准公共目录会先被放进 Redirect backend，后续 rename/write
            // 虽然对应用返回成功，却永远不会进入系统 MediaProvider 视图。
            || is_native_public_media_path(storage_path)
            || matches!(operation, OperationKind::Read)
                && (is_read_only || self.has_real_child_rule(storage_path))
        {
            BackendKind::Real
        } else {
            BackendKind::Redirect
        };
        BackendDecision {
            kind,
            is_read_only,
            is_sandbox,
            own_mapping_target,
        }
    }

    fn matches_any(&self, index: &RuleIndex, storage_path: &str) -> bool {
        let pending_display_path = paths::media_store_pending_display_path(storage_path);
        index.matches(storage_path)
            || pending_display_path
                .as_deref()
                .is_some_and(|display_path| index.matches(display_path))
    }

    // 应用自己包名的私有目录（Android/data|media|obb/<pkg>）属于 app-specific
    // 外部存储，由系统 MediaProvider 直接映射到 /data/media/<user>，本就不该被
    // 重定向。若把它们当公共路径重定向，会落到 redirect_target 下再套一层
    // sdcard/，应用保存或下载到自己私有目录的文件会丢失可见性。这里在决策层
    // 直接判 Real，后续 real_backend_root_for_storage_rel 会自然选 private_real_root
    // 直连 f2fs，无需新增挂载点。
    fn is_own_private_storage_path(&self, storage_path: &str) -> bool {
        let Some(relative) = paths::relative_child_path(storage_path, &self.storage_root) else {
            return false;
        };
        self.own_private_roots
            .iter()
            .any(|root| paths::matches(root, relative, true))
    }

    /// 目录级短路判定（对齐原生 FuseDaemon「一次枚举」的形态）：
    /// 父目录下不存在任何**严格位于其下**的规则/映射、且不跨越自有私有根边界时，
    /// 全部子项的路由结果必然等于「父目录后端 join 子项名」，readdir 可以免去
    /// 每条目一次的完整路由。
    ///
    /// 判定口径：
    /// - 规则等于父目录或其祖先 → 父子同判（精确索引沿祖先链回溯），允许短路；
    /// - 规则严格位于父目录之下 → 只有部分子项命中，放弃短路；
    /// - 映射命中父目录（或其祖先）→ 子项按同一映射换算出「映射后端 join 子项名」，
    ///   与父后端 join 一致，允许短路；映射严格位于父目录之下 → 放弃；
    /// - 父目录本身是某个 `Android/data|media|obb/<pkg>` 的严格前缀 → 子项会跨越
    ///   私有/公共真实根分流，放弃（父目录在私有根之内或相等则不受影响）；
    /// - 通配规则与文本前缀关系不可靠 → 一律放弃；存储根自身也放弃（条目少）。
    pub(super) fn children_route_uniformly(&self, parent_rel: &str) -> bool {
        if self.deny_all || self.has_wildcard_rules {
            return false;
        }
        // 存储根自身放弃短路（条目少，逐条路由更稳）。判据必须与根级隐藏同口径：
        // 视图根上提后用户根在视图里是 `<user>` 这一级，只判空串会把它当普通子目录。
        if self.is_storage_root_view_rel(parent_rel) {
            return false;
        }
        let parent_storage = self.storage_path_for_rel(parent_rel);
        if self
            .all_literal_rule_paths
            .iter()
            .any(|rule| is_strict_subpath(rule, &parent_storage))
        {
            return false;
        }
        if self
            .path_mappings
            .iter()
            .any(|mapping| is_strict_subpath(&mapping.request_path, &parent_storage))
        {
            return false;
        }
        let parent_full = self.full_storage_rel(parent_rel);
        self.own_private_roots
            .iter()
            .all(|root| !is_strict_subpath(root, &parent_full))
    }

    // monitor-only / mapping_mode_only 的宿主视图必须与系统 MediaProvider 对
    // Android/data|obb 的可见性隔离一致：他包目录按原生语义整体拒绝（ENOENT）；
    // 裸 Android/data|obb 节点保持可见（stat 成功），列目录与 R_OK/W_OK 探测
    // 由 callbacks 按 EACCES 分级；应用自有私有目录与同 UID 组兄弟包名保持
    // 真实落点；Android/media 属于跨应用共享区，不在此拦截。
    //
    // 例外：系统代写代理（MediaProvider/DownloadProvider/MTP/外部存储 provider）
    // 本来就是平台写其它应用私有目录的受信通道——HyperOS 商店下载即依赖
    // DownloadProvider 把安装介质代写到 `Android/data/com.xiaomi.market/` 下
    // （真机 2026-10-23：该写被判 Redirect 吸进下载提供者沙盒，商店校验侧
    // 读真实路径永远落空，`error=3` 无限重下）。代写会话的外来私有路径按
    // 真实落点解析，保持与原生 MediaProvider FUSE 一致的语义。
    fn classify_android_private_path(&self, storage_path: &str) -> Option<AndroidPrivatePath> {
        let relative = paths::relative_child_path(storage_path, &self.storage_root)?;
        let mut parts = relative.split('/').filter(|part| !part.is_empty());
        let android = canonical_android_component(parts.next()?);
        if android != "android" {
            return None;
        }
        let category = match canonical_android_component(parts.next()?).as_str() {
            "data" => AndroidPrivateCategory::Data,
            "obb" => AndroidPrivateCategory::Obb,
            _ => return None,
        };
        // 只归一前三段；更深层文件名交给后端 casefold，不因临时文件名里的
        // ZWJ/Emoji 触发误判。
        let package = parts.next().map(canonical_android_component);
        Some(AndroidPrivatePath { category, package })
    }

    /// 归一化后判定 `Android/data|obb` 私有访问的原生语义类别。
    ///
    /// 裸专用目录节点（`Android/data` / `Android/obb` 本身）在原生 MediaProvider FUSE
    /// 上仍可 stat、`access(F_OK)`/`access(X_OK)` 成功，但列目录与读/写探测返回
    /// `EACCES`；其他应用的包目录整体返回 `ENOENT`。自有目录与同 UID 组兄弟包名
    /// 放行。`Android/media` 是同 user 跨应用共享区，不在这里拦截。
    fn android_private_access(&self, storage_path: &str) -> AndroidPrivateAccess {
        if self.is_system_fallback || is_system_write_delegate_session(&self.package_name) {
            return AndroidPrivateAccess::Allowed;
        }
        let Some(private) = self.classify_android_private_path(storage_path) else {
            return AndroidPrivateAccess::Allowed;
        };
        let Some(owner) = private.package else {
            return AndroidPrivateAccess::BareNode;
        };
        if paths::eq_ignore_case(owner.as_str(), &self.package_name) {
            return AndroidPrivateAccess::Allowed;
        }
        if paths::is_valid_package_name(owner.as_str())
            && package_uid(owner.as_str())
                .is_some_and(|app_id| app_id % 100000 == self.uid % 100000)
        {
            return AndroidPrivateAccess::Allowed;
        }
        AndroidPrivateAccess::Foreign
    }

    fn is_foreign_private_storage_path(&self, storage_path: &str) -> bool {
        let Some(private) = self.classify_android_private_path(storage_path) else {
            return false;
        };
        // `Android/media` 是跨应用共享区，不应作为外来私有目录劫持进沙盒。
        if private.category != AndroidPrivateCategory::Data
            && private.category != AndroidPrivateCategory::Obb
        {
            return false;
        }
        let Some(owner) = private.package else {
            return false;
        };
        if paths::eq_ignore_case(owner.as_str(), &self.package_name) {
            return false;
        }
        // sharedUserId 组内兄弟包名的路径按 UID 判定是自有目录；代写代理例外
        // 由调用方处理。
        !paths::is_valid_package_name(owner.as_str())
            || !package_uid(owner.as_str())
                .is_some_and(|app_id| app_id % 100000 == self.uid % 100000)
    }

    /// `Android` 与 `Android/media` 子树在原生语义下是**同 user 内跨应用共享**的公共区。
    ///
    /// MediaProvider 对 `/storage/emulated/<u>/Android/media/<pkg>` 的原生判定是跨应用
    /// 共享（列举与读写均放行，`media` 不是 app-specific 私有目录）；只有
    /// `Android/data`、`Android/obb` 才是"只列自有包名"的私有区。
    ///
    /// 本模块此前把三者一并按"外来私有目录"处理（走 redirect 沙盒），后果有两面，
    /// 真机 2026-11-02 应用域实测（微信 uid=10284，进程内 readdir）：
    ///
    /// ```text
    /// readdir(".../Android/media") -> ["com.tencent.mm"]   原型：9 个包目录
    /// ```
    ///
    /// ① 功能面：依赖读取其它应用 `Android/media` 的组件（插件/共享素材）看不到内容；
    /// ② 隐蔽面：应用一行 `readdir` 就能发现"这台设备只装了我一个包"。
    fn is_shared_media_subtree_path(&self, storage_path: &str) -> bool {
        // `Android` 与 `Android/media` 按同一套零宽/大小写归一口径判定，避免
        // `Android\u{200B}` 或非 ASCII 大小写绕过共享 media 语义。
        let relative = paths::relative_child_path(storage_path, &self.storage_root);
        let Some(relative) = relative else {
            return false;
        };
        let mut parts = relative.split('/').filter(|part| !part.is_empty());
        let Some(android) = parts.next() else {
            return false;
        };
        if canonical_android_component(android) != "android" {
            return false;
        }
        match parts.next() {
            // `Android` 这一层本身是普通目录（原型 1023:1023 02771，列举 data/media/obb）。
            // 留在沙盒里会让它显示成沙盒属性（真机实测 10284:1078 02770）。
            None => true,
            Some(category) => canonical_android_component(category) == "media",
        }
    }

    fn has_real_child_rule(&self, storage_path: &str) -> bool {
        self.allowed_real_paths
            .iter()
            .chain(self.read_only_paths.iter())
            .chain(
                self.path_mappings
                    .iter()
                    .map(|mapping| &mapping.request_path),
            )
            .any(|rule| rule_may_match_path_or_descendant(rule, storage_path))
    }

    pub(super) fn is_virtual_dir(&self, rel: &str) -> bool {
        // P5-c：按存储路径比对规则前缀自身，不按 rel 字符串。上提后 `prefix.rel` 是视图根
        // 相对（`0/SrtRuleSandbox`），而 lookup 传入的 `backend.rel` 已被 resolve_relative
        // 剥成用户根相对（`SrtRuleSandbox`），两者字面永不相等——规则目录在后端尚不存在时
        // lookup 直接 ENOENT，不再合成虚拟目录（CI Test-flow 场景 8 sandbox 规则目录不可见
        // 的根因）。`storage_path_for_rel` 已统一两种形态，这里与它同口径。
        let storage_path = self.storage_path_for_rel(rel);
        self.rule_prefixes.iter().any(|prefix| {
            paths::eq_ignore_case(&prefix.storage_path, &storage_path)
                || paths::is_child(&prefix.storage_path, &storage_path)
                || (!prefix.full_prefix
                    && rule_has_path_prefix(&storage_path, &prefix.storage_path))
        })
    }

    /// P5-c：把调用方传入的 rel 归一为「用户根相对」的存储相对路径。
    ///
    /// 上提后 rel 有两种来路：FUSE 直传（视图根相对，带 `<user>/` 前缀，readdir 等）
    /// 与 resolve_relative 剥段后的用户根相对。上提会话的 `mount_rel` 为空（视图根
    /// `/storage/emulated` 不是用户根的子路径），`real_root`/`redirect_root` 都在用户级，
    /// 因此后端拼接只接受用户根相对形态：本用户段一律剥掉，与 `storage_path_for_rel`
    /// 同口径。保留 `<user>/` 会拼出 `/data/media/<user>/<user>/...`——readdir 枚举恒空、
    /// lookup 报「不是目录」（CI Test-flow 场景 4 共享宿主布局下映射目标直列失败的根因）。
    /// obb/其它用户段不会到这里：它们在 resolve_relative 与 readdir 都走直通分支。
    pub(super) fn normalized_full_storage_rel(&self, rel: &str) -> String {
        let rel = rel.trim_matches('/');
        let rel = if self.view_lifted {
            self.lifted_view_rel(rel).unwrap_or(rel)
        } else {
            rel
        };
        self.full_storage_rel(rel)
    }

    /// 视图相对路径是否就是**用户存储根**。
    ///
    /// 两种视图口径必须同时覆盖：视图根未上提时挂载根就是用户根（rel 为空），上提后挂载根是
    /// `…/emulated`、用户根变成 `<user>` 这一级。根级语义（隐藏 MediaProvider 内部目录等）
    /// 只判 `rel.is_empty()` 会把上提会话里的用户根当成普通子目录（`0`），整条根级过滤
    /// 静默失效；按归一口径判空才对两种形态等价。
    pub(super) fn is_storage_root_view_rel(&self, rel: &str) -> bool {
        self.normalized_full_storage_rel(rel).is_empty()
    }

    /// 本会话是否是**完整存储视图**（而不是 `Android/media/<pkg>` 之类的 scoped 根）。
    ///
    /// 宿主 FUSE 的 SQLite fail-closed 只应作用于完整视图：scoped 根可能被用户显式
    /// 配置为错误层，不能把那条既有行为顺带改掉。视图根上提后挂载根是用户根的父级，
    /// relative_child_path 同样得到空串，因此两种完整视图形态都收敛到这一个判据。
    pub(super) fn is_full_storage_view(&self) -> bool {
        self.mount_rel.is_empty()
    }

    pub(super) fn real_backend_for_rel(&self, rel: &str) -> PathBuf {
        let rel = self.normalized_full_storage_rel(rel);
        self.real_backend_for_storage_rel(&rel)
    }

    pub(super) fn redirect_backend_for_rel(&self, rel: &str) -> PathBuf {
        let rel = self.normalized_full_storage_rel(rel);
        self.redirect_backend_for_storage_rel(&rel)
    }

    pub(super) fn real_backend_for_storage_rel(&self, rel: &str) -> PathBuf {
        if rel.is_empty() {
            return backend_overlay::overlay_backend_path(&self.real_root, self.user_id)
                .unwrap_or_else(|| self.real_root.clone());
        }
        let joined = self.real_backend_root_for_storage_rel(rel).join(rel);
        // 覆盖挂载感知：HyperOS 等系统会在 init 命名空间把下载暂存目录 bind 到
        // `/data/media/...` 子树（如应用商店 `.siexternal`）。后端根可能是 f2fs 锚点
        // 形态（宿主会话），`overlay_backend_path` 内部按 user 换算成 `/data/media/<user>`
        // 再查覆盖表；未命中时保持原路径（CI 断言不受影响）。
        backend_overlay::overlay_backend_path(&joined, self.user_id).unwrap_or(joined)
    }

    // 按相对路径选择真实后端根：应用自有私有目录走 private_real_root 直连 f2fs，
    // 其余共享公共目录仍走 real_root 以保留 MediaStore 索引与 pending 语义。
    //
    // 分流边界必须覆盖 Android 这一层本身，而不是只覆盖 Android/data|media|obb 及更深。
    // readdir 会用字符串相等比较枚举项路径与子项解析出的后端路径，父子异根时该子项会被
    // 静默丢弃：若 Android 归 real_root 而 Android/media 归 private_real_root，列举
    // Android 时三个私有子目录都会消失。同理也不能额外要求 <pkg> 段。
    //
    // 分流只能放在这个唯一的物理拼接点上：real_backend_for_rel、backend_path_for_storage
    // 以及 readdir 的两处直接调用都汇聚到此，放在更上层会漏掉 readdir 一侧。
    //
    // 应用自有 `Android/data|media|obb/<pkg>/` 始终固定落到真实存储根，包含首次创建、
    // 后续读取以及 SQLite 的 `.db`、`-wal`、`-shm`、`-journal` 文件。不能按文件存在性、
    // 文件类型或 MediaProvider 挂载状态在不同根目录间切换，否则数据库可能被分裂到不同
    // inode。`/data/media/<user>` 是应用关闭重定向后仍会访问的真实路径；显式路径映射
    // 仍在上层优先处理。MediaProvider 视图只用于缓存失效/自愈，不参与普通 I/O 路由。
    fn real_backend_root_for_storage_rel(&self, rel: &str) -> &PathBuf {
        if is_android_private_storage_subtree_relative_path(rel) {
            &self.private_real_root
        } else {
            &self.real_root
        }
    }

    /// 自有 media SQLite 家族是否必须走宿主用户态通道（禁止 passthrough backing）。
    ///
    /// 不能只排除 `-shm`：passthrough backing fd 上的 `write`/`ftruncate` 直接落
    /// f2fs，不会更新 FUSE 内核 inode 的 `i_size` 与属性缓存；同一库的 `.db`、
    /// `-wal`、`-journal` 只要有一个成员还在 passthrough，另一条通道（用户态
    /// FUSE 或 MediaProvider FUSE）就可能长期持有旧 size，SQLite 会据此判定
    /// `database disk image is malformed` 并删库。MediaProvider 的 `pf_getattr`
    /// 以无限 attr timeout 回复，外部写入不会让它自然过期，因此必须从写入口
    /// 保证整族同层，而不是依赖缓存超时。
    ///
    /// 判定集合：只限本会话自有 `Android/media/<pkg>/` 下的 SQLite 主库与边车。
    /// 跨属主 media 访问必须保持真实视图；其 `-shm` 毒化自愈判据仍由
    /// [`Self::should_heal_media_sqlite_shm_rel`] 单独维护，两者不能共用集合。
    pub(super) fn should_exclude_media_sqlite_passthrough_rel(&self, rel: &str) -> bool {
        // 这里只处理本会话自己的 media SQLite。跨属主访问（例如 peer 应用经 MP
        // 读取另一个应用的 Android/media）必须继续走真实视图；把它一并
        // fail-closed 会让正常的跨应用共享读取收到 EAGAIN。跨属主 `-shm` 的毒化
        // 自愈仍由 should_heal_media_sqlite_shm_rel 单独负责。
        is_own_media_sqlite_relative_path(rel, &self.package_name)
            && paths::is_sqlite_database_or_sidecar_path(rel)
    }

    /// 是否应把 mmap 密集日志库的文件排除出 passthrough（强制用户态通道）。
    ///
    /// 实测（OnePlus/ColorOS17，内核 6.12-android16）：微博 `libwlog` 的
    /// `statistic_wlog` 树以固定 128KiB 窗口 mmap，随后靠 ftruncate 扩展文件。
    /// ftruncate 经 passthrough backing fd 直落 f2fs 时，FUSE 内核 inode 的
    /// size 缓存不会同步失效，应用按 FUSE 视角 mmap 的页落在缓存 size 之外，
    /// 稳定复现 SIGBUS BUS_ADRERR（`wlog_store` 线程、同一 so 偏移）。
    /// 强制用户态通道后，ftruncate 变为 FUSE SETATTR，宿主同步 backend 并由
    /// 内核更新 size，mmap 与文件长度保持一致。与 `-shm` 隔离同一机制家族：
    /// passthrough fd 上的写路径会绕过宿主可见性。
    pub(super) fn should_exclude_passthrough_mmap_log_rel(&self, rel: &str) -> bool {
        rel.contains("/statistic_wlog/")
            || rel.ends_with(".wlog")
            || rel.ends_with(".wmmap")
            || rel.ends_with("/mmap_cache")
    }

    /// 是否应在共享 FUSE 中检查并自愈 SQLite `-shm` 边车路径。
    ///
    /// 只圈定 `-shm`（不含 `.db`/`-wal`）：`-shm` 的合法形态只有「0 字节」与
    /// 「≥32KiB」两种（由 SQLite 维护），其余尺寸都是毒化态；`.db` 小于 32KiB 是
    /// 正常现象，`-wal` 过短时 SQLite 自己会按空日志重建，都不需要外部干预。
    pub(super) fn should_heal_media_sqlite_shm_rel(&self, rel: &str) -> bool {
        let is_own_media_sqlite = is_own_media_sqlite_relative_path(rel, &self.package_name);
        let is_monitor_only_private_sqlite = self.is_monitor_only
            && is_android_private_sqlite_relative_path(rel)
            && matches!(
                self.backend_decision(&self.storage_path_for_rel(rel), OperationKind::Read)
                    .kind,
                BackendKind::Real
            );
        if !is_own_media_sqlite && !is_monitor_only_private_sqlite {
            return false;
        }
        let file_name = rel.rsplit('/').next().unwrap_or(rel);
        file_name.len() > "-shm".len() && file_name.to_ascii_lowercase().ends_with("-shm")
    }

    // 判断某个枚举得到的后端路径是否是该 rel 在真实侧的合法后端。
    // 真实后端根按私有子树分流后，同一父目录下的子项可能落在 real_root 或
    // private_real_root，readdir 不能再用单一路径做相等比较：列举存储根时枚举源是
    // real_root，而子项 Android 解析到 private_real_root，纯相等判断会把它丢弃。
    pub(super) fn is_real_backend_path_for_storage_rel(&self, rel: &str, path: &Path) -> bool {
        let storage_path = if rel.is_empty() {
            self.storage_root.clone()
        } else {
            paths::join(&self.storage_root, rel)
        };
        if self
            .backend_decision(&storage_path, OperationKind::Read)
            .kind
            != BackendKind::Real
            || self.resolve_mapping(&storage_path).is_some()
        {
            return false;
        }
        let expected = self.real_backend_for_storage_rel(rel);
        if path == expected {
            return true;
        }
        // Android 私有子树（Android 及其 data/media/obb 子层）在 real_root 与
        // private_real_root 下各有同名实体：real_root 是 real_storage 锚点（叠在系统
        // MediaProvider FUSE 之上），private_real_root 直连 f2fs，二者指向同一物理目录，
        // 但 canonicalize 无法穿透 FUSE 挂载归一（真机：inode 相同、device 不同）。分流
        // 边界保证 rel 属 Android 私有子树时，从 real_root 枚举出的同名项必然是
        // private_real_root 那一份，按 real_root 侧路径放行即可，否则根列表缺 Android。
        if is_android_private_storage_subtree_relative_path(rel) {
            return path == self.real_root.join(rel);
        }
        // 枚举源与私有子树根可能经不同挂载别名（real_storage tmp 锚点 vs /data/media）
        // 指向同一物理目录：scoped 会话带 real_root_override 时，根列举出的 Android 项
        // 解析到 private_real_root，字符串相等判定会把它整棵丢弃（表现为根列表缺
        // Android，但按路径访问正常）。回退到规范路径比较，bind 到同一物理目录的别名
        // 会被 canonicalize 归一为同一路径。仅在字符串不等时触发，稳态零开销。
        let Ok(expected_canonical) = std::fs::canonicalize(&expected) else {
            return false;
        };
        std::fs::canonicalize(path).is_ok_and(|canonical| canonical == expected_canonical)
    }

    pub(super) fn redirect_backend_for_storage_rel(&self, rel: &str) -> PathBuf {
        if rel.is_empty() {
            return backend_overlay::overlay_backend_path(&self.redirect_root, self.user_id)
                .unwrap_or_else(|| self.redirect_root.clone());
        }
        let joined = self.redirect_root.join(rel);
        // 与 real 后端同口径：重定向根同样落在 `/data/media/...` 物理树上，
        // 需要经过同一套覆盖挂载感知解析（见 real_backend_for_storage_rel 注释）。
        backend_overlay::overlay_backend_path(&joined, self.user_id).unwrap_or(joined)
    }

    /// 折叠视图对重定向根自身的再进入：`<redirect_view_rel>/<rest>` → `<rest>`。
    ///
    /// 入参/出参都是全存储相对路径（含 mount_rel 前缀）。重定向根视图形态为空
    /// （直通/监视会话）时不折叠。
    ///
    /// 仅映射模式不折叠：该模式下重定向根只承担沙盒与外来私有目录的隐藏后端，从不
    /// 承担根视图，应用视图里的 `Android/data/<pkg>/sdcard` 就是自有私有目录的真实
    /// 落点。折叠会把它解析到 `<rest>`，而仅映射分支对 `<rest>` 一律判 Real——私有子
    /// 目录于是成了真实存储根的第二入口，配合读口径删除即可越权删改（2026-11-27 公开
    /// issue #21 真机复现：私有 sdcard 列出 `/data/media/0` 顶层并删除 root:media_rw 目录）。
    fn strip_redirect_view_prefix(&self, full_rel: &str) -> Option<String> {
        if self.is_mapping_mode_only {
            return None;
        }
        let prefix = self.redirect_view_rel.as_str();
        if prefix.is_empty() {
            return None;
        }
        if full_rel == prefix {
            return Some(String::new());
        }
        let rest = full_rel.strip_prefix(prefix)?.strip_prefix('/')?;
        Some(rest.to_string())
    }

    /// 把全存储相对路径还原为 FUSE 根相对路径（mount_rel 非空时剥掉其前缀）。
    fn rel_for_full_storage_rel(&self, full_rel: &str) -> String {
        if self.mount_rel.is_empty() {
            return full_rel.to_string();
        }
        if full_rel.is_empty() {
            return String::new();
        }
        paths::relative_child_path(
            &paths::join(&self.storage_root, full_rel),
            &paths::join(&self.storage_root, &self.mount_rel),
        )
        .map_or_else(|| full_rel.to_string(), str::to_string)
    }

    pub(super) fn backend_path_for_storage(
        &self,
        storage_path: &str,
        kind: BackendKind,
    ) -> Option<PathBuf> {
        let rel = paths::relative_child_path(storage_path, &self.storage_root)?;
        Some(match kind {
            BackendKind::Real => self.real_backend_for_storage_rel(rel),
            BackendKind::Redirect => self.redirect_backend_for_storage_rel(rel),
            BackendKind::Denied => unreachable!("denied paths are rejected before backend"),
        })
    }

    pub(super) fn storage_path_for_rel(&self, rel: &str) -> String {
        // P5-c 修订：上提后 rel 有两种来路——FUSE 相对（带 `<user>/` 前缀，readdir/
        // lookup 直通路径）与用户根相对（resolve_relative 剥段后的产物）。统一先剥本
        // 用户段再并到用户根；原先经 full_storage_rel 的实现会把 `<user>` 再叠一次
        // （/storage/emulated/0/0/...），allowed/mapping/readdir 的路径匹配全部失配
        // （CI Test-flow 场景 4 全矩阵失败的根因：写入报成功但字节流落点失配）。
        let rel = rel.trim_matches('/');
        let rel = if self.view_lifted {
            self.lifted_view_rel(rel).unwrap_or(rel)
        } else {
            rel
        };
        if rel.is_empty() {
            self.storage_root.clone()
        } else {
            paths::join(&self.storage_root, rel)
        }
    }

    /// 返回宿主视图对 Android/data|obb 私有路径的原生 errno 类别。
    ///
    /// 仅用于 monitor-only / mapping-mode-only 这类此前会直通真实根的会话；
    /// - `Some(true)`：裸专用目录节点（列目录与读/写探测 EACCES）
    /// - `Some(false)`：他包目录（整体 ENOENT）
    /// - `None`：非私有、自有包、同 UID 组、显式映射命中或其它会话模式
    pub(super) fn android_private_denial_kind(&self, rel: &str) -> Option<bool> {
        // 与 backend_decision 的拦截门控保持一致：只有 monitor-only / mapping_mode_only
        // 会话原本会把私有目录直通真实根；显式 path_mappings 命中时保持映射优先，
        // 其余模式继续走各自的重定向/沙盒解析，避免 opendir/access 与 lookup 判定分叉。
        if !(self.is_monitor_only || self.is_mapping_mode_only) {
            return None;
        }
        let storage_path = self.storage_path_for_rel(rel);
        if self.resolve_mapping(&storage_path).is_some() {
            return None;
        }
        match self.android_private_access(&storage_path) {
            AndroidPrivateAccess::BareNode => Some(true),
            AndroidPrivateAccess::Foreign => Some(false),
            AndroidPrivateAccess::Allowed => None,
        }
    }

    fn monitor_identify_method(&self) -> &'static str {
        if self.is_monitor_only {
            "fuse_monitor_only"
        } else {
            "fuse_redirect"
        }
    }

    fn monitor_source_for_backend(&self, backend: &BackendPath) -> &'static str {
        if self.is_monitor_only {
            return "fuse_monitor_only";
        }
        let display_path = self.storage_path_for_rel(&backend.rel);
        if self.resolve_mapping(&display_path).is_some() {
            "path_mapping"
        } else if display_path.contains("/Android/data/") && display_path.contains("/sdcard") {
            "sandbox_path"
        } else if backend.path.starts_with(&self.redirect_root) {
            "redirect_root"
        } else {
            "fuse_redirect"
        }
    }

    pub(super) fn emit_monitor_create(
        &self,
        backend: &BackendPath,
        caller: Option<&RequesterIdentity>,
    ) {
        if !self.is_file_monitor_enabled {
            return;
        }
        let (caller_pkg, identify_method, reliability) = monitor_caller_fields(self, caller);
        let display_path = self.storage_path_for_rel(&backend.rel);
        if display_path.is_empty()
            || crate::config::SettingsHub::instance()
                .should_filter_monitor_record(&display_path, "fuse_create")
        {
            return;
        }
        let backend_path = backend.path.to_string_lossy();
        if should_skip_duplicate_monitor_create(
            caller_pkg,
            &display_path,
            backend_path.as_ref(),
            caller,
        ) {
            return;
        }
        let operation = if self.is_monitor_only {
            "fuse_monitor_create"
        } else {
            "fuse_create"
        };
        let source = self.monitor_source_for_backend(backend);
        log::info!(
            target: FILE_MONITOR_LOG_TAG,
            "{}|{}|{}|CREATE|{}|field_encoding=percent|ret=0|errno=0|identify_method={}|identify_reliability={}|event_role=request|op={}|source={}|backend={}|action={}{}",
            crate::logging::monitor_timestamp(),
            crate::platform::log_fields::encode(caller.map_or(caller_pkg, |identity| identity.native.as_str())),
            crate::platform::log_fields::encode(caller_pkg),
            crate::platform::log_fields::encode(&display_path),
            identify_method,
            reliability,
            operation,
            source,
            crate::platform::log_fields::encode(&backend_path),
            // monitor-only 只旁路不改后端，其余情况后端路径已被改写。
            if self.is_monitor_only {
                "passthrough"
            } else {
                "redirect"
            },
            caller.map_or_default(RequesterIdentity::log_fields)
        );
    }

    /// 监视专用 FUSE 的成功写入记录。
    ///
    /// 这里记录的是 FUSE 请求已经完成之后的结果，路径由当前请求直接解析得到；不使用
    /// 父目录回填，也不把 inotify 的观察事件伪装成调用方事件。
    pub(super) fn emit_monitor_mutation(
        &self,
        operation_name: &str,
        backend: &BackendPath,
        from_backend: Option<&BackendPath>,
        caller: Option<&RequesterIdentity>,
    ) {
        if !self.is_file_monitor_enabled {
            return;
        }
        let (caller_pkg, identify_method, reliability) = monitor_caller_fields(self, caller);
        let display_path = self.storage_path_for_rel(&backend.rel);
        if display_path.is_empty()
            || crate::config::SettingsHub::instance()
                .should_filter_monitor_record(&display_path, operation_name)
        {
            return;
        }
        let backend_path = backend.path.to_string_lossy();
        // 短窗去重：QQ 心跳类高频 open（如 `Android/.android_lq`）会在窗口内
        // 连发同 key 的真实请求记录，监视日志只保留首条，避免刷屏。
        if crate::platform::paths::should_suppress_duplicate_monitor_record(
            "request",
            monitor_event_kind_for_operation(operation_name),
            display_path.as_str(),
            &format!(
                "{caller_pkg}{}",
                caller.map_or_default(RequesterIdentity::log_fields)
            ),
        ) {
            return;
        }
        let mut line = format!(
            "{}|{}|{}|{}|{}|field_encoding=percent|ret=0|errno=0|identify_method={}|identify_reliability={}|event_role=request|op={}|source={}|backend={}{}",
            crate::logging::monitor_timestamp(),
            crate::platform::log_fields::encode(
                caller.map_or(caller_pkg, |identity| identity.native.as_str())
            ),
            crate::platform::log_fields::encode(caller_pkg),
            monitor_event_kind_for_operation(operation_name),
            crate::platform::log_fields::encode(&display_path),
            identify_method,
            reliability,
            operation_name,
            self.monitor_source_for_backend(backend),
            crate::platform::log_fields::encode(&backend_path),
            caller.map_or_default(RequesterIdentity::log_fields)
        );
        if let Some(from_backend) = from_backend {
            let from_path = self.storage_path_for_rel(&from_backend.rel);
            if !from_path.is_empty() && from_path != display_path {
                line.push_str("|from=");
                line.push_str(&crate::platform::log_fields::encode(&from_path));
            }
        }
        log::info!(target: FILE_MONITOR_LOG_TAG, "{}", line);
    }

    pub(super) fn emit_monitor_read_only_deny(
        &self,
        operation_name: &str,
        backend: &BackendPath,
        caller: Option<&RequesterIdentity>,
    ) {
        self.emit_monitor_read_only_deny_with_from(
            operation_name,
            backend,
            None,
            libc::EROFS,
            caller,
        );
    }

    pub(super) fn emit_monitor_read_only_deny_with_errno(
        &self,
        operation_name: &str,
        backend: &BackendPath,
        error_no: i32,
        caller: Option<&RequesterIdentity>,
    ) {
        self.emit_monitor_read_only_deny_with_from(operation_name, backend, None, error_no, caller);
    }

    pub(super) fn emit_monitor_read_only_deny_with_from(
        &self,
        operation_name: &str,
        backend: &BackendPath,
        from_backend: Option<&BackendPath>,
        error_no: i32,
        caller: Option<&RequesterIdentity>,
    ) {
        let Some(line) = self.monitor_read_only_deny_line(
            operation_name,
            backend,
            from_backend,
            error_no,
            caller,
        ) else {
            return;
        };
        log::info!(target: FILE_MONITOR_LOG_TAG, "{}", line);
    }

    pub(super) fn monitor_read_only_deny_line(
        &self,
        operation_name: &str,
        backend: &BackendPath,
        from_backend: Option<&BackendPath>,
        error_no: i32,
        caller: Option<&RequesterIdentity>,
    ) -> Option<String> {
        if !self.is_file_monitor_enabled {
            return None;
        }
        let display_path = self.storage_path_for_rel(&backend.rel);
        if display_path.is_empty()
            || crate::config::SettingsHub::instance()
                .should_filter_monitor_record(&display_path, "")
        {
            return None;
        }
        let (caller_pkg, method, reliability) = monitor_caller_fields(self, caller);
        let backend_path = backend.path.to_string_lossy();
        let event_kind = monitor_event_kind_for_operation(operation_name);
        let mut line = format!(
            "{}|{}|{}|{}|{}|field_encoding=percent|ret=-1|errno={}|identify_method={}|identify_reliability={}|event_role=request|op={}|source=fuse_redirect|backend={}|{}{}",
            crate::logging::monitor_timestamp(),
            crate::platform::log_fields::encode(
                caller.map_or(self.package_name.as_str(), |identity| identity
                    .native
                    .as_str())
            ),
            crate::platform::log_fields::encode(caller_pkg),
            event_kind,
            crate::platform::log_fields::encode(&display_path),
            error_no,
            method,
            reliability,
            operation_name,
            crate::platform::log_fields::encode(&backend_path),
            READ_ONLY_DENY_EXTRA,
            caller.map_or_default(RequesterIdentity::log_fields)
        );
        if let Some(from_backend) = from_backend {
            let from_path = self.storage_path_for_rel(&from_backend.rel);
            if !from_path.is_empty() && from_path != display_path {
                line.push_str("|from=");
                line.push_str(&crate::platform::log_fields::encode(&from_path));
            }
        }
        Some(line)
    }

    pub(super) fn full_storage_rel(&self, rel: &str) -> String {
        let rel = rel.trim_matches('/');
        if self.mount_rel.is_empty() {
            rel.to_string()
        } else if rel.is_empty() {
            self.mount_rel.clone()
        } else {
            paths::join(&self.mount_rel, rel)
        }
    }

    // 使用已裁决的真实落点，不按扩展名或厂商猜测。映射、覆盖挂载和私有树不能
    // 在系统视图中按请求名重新解释。系统代写也不能再进入自己的 FUSE。
    pub(super) fn uses_public_view(&self, backend: &BackendPath) -> bool {
        if !self.view_lifted
            || !backend.is_shared_public_backend
            || self.is_system_fallback
            || is_system_write_delegate_session(&self.package_name)
        {
            return false;
        }
        let rel = backend.rel.as_str();
        // 这里不能按 DCIM/Download/Documents 等目录名列白名单：公共存储根下的
        // 自定义目录同样可能被应用用于临时文件和发布。真正的安全边界是后端已经
        // 完成真实共享根裁决、不是 Android 私有树/映射后端，并且当前 MediaProvider
        // FUSE 视图与该真实文件属于同一用户和同一代宿主。
        backend.path.strip_prefix(&self.real_root).ok() == Some(Path::new(rel))
            && self.is_real_backend_path_for_storage_rel(rel, &backend.path)
    }

    pub(super) fn is_shared_public_backend_path(&self, path: &Path) -> bool {
        // 后端根有三族形态，必须全部识别，否则该路径上的新建条目会走透传分支、
        // 以请求者身份（宿主会话里是 root）落盘，后续应用访问被 DAC 拒绝：
        // - `/data/media/<user>`：daemon/scoped 会话的直连根；
        // - `tmp/real_storage/<user>`：存储根结构锚点；
        // - `real_media_anchor/<user>`：宿主会话的 f2fs 锚点（`real_root` 本体）。
        // 真机 2026-11-01 实证：宿主会话经锚点创建公共文件后 uid=0 gid=1023
        // mode=600，应用 stat 得 EACCES、createNewFile 报 EEXIST（场景 5→6 连跑）。
        //
        // 三族根与请求无关，构造期已算好（`shared_public_roots`），判定里不再拼接。
        // 合法 UTF-8 路径下 `to_string_lossy` 不分配，非 UTF-8 仍沿用原打散策略。
        let path = path.to_string_lossy();
        let Some(relative) = self
            .shared_public_roots
            .iter()
            .find_map(|root| paths::relative_child_path(&path, root))
        else {
            return false;
        };
        !is_android_app_private_relative_path(relative)
    }
}

/// 登记本应用经自身映射访问过的视图路径，供跨应用只读别名兜底做交接门控。
///
/// 应用 A 通过 FileProvider 把 fd 交给应用 B 之前，必须先在自己的 FUSE 会话里以
/// 映射视图路径打开同一个文件；这条访问记录就是「B 正被 A 调用」的唯一可观测
/// 等价信号（FUSE 层看不到 intent/binder 调用链）。记录按精确路径写入，A 侧的
/// 组件级解析会自然把祖先目录一并登记；消费侧（[`has_recent_cross_app_handoff`]）
/// 再沿祖先链回溯匹配。
fn record_own_mapped_handoff(storage_path: &str) {
    let key = paths::match_key(storage_path);
    let Ok(mut handoffs) = RECENT_CROSS_APP_HANDOFFS.lock() else {
        return;
    };
    let now = paths::monotonic_ms();
    handoffs.insert(key, now);
    if handoffs.len() <= CROSS_APP_HANDOFF_CAPACITY {
        return;
    }
    handoffs.retain(|_, at| now - *at < CROSS_APP_HANDOFF_TTL_MS);
    if handoffs.len() <= CROSS_APP_HANDOFF_CAPACITY {
        return;
    }
    // 容量兜底：全部未过期时驱逐最旧一条，避免长会话进程内无界增长。
    if let Some(oldest) = handoffs
        .iter()
        .min_by_key(|(_, at)| **at)
        .map(|(key, _)| key.clone())
    {
        handoffs.remove(&oldest);
    }
}

/// 是否存在近窗口内其它应用经自身映射访问过该路径或其祖先的交接信号。
///
/// 沿祖先链回溯是必须的：FUSE LOOKUP 按组件逐级解析，A 交给 B 的是完整文件路径，
/// 但 B 的会话要先解析 `QuarkDownloads`、`CloudDrive` 等中间目录才能走到文件。
fn has_recent_cross_app_handoff(storage_path: &str) -> bool {
    let Ok(handoffs) = RECENT_CROSS_APP_HANDOFFS.lock() else {
        return false;
    };
    // 空表快速路径：设备上没有任何应用经自身映射产生交接记录时，热路径上
    // 不为每次 Read 请求构造 match_key（含一次分配）。
    if handoffs.is_empty() {
        return false;
    }
    let now = paths::monotonic_ms();
    let mut current = storage_path.trim_end_matches('/');
    loop {
        if handoffs
            .get(&paths::match_key(current))
            .is_some_and(|at| now - *at < CROSS_APP_HANDOFF_TTL_MS)
        {
            return true;
        }
        match current.rfind('/') {
            // 只在还有父目录时继续回溯；根路径（rfind == 0）与无分隔符路径终止。
            Some(pos) if pos > 0 => current = &current[..pos],
            _ => return false,
        }
    }
}

pub(super) fn real_backend_root_for_config(config: &FuseRedirectConfig, user_id: i32) -> PathBuf {
    if let Some(root) = config.real_root_override.as_deref() {
        let normalized = paths::normalize(root);
        if paths::eq_ignore_case(&normalized, &real_storage_anchor_for_user(user_id)) {
            return PathBuf::from(normalized);
        }
        log::warn!("fuse real root override ignored: {}", root);
    }
    // 宿主进程内必须走锚点而不是 /data/media/<user> 直连：挂载风暴期间本会话的
    // FUSE 挂载会被传播回写到 /data/media/<user>（unpropagate 守卫是反应式的，
    // 摘除前存在时间窗），直连 stat 会走进覆盖副本并在 fuse_dentry_revalidate
    // 发出指向本会话自己连接的请求——16 个 worker 同时处于该状态即全队列死锁
    // （2026-10-29 12:20 真机冻结现场取证定案）。锚点是 /data/media/<user> 的
    // 私有 bind，任何传播副本都覆盖不到；daemon/scoped 进程无锚点时返回原路径，
    // 那些命名空间里不存在该副本，行为不变。
    PathBuf::from(paths::data_media_user_root_for_current_ns(user_id))
}

pub(super) fn real_storage_anchor_for_user(user_id: i32) -> String {
    paths::join(module_paths::REAL_STORAGE_TMP_DIR, &user_id.to_string())
}

/// 请求者快照区分应用、共享组、执行者和未知；无快照时维持会话默认。
fn monitor_caller_fields<'a>(
    policy: &'a RedirectPolicy,
    caller: Option<&'a RequesterIdentity>,
) -> (&'a str, &'a str, &'a str) {
    caller.map_or_else(
        || {
            (
                policy.package_name.as_str(),
                policy.monitor_identify_method(),
                "high",
            )
        },
        |identity| identity.monitor_identity(),
    )
}

fn should_skip_duplicate_monitor_create(
    package_name: &str,
    display_path: &str,
    backend_path: &str,
    caller: Option<&RequesterIdentity>,
) -> bool {
    if package_name.is_empty() || display_path.is_empty() || backend_path.is_empty() {
        return false;
    }
    let key = format!(
        "{}|{}|{}{}",
        package_name,
        display_path,
        backend_path,
        caller.map_or_default(RequesterIdentity::log_fields)
    );
    let now_ms = paths::monotonic_ms();
    // 该函数可能在 fork 出来的 FUSE 子进程里执行，阻塞获取全局锁会因为父进程线程持锁而永久卡死；
    // 去重只是优化项，拿不到锁时按未去重处理即可。
    let Ok(mut recent) = RECENT_MONITOR_CREATES.try_lock() else {
        return false;
    };
    if let Some(last_ms) = recent.get_mut(&key) {
        if now_ms.saturating_sub(*last_ms) < DUPLICATE_MONITOR_CREATE_WINDOW_MS {
            *last_ms = now_ms;
            return true;
        }
        *last_ms = now_ms;
        return false;
    }
    if recent.len() >= MAX_RECENT_MONITOR_CREATES {
        recent.retain(|_, last_ms| {
            now_ms.saturating_sub(*last_ms) < DUPLICATE_MONITOR_CREATE_WINDOW_MS
        });
        if recent.len() >= MAX_RECENT_MONITOR_CREATES {
            return false;
        }
    }
    recent.insert(key, now_ms);
    false
}

pub(super) fn build_rule_prefixes(
    config: &FuseRedirectConfig,
    path_mappings: &[PathMapping],
    user_id: i32,
    storage_root: &str,
    mount_root: &str,
) -> Vec<RulePrefix> {
    let mut prefixes = Vec::new();
    for rule in config
        .allowed_real_paths
        .iter()
        .chain(config.excluded_real_paths.iter())
        .chain(config.sandboxed_paths.iter())
        .chain(config.read_only_paths.iter())
    {
        if let Some(prefix) = visible_rule_prefix(rule, user_id, storage_root, mount_root) {
            prefixes.push(prefix);
        }
    }
    for mapping in path_mappings {
        if let Some(prefix) =
            visible_rule_prefix(&mapping.request_path, user_id, storage_root, mount_root)
        {
            prefixes.push(prefix);
        }
    }
    prefixes.sort_by(|left, right| left.rel.cmp(&right.rel));
    prefixes.dedup_by(|left, right| paths::eq_ignore_case(&left.rel, &right.rel));
    prefixes
}

fn visible_rule_prefix(
    rule: &str,
    user_id: i32,
    storage_root: &str,
    mount_root: &str,
) -> Option<RulePrefix> {
    let rule = rule.trim_start();
    let rule = rule.trim_prefix('!').trim_start();
    let full_prefix = !paths::contains_wildcards(rule);
    let rule_prefix = concrete_rule_prefix(rule)?;
    let mut resolved = paths::resolve_user_path(&paths::normalize(&rule_prefix), user_id);
    if resolved.is_empty() || paths::has_unsafe_segments(&resolved) {
        return None;
    }
    if !paths::is_absolute(&resolved) {
        resolved = paths::normalize(&paths::join(storage_root, &resolved));
    }
    if !paths::is_child(&resolved, storage_root) && !paths::eq_ignore_case(&resolved, storage_root)
    {
        return None;
    }
    if !paths::eq_ignore_case(&resolved, mount_root) && !paths::is_child(&resolved, mount_root) {
        return None;
    }
    let rel = paths::relative_child_path(&resolved, mount_root)
        .unwrap_or("")
        .trim_matches('/')
        .to_string();
    if rel.is_empty() {
        return None;
    }
    // resolved 已是该规则前缀对应的存储路径，等价于策略侧的 storage_path_for_rel(rel)。
    Some(RulePrefix {
        rel,
        storage_path: resolved,
        full_prefix,
    })
}

fn concrete_rule_prefix(rule: &str) -> Option<String> {
    let normalized = paths::normalize(rule);
    if !paths::contains_wildcards(&normalized) {
        return Some(normalized);
    }
    let parts: Vec<&str> = normalized.split('/').collect();
    let mut kept = Vec::new();
    for part in parts {
        if part.contains('*') || part.contains('?') {
            break;
        }
        kept.push(part);
    }
    let prefix = kept.join("/");
    if prefix.is_empty() || prefix == "/" {
        None
    } else {
        Some(prefix)
    }
}

pub(super) fn visible_prefix_child(parent_rel: &str, prefix: &RulePrefix) -> Option<String> {
    let prefix_rel = prefix.rel.trim_matches('/');
    if prefix_rel.is_empty() {
        return None;
    }
    if parent_rel.is_empty() {
        return prefix_rel.split('/').next().map(ToString::to_string);
    }
    let parent = parent_rel.trim_matches('/');
    if prefix_rel.eq_ignore_ascii_case(parent) {
        return None;
    }
    let parent_prefix = format!("{}/", parent);
    if !prefix_rel
        .get(..parent_prefix.len())
        .is_some_and(|value| value.eq_ignore_ascii_case(&parent_prefix))
    {
        return None;
    }
    let rest = &prefix_rel[parent_prefix.len()..];
    if rest.is_empty() {
        return None;
    }
    Some(rest.split('/').next().unwrap_or(rest).to_string())
}

fn rule_has_path_prefix(rule: &str, path: &str) -> bool {
    if rule.is_empty() || path.is_empty() {
        return false;
    }
    if paths::matches(rule, path, true) {
        return true;
    }
    let rule_norm = paths::normalize(rule);
    let path_norm = paths::normalize(path);
    if paths::contains_wildcards(&rule_norm) {
        return false;
    }
    paths::is_child(&path_norm, &rule_norm) || paths::eq_ignore_case(&path_norm, &rule_norm)
}

fn rule_may_match_path_or_descendant(rule: &str, path: &str) -> bool {
    if rule.is_empty() || path.is_empty() {
        return false;
    }
    if paths::matches(rule, path, true) {
        return true;
    }

    let rule_segments: Vec<&str> = rule.split('/').filter(|part| !part.is_empty()).collect();
    let path_segments: Vec<&str> = path.split('/').filter(|part| !part.is_empty()).collect();
    if path_segments.is_empty() || path_segments.len() > rule_segments.len() {
        return false;
    }

    let rule_prefix = format!("/{}", rule_segments[..path_segments.len()].join("/"));
    let path_prefix = format!("/{}", path_segments.join("/"));
    paths::matches(&rule_prefix, &path_prefix, false)
}

fn resolve_path_mappings(
    mappings: &[PathMapping],
    user_id: i32,
    storage_root: &str,
    app_data_dir: &str,
    redirect_target: &str,
) -> Vec<PathMapping> {
    let mut resolved = Vec::with_capacity(mappings.len());
    for mapping in mappings {
        let Some(current) = resolve_storage_rule(
            &mapping.request_path,
            user_id,
            storage_root,
            app_data_dir,
            redirect_target,
        ) else {
            continue;
        };
        let Some(target) = resolve_storage_rule(
            &mapping.final_path,
            user_id,
            storage_root,
            app_data_dir,
            redirect_target,
        ) else {
            continue;
        };
        if paths::eq_ignore_case(&current, &target) {
            continue;
        }
        resolved.push(PathMapping::new(current, target));
    }
    resolved
}

fn resolve_storage_rule(
    path: &str,
    user_id: i32,
    storage_root: &str,
    app_data_dir: &str,
    redirect_target: &str,
) -> Option<String> {
    let mut resolved = paths::resolve_user_path(
        &paths::resolve_placeholders(&paths::normalize(path), app_data_dir, redirect_target),
        user_id,
    );
    if resolved.is_empty() || paths::has_unsafe_segments(&resolved) {
        return None;
    }
    if !paths::is_absolute(&resolved) {
        resolved = paths::normalize(&paths::join(storage_root, &resolved));
    }
    if paths::is_child(&resolved, storage_root) {
        Some(resolved)
    } else {
        None
    }
}

/// 组件级严格子路径判定（ASCII 大小写不敏感）：`path` 位于 `ancestor` 目录之下
/// 且不等于它。用于目录级短路判定里「规则/映射是否落在父目录之下」的比较。
fn is_strict_subpath(path: &str, ancestor: &str) -> bool {
    let path = path.trim_end_matches('/');
    let ancestor = ancestor.trim_end_matches('/');
    if ancestor.is_empty() || path.len() <= ancestor.len() {
        return false;
    }
    path.is_char_boundary(ancestor.len())
        && path[..ancestor.len()].eq_ignore_ascii_case(ancestor)
        && path.as_bytes()[ancestor.len()] == b'/'
}

pub(super) fn sanitize_relative(rel: &str) -> Option<String> {
    let trimmed = rel.trim_matches('/');
    if trimmed.is_empty() {
        return Some(String::new());
    }
    if trimmed.contains('\0') || paths::has_unsafe_segments(trimmed) || paths::is_absolute(trimmed)
    {
        return None;
    }
    Some(paths::normalize(trimmed).trim_matches('/').to_string())
}

pub(super) fn monitor_event_kind_for_operation(operation_name: &str) -> &'static str {
    match operation_name.split(':').next().unwrap_or(operation_name) {
        "open" => "OPEN",
        "write" => "WRITE",
        "create" => "CREATE",
        "mkdir" => "MKDIR",
        "rename" => "RENAME",
        "unlink" => "UNLINK",
        "rmdir" => "RMDIR",
        "truncate" => "TRUNCATE",
        "chmod" | "chown" | "utimens" | "setattr" => "ATTRIB",
        "access" => "ACCESS",
        _ => "WRITE",
    }
}

pub(super) fn fix_mapped_dir_metadata(path: &str, owner_uid: i32) {
    if !crate::metadata_repair::enabled() {
        return;
    }
    if let Ok(c_path) = CString::new(path) {
        // Android 私有外部存储由 MediaProvider 管理，已有目录的 owner/mode 不能被
        // FUSE 初始化改写；否则应用会被迫额外配置 allowed/read-only 才能访问。新建
        // 目标仍由后续创建流程初始化，已有目录只保留系统元数据。
        if let Some(user_id) = paths::extract_user_id_from_data_media_path(path)
            && is_android_private_backend_path(path, user_id)
            && !is_android_private_package_root(path, user_id)
            && fs::is_directory(path)
        {
            log::debug!("fuse keep existing Android private metadata path={}", path);
            return;
        }
        // 私有树（含包根）对齐原生 02770；此前包根会被打成 MAPPED_DIR_MODE
        // 0o2773（others 可写可穿越），与 MediaProvider 原生语义相悖——
        // 2026-10-21 用户反馈「微信私有目录 2773」即此来源。
        let mode = if let Some(user_id) = paths::extract_user_id_from_data_media_path(path)
            && is_android_private_backend_path(path, user_id)
        {
            0o2770
        } else {
            super::MAPPED_DIR_MODE
        };
        // SAFETY: c_path 持有 NUL 结尾的路径直到调用返回，属主与组号按值传入。
        let _ = unsafe {
            libc::chown(
                c_path.as_ptr(),
                owner_uid.cast_unsigned(),
                super::MEDIA_RW_GID,
            )
        };
        // SAFETY: c_path 以 NUL 结尾，并在 chmod 调用期间保持有效。
        let _ = unsafe { libc::chmod(c_path.as_ptr(), mode) };
    }
}

fn is_android_private_backend_path(path: &str, user_id: i32) -> bool {
    let root = paths::data_media_user_root_for_user(user_id);
    let Some(relative) = paths::relative_child_path(path, &root) else {
        return false;
    };
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    parts.next() == Some("Android") && matches!(parts.next(), Some("data" | "media" | "obb"))
}

fn is_android_private_package_root(path: &str, user_id: i32) -> bool {
    let root = paths::data_media_user_root_for_user(user_id);
    let Some(relative) = paths::relative_child_path(path, &root) else {
        return false;
    };
    relative.split('/').filter(|part| !part.is_empty()).count() == 3
        && is_android_private_backend_path(path, user_id)
}

fn is_android_app_private_relative_path(relative: &str) -> bool {
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    if parts.next() != Some("Android") {
        return false;
    }
    matches!(parts.next(), Some("data" | "media" | "obb"))
}

// 判断相对路径是否属于走 private_real_root 的私有子树，包含 Android 目录节点自身。
// 覆盖 Android 这一层是为了让它与 Android/data|media|obb 同根，避免 readdir 因父子
// 异根而丢弃这三个子目录；Android 下的其余条目同源同分区，改根不影响可见性。
fn is_android_private_storage_subtree_relative_path(relative: &str) -> bool {
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    if parts.next() != Some("Android") {
        return false;
    }
    parts
        .next()
        .is_none_or(|second| matches!(second, "data" | "media" | "obb"))
}

/// 判断相对路径是否是会话自有 `Android/media/<pkg>/` 下的 sqlite 数据库或边车文件。
///
/// 只有这类文件需要经 MediaProvider FUSE 视图访问：SQLite 的 WAL 依赖跨进程共享的
/// `-shm` mmap 与文件锁，宿主直连 f2fs 与其它调用方经 MediaProvider FUSE 的内核缓存
/// 是两个互不通知的缓存层，数据库文件删除重建后两层各持一个代际，读取撕裂表现为
/// `SQLITE_CORRUPT`。大小写判定与 `is_android_private_storage_subtree_relative_path`
/// 保持同一约定（rel 中目录段为规范小写/大小写）。
fn is_own_media_sqlite_relative_path(relative: &str, package_name: &str) -> bool {
    if package_name.is_empty() || !paths::is_sqlite_database_or_sidecar_path(relative) {
        return false;
    }
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    if parts.next() != Some("Android") {
        return false;
    }
    if parts.next() != Some("media") {
        return false;
    }
    parts
        .next()
        .is_some_and(|package| paths::eq_ignore_case(package, package_name))
}

/// 判断相对路径是否位于任一应用私有外部存储目录下的 SQLite 文件。
///
/// 监视专用会话可能代表应用读取其它应用拥有的数据库；这类跨应用访问不满足
/// `is_own_media_sqlite_relative_path`，但损坏的 `-shm` 仍必须删除旧 inode 后重建。
fn is_android_private_sqlite_relative_path(relative: &str) -> bool {
    if !paths::is_sqlite_database_or_sidecar_path(relative) {
        return false;
    }
    let mut parts = relative.split('/').filter(|part| !part.is_empty());
    if parts.next() != Some("Android") {
        return false;
    }
    matches!(parts.next(), Some("data" | "media" | "obb")) && parts.next().is_some()
}
