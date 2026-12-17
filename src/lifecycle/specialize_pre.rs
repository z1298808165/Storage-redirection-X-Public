// 应用 specialize 前流程：配置加载、决策重定向和监控、发送挂载请求
mod identity;
mod payload;
mod perf;
mod route;
mod writer_state;

use super::RuntimeFlow;
use super::mount_request::send_mount_request;
use identity::ProcessIdentity;
use payload::{CompanionMountRequest, build_companion_request_payload};
use perf::{SpecializePerf, SpecializePerfStages, log_specialize_perf};
use route::RouteConfigSnapshot;
use writer_state::{
    SystemWriterContext, mark_media_hook_deferred, record_media_hook_install_state,
    resolve_system_writer_context, should_defer_media_boot_extras,
    should_install_java_hook_for_writer, should_keep_fuse_fix_armed_before_boot,
};

use crate::config::{SettingsHub, watcher};
use crate::java_hook;
use crate::logging::Logger;
use crate::monitor::AuditTrail;
use crate::platform;
use crate::platform::module_paths;
use crate::platform::paths::monotonic_ms;
use crate::redirect::{PathRouter, policy};
use crate::zygisk::{abi, jni};
use std::sync::atomic::{AtomicU64, Ordering};

static MONITOR_HOOK_PROCESS_COUNT: AtomicU64 = AtomicU64::new(0);

impl RuntimeFlow {
    // 请求 Zygisk 在 postAppSpecialize 后卸载模块 .so
    pub(super) fn request_dlclose(&self) {
        if self.should_keep_module_loaded {
            log::debug!(
                "dlclose skipped pid={} pkg={}",
                self.app_pid,
                self.package_name
            );
            return;
        }
        if let Some(api) = self.api.as_ref() {
            api.set_option(abi::ZygiskOption::DlcloseModuleLibrary);
            log::debug!(
                "dlclose requested pid={} pkg={}",
                self.app_pid,
                self.package_name
            );
        }
    }

    // 汇总各阶段统计并输出退出点性能日志，避免每个退出点重复罗列全部字段
    fn log_specialize_exit(
        &self,
        exit_reason: &str,
        app_count: usize,
        is_system_writer: bool,
        stages: &SpecializePerfStages,
    ) {
        log_specialize_perf(&SpecializePerf {
            package_name: &self.package_name,
            exit_reason,
            pid: self.app_pid,
            uid: self.app_uid,
            app_count,
            should_redirect: self.should_redirect,
            should_monitor: self.should_monitor,
            is_system_writer,
            is_diagnostic: self.is_diagnostic_process,
            is_hook_redirect: self.is_system_writer_hook_redirect,
            allow_count: stages.allow_count,
            excluded_count: stages.excluded_count,
            mapping_count: stages.mapping_count,
            payload_bytes: stages.payload_bytes,
            config_init_ms: stages.config_init_ms,
            config_reload_ms: stages.config_reload_ms,
            shared_uid_ms: stages.shared_uid_ms,
            decision_ms: stages.decision_ms,
            writer_context_ms: stages.writer_context_ms,
            enabled_scan_ms: stages.enabled_scan_ms,
            route_ms: stages.route_ms,
            payload_ms: stages.payload_ms,
            send_ms: stages.send_ms,
            total_ms: monotonic_ms().saturating_sub(stages.started_ms),
        });
    }

    /// 解析 specialize 身份并完成进程级初始化：登记 MediaProvider 进入标记、复位
    /// 状态位、读出应用数据目录、按需保留 writer 配置目录 FD、解析包名别名。
    ///
    /// 这些动作必须先于任何提前返回分支（fast bypass 等）：MediaProvider 的进入标记
    /// 用于区分「从未走到 install」与「走了但失败」，app_data_dir 是 post 阶段清理与
    /// 挂载请求的输入；身份不可解析时返回 None，调用方直接返回。
    fn resolve_specialize_identity(
        &mut self,
        args: *mut abi::AppSpecializeArgs,
    ) -> Option<ProcessIdentity> {
        if args.is_null() {
            return None;
        }

        // SAFETY: args 由 Zygisk 框架在 specialize 前传入，非空已由上一行确认。
        let args = unsafe { &mut *args };
        let Some(process) = ProcessIdentity::from_args(self.env, args) else {
            log::warn!("nice_name empty");
            return None;
        };
        self.package_name.clone_from(&process.package_name);
        self.app_uid = process.uid;
        self.app_pid = process.pid;

        // 日志汇必须在任何"结论性"日志之前装上。
        //
        // 此前它在 configure_monitoring() 之后才 init，于是更早产生的结论全部写进了
        // 虚空：真机实测（HyperOS 2026-11-05）`monitor init`、`module dir fd open`
        // 各有 0 条记录，而同一次 specialize 里 `hook manager init` 有记录——差别
        // 只在于后者发生在 init 之后。这类行恰好是"这个进程到底被判定成什么"的
        // 唯一证据，缺了只能靠猜。ensure_log_adapter 是 Once，重复调用无副作用。
        Logger::init(Some(&self.package_name));

        // MediaProvider 一进入 specialize 就登记，早于任何提前返回分支。
        //
        // 只有终态（init_ok/init_failed/dex_unavailable）时才能说明走到了
        // install_java_hook；若最终只留下 specialize_enter，说明模块已注入该进程
        // 但从更早的分支返回了。两者需要相反的修复，而 logcat 采集晚于
        // MediaProvider specialize、writer 进程又不写模块日志文件，事后无从区分。
        if policy::is_media_provider_package(&self.package_name) {
            record_media_hook_install_state("specialize_enter");
        }

        log::debug!(
            "proc ctx nice={} pkg={} uid={} pid={}",
            process.nice_name,
            self.package_name,
            self.app_uid,
            self.app_pid
        );

        self.is_mount_request_sent = false;
        self.is_mount_applied = false;
        self.deferred_mount_payload.clear();
        self.is_system_writer_hook_redirect = false;
        self.should_install_app_redirect_hook = false;
        self.is_system_writer_boot_lite = false;
        self.is_file_monitor_ui = false;
        self.should_install_fuse_fix = false;
        self.should_skip_post_work = false;
        self.should_keep_module_loaded = false;

        // 应用数据目录要在任何提前返回之前读出来：post 阶段的历史标记清理、以及挂载请求
        // 都依赖它，而 pre 存在多条会直接返回的分支（无有效配置的 fast bypass 等）。
        self.app_data_dir = if args.app_data_dir.is_null() {
            String::new()
        } else {
            // SAFETY: Zygisk 传入的 app_data_dir 在 specialize 前已由框架提供；这里只读取其 JNI 引用，
            // 不延长生命周期，也不写入该指针指向的对象。
            jni::get_jstring_utf8(self.env, unsafe { *args.app_data_dir })
        };

        // 系统代写进程在 specialize 后可能无法通过绝对路径访问模块目录。先保留
        // Zygisk 模块目录 FD，让 UID 归因与其余配置共用同一可访问来源。
        if should_open_writer_config_fd_before_uid_resolution(&self.package_name) {
            self.open_module_dir_fd_for_writer();
            policy::set_shared_uid_config_dir(&self.writer_config_dir());
        } else {
            policy::refresh_shared_uid_cache();
        }
        if let Some(config_package) =
            resolve_config_package_for_uid(&self.package_name, self.app_uid)
            && config_package != self.package_name
        {
            log::info!(
                "proc pkg alias nice={} pkg={} -> {} uid={}",
                process.nice_name,
                self.package_name,
                config_package,
                self.app_uid
            );
            self.package_name = config_package;
        }

        Some(process)
    }

    /// 初始化配置中心并求出本应用的重定向/监视决策，按 perf 阶段记录耗时。
    ///
    /// `needs_writer_config_dir` 为真时先打开 writer 配置目录 FD 并设为共享 UID
    /// 配置源；返回外层 None 表示配置初始化失败（已清理 FD，调用方直接返回），
    /// 内层 Some/None 表示是否打开了 writer 配置目录。
    fn init_config_and_decisions(
        &mut self,
        needs_writer_config_dir: bool,
        perf_stages: &mut SpecializePerfStages,
    ) -> Option<Option<String>> {
        let config = SettingsHub::instance();
        let writer_config_dir = if needs_writer_config_dir {
            self.open_module_dir_fd_for_writer();
            let config_dir = self.writer_config_dir();
            policy::set_shared_uid_config_dir(&config_dir);
            Some(config_dir)
        } else {
            None
        };
        let config_init_started_ms = monotonic_ms();
        if !config.init(writer_config_dir.as_deref()) {
            self.close_module_dir_fd();
            log::warn!("config init failed");
            return None;
        }
        perf_stages.config_init_ms = monotonic_ms().saturating_sub(config_init_started_ms);

        let config_reload_started_ms = monotonic_ms();
        config.reload_if_changed();
        perf_stages.config_reload_ms = monotonic_ms().saturating_sub(config_reload_started_ms);
        let shared_uid_started_ms = monotonic_ms();
        policy::refresh_shared_uid_cache();
        perf_stages.shared_uid_ms = monotonic_ms().saturating_sub(shared_uid_started_ms);

        let decision_started_ms = monotonic_ms();
        self.should_redirect = config.should_redirect(&self.package_name, self.app_uid);
        self.should_monitor = config.should_monitor(&self.package_name, self.app_uid);
        perf_stages.decision_ms = monotonic_ms().saturating_sub(decision_started_ms);
        Some(writer_config_dir)
    }

    pub fn pre_app_specialize(&mut self, args: *mut abi::AppSpecializeArgs) {
        let mut perf_stages = SpecializePerfStages::new(monotonic_ms());
        let Some(process) = self.resolve_specialize_identity(args) else {
            // 身份解析失败是该进程「完全没有下文」的唯一解释，必须留痕：它连
            // package_name 都没有，后面的任何结论行都不会出现。
            log::warn!("specialize identity unresolved");
            return;
        };

        let is_system_writer = policy::is_system_writer_package(&self.package_name)
            || policy::is_legacy_writer_process_name(&self.package_name);
        let is_shared_uid_writer = policy::is_shared_uid_process(self.app_uid);
        let is_monitor_bridge = policy::is_file_monitor_bridge_package(&self.package_name);
        self.is_file_monitor_ui =
            is_file_monitor_ui_process(&self.package_name, &process.nice_name);
        // 系统链路进程的 specialize 结论必须无条件留痕（见字段注释）：info 会被
        // verbose 门禁挡掉，而这类进程一旦走 bypass，事后连"它被判成了什么"都查不到。
        self.is_diagnostic_process = is_system_writer
            || is_shared_uid_writer
            || is_monitor_bridge
            || self.is_file_monitor_ui;
        if self.is_file_monitor_ui {
            // 选择器只注入最小 Java hook：从 activity 取发起方，把带路径的
            // provider_open 记录投给 daemon。不挂视图、不装 PLT hook、不加载配置
            // （本分支在配置加载之前），避免重演「给系统进程挂视图导致 SAF 空白」。
            if policy::is_saf_picker_package(&self.package_name) {
                let hooked = java_hook::is_available() && java_hook::init_documents_ui(self.env);
                log::warn!(
                    "saf picker hook pkg={} uid={} hooked={}",
                    self.package_name,
                    self.app_uid,
                    hooked
                );
                self.should_skip_post_work = true;
                self.close_module_dir_fd();
                self.log_specialize_exit("saf_picker", 0, is_system_writer, &perf_stages);
                return;
            }
            self.should_skip_post_work = true;
            self.close_module_dir_fd();
            self.request_dlclose();
            // 这条是"该进程为什么没被 hook"的唯一结论，诊断进程必须无条件可见。
            log::warn!(
                "file monitor UI daemon-only bypass pkg={} nice={} uid={} pid={}",
                self.package_name,
                process.nice_name,
                self.app_uid,
                self.app_pid
            );
            return;
        }
        let saf_rows = self.package_name == policy::EXTERNAL_STORAGE_PROVIDER
            && process.nice_name == policy::EXTERNAL_STORAGE_PROVIDER
            && java_hook::init_external_storage(self.env);
        if self.package_name == policy::EXTERNAL_STORAGE_PROVIDER {
            log::warn!(
                "saf provider setup pkg={} nice={} uid={} hook_installed={}",
                self.package_name,
                process.nice_name,
                self.app_uid,
                saf_rows
            );
        }
        self.should_keep_module_loaded |= saf_rows;
        let has_effective_config =
            has_effective_app_config_for_uid(&self.package_name, self.app_uid);
        if should_fast_bypass_app_config(
            is_system_writer,
            is_shared_uid_writer,
            is_monitor_bridge,
            has_effective_config,
            config_file_monitor_enabled(),
            &self.package_name,
            self.app_uid,
        ) {
            self.should_skip_post_work = true;
            self.close_module_dir_fd();
            self.request_dlclose();
            if self.is_diagnostic_process {
                log::warn!(
                    "app config inactive, fast bypass pkg={} uid={}",
                    self.package_name,
                    self.app_uid
                );
            } else {
                log::debug!(
                    "app config inactive, fast bypass pkg={} uid={}",
                    self.package_name,
                    self.app_uid
                );
            }
            return;
        }

        let Some(writer_config_dir) = self.init_config_and_decisions(
            is_system_writer || is_shared_uid_writer || is_monitor_bridge,
            &mut perf_stages,
        ) else {
            return;
        };
        let config = SettingsHub::instance();

        // 隔离进程无 FUSE 挂载和存储权限，跳过重定向
        if should_skip_isolated_uid(self.app_uid) {
            if self.should_redirect {
                log::info!("isolated uid skip redirect uid={}", self.app_uid);
                self.should_redirect = false;
            }
            if !self.should_redirect && !self.should_monitor {
                self.request_dlclose();
            }
            self.close_module_dir_fd();
            self.log_specialize_exit(
                "isolated",
                config.get_app_count(),
                is_system_writer,
                &perf_stages,
            );
            return;
        }

        if is_system_writer {
            log::info!(
                "writer init pkg={} uid={} apps={} redirect={} monitor={}",
                self.package_name,
                self.app_uid,
                config.get_app_count(),
                self.should_redirect,
                self.should_monitor
            );
        }

        let writer_context_started_ms = monotonic_ms();
        let mut writer_context = resolve_system_writer_context(
            &self.package_name,
            self.app_uid,
            config,
            &mut self.should_redirect,
            &mut self.should_monitor,
            &mut self.is_system_writer_hook_redirect,
        );
        self.should_install_fuse_fix = writer_context.should_install_fuse_fix;
        if self.should_install_fuse_fix {
            self.should_keep_module_loaded = true;
        }
        perf_stages.writer_context_ms = monotonic_ms().saturating_sub(writer_context_started_ms);

        let enabled_scan_started_ms = monotonic_ms();
        let has_enabled_apps = if is_system_writer {
            config.has_effective_enabled_redirect_apps_for_user(self.app_uid)
        } else {
            config.has_enabled_redirect_apps_for_user(self.app_uid)
        };
        perf_stages.enabled_scan_ms = monotonic_ms().saturating_sub(enabled_scan_started_ms);
        if is_system_writer {
            log::info!(
                "writer final pkg={} uid={} apps={} enabled={} redirect={} monitor={} hook_redirect={} fuse_fix={}",
                self.package_name,
                self.app_uid,
                config.get_app_count(),
                has_enabled_apps,
                self.should_redirect,
                self.should_monitor,
                self.is_system_writer_hook_redirect,
                self.should_install_fuse_fix
            );
        }

        // 仅为其副作用调用：置 boot_lite、撤下 fuse fix 并落推迟标记。
        // 返回值不参与 Java hook 决策——MediaProvider 的 Java hook 无论是否推迟
        // 都要预装，两者相互独立。
        self.defer_media_boot_extras_if_needed(&writer_context);
        let should_install_media_provider_java_hook =
            should_install_java_hook_for_writer(&writer_context);
        if should_install_media_provider_java_hook {
            self.should_keep_module_loaded = true;
        }

        let is_monitor_only = self.should_monitor && !self.should_redirect;
        if !self.should_redirect && !is_monitor_only && !should_install_media_provider_java_hook {
            if saf_rows || !self.should_keep_module_loaded {
                // 仅保留 SAF 行回调或即将卸载时，post 阶段都无需保留配置 FD。
                self.should_skip_post_work = true;
                self.close_module_dir_fd();
            } else {
                log::info!("module dir fd kept for runtime config reload");
            }
            self.request_dlclose();
            self.log_specialize_exit(
                "bypass",
                config.get_app_count(),
                is_system_writer,
                &perf_stages,
            );
            return;
        }

        self.configure_monitoring();

        // MediaProvider 的重定向 Java hook 仍在 pre 阶段安装；SAF 来源识别
        // 走 native 文件监视路径，避免在系统 provider 内加载 LSPlant。
        if should_install_media_provider_java_hook {
            // Java hook 会在零配置启动时预装并跨配置热加载继续工作。仅登记
            // 系统写入进程身份，使后续回调能刷新监控状态，不在这里安装 PLT hook。
            crate::hook::InterceptHub::instance().register_runtime_identity(&self.package_name);
            install_java_hook(self.env);
        } else if (writer_context.is_system_writer || writer_context.is_monitor_bridge)
            && !writer_context.is_media_provider
            && (self.is_system_writer_hook_redirect || self.should_monitor)
        {
            log::info!(
                "java hook skip: non-media bridge/shared writer pkg={} uid={}",
                self.package_name,
                self.app_uid
            );
        }

        self.configure_writer_runtime_watch(&writer_context, writer_config_dir.as_deref());
        log::info!(
            "app start pkg={} redirect={} monitor={}",
            self.package_name,
            self.should_redirect,
            self.should_monitor
        );

        let route_config_started_ms = monotonic_ms();
        let (
            allowed_real_paths,
            excluded_real_paths,
            sandboxed_paths,
            read_only_paths,
            path_mappings,
            is_mapping_mode_only,
            redirect_base,
        ) = if self.should_redirect {
            log::info!("config loaded apps={}", config.get_app_count());
            PathRouter::instance().init();

            let resolved_profile =
                config.get_resolved_user_profile_snapshot(&self.package_name, self.app_uid);
            let mut route_config =
                RouteConfigSnapshot::from_resolved_profile(resolved_profile.as_ref());

            route_config.log_config_summary(&self.package_name);
            route_config.log_config_details();
            route_config
                .apply_writer_override(&mut writer_context, self.is_system_writer_hook_redirect);

            let RouteConfigSnapshot {
                allowed_real_paths,
                excluded_real_paths,
                sandboxed_paths,
                read_only_paths,
                path_mappings,
                is_mapping_mode_only,
            } = route_config;

            let user_id = resolved_profile.as_ref().map_or_else(
                || platform::user_id_from_uid(self.app_uid),
                |resolved| resolved.user_id,
            );
            let redirect_base = resolved_profile.as_ref().map_or_else(
                || platform::paths::default_redirect_target(&self.package_name, user_id),
                |resolved| resolved.redirect_target.clone(),
            );
            (
                allowed_real_paths,
                excluded_real_paths,
                sandboxed_paths,
                read_only_paths,
                path_mappings,
                is_mapping_mode_only,
                redirect_base,
            )
        } else {
            let user_id = platform::user_id_from_uid(self.app_uid);
            (
                Vec::new(),
                Vec::new(),
                Vec::new(),
                Vec::new(),
                Vec::new(),
                false,
                platform::paths::storage_user_root_for_user(user_id),
            )
        };

        if self.should_redirect {
            RouteConfigSnapshot::configure_router(
                &self.package_name,
                self.app_uid,
                &redirect_base,
                self.is_system_writer_hook_redirect,
                &allowed_real_paths,
                &excluded_real_paths,
                &sandboxed_paths,
                &read_only_paths,
                &path_mappings,
                is_mapping_mode_only,
            );
        }
        // specialize_post 的挂载落定判据要按模式分支，这里把结论带过去。
        self.is_mapping_mode_only = is_mapping_mode_only;
        perf_stages.route_ms = if self.should_redirect {
            monotonic_ms().saturating_sub(route_config_started_ms)
        } else {
            0
        };
        perf_stages.allow_count = allowed_real_paths.len();
        perf_stages.excluded_count = excluded_real_paths.len();
        perf_stages.mapping_count = path_mappings.len();

        // 仅映射模式与重定向模式的规模日志字段完全一致，只有前缀不同
        log::info!(
            "{} allow={} excl={} sandbox={} ro={} map={}",
            if is_monitor_only {
                "monitor-only"
            } else if is_mapping_mode_only {
                "map-only"
            } else {
                "redirect"
            },
            allowed_real_paths.len(),
            excluded_real_paths.len(),
            sandboxed_paths.len(),
            read_only_paths.len(),
            path_mappings.len()
        );

        log::info!(
            "monitor pkg={} on={}",
            self.package_name,
            self.should_monitor
        );

        let storage_backend_mode = if is_monitor_only {
            crate::config::StorageBackendMode::Fuse
        } else {
            config.storage_backend_mode()
        };
        let is_file_monitor_enabled = config.is_file_monitor_enabled();
        let app_redirect_hook_reason = app_redirect_hook_reason_for_process();
        self.should_install_app_redirect_hook = app_redirect_hook_reason.is_some();
        if self.should_install_app_redirect_hook {
            self.should_keep_module_loaded = true;
            log::info!(
                "app redirect hook enabled pkg={} reason={}",
                self.package_name,
                app_redirect_hook_reason.unwrap_or("unknown")
            );
        }

        if self.is_system_writer_hook_redirect {
            log::info!("writer skip companion mount (per-caller hook)");
            self.log_specialize_exit(
                "writer_hook",
                config.get_app_count(),
                is_system_writer,
                &perf_stages,
            );
            return;
        }

        // 只监视、零规则、非系统写者的进程没有任何重定向能力：给它挂模块视图只会
        // 换上一份对 /storage/emulated 根节点 stat 失败的副本，导致
        // ExternalStorageProvider 把每个文件判成受限、SAF 目录静默返回 0 行。
        // 系统写者（下载提供器）是 SAF 桥，不能一起停掉。
        if is_monitor_only
            && !is_system_writer
            && allowed_real_paths.is_empty()
            && excluded_real_paths.is_empty()
            && sandboxed_paths.is_empty()
            && read_only_paths.is_empty()
            && path_mappings.is_empty()
        {
            log::info!(
                "monitor-only skip companion mount pkg={} (no rules, keep system view)",
                self.package_name
            );
            self.should_skip_post_work = true;
            // monitor-only 的桥进程可能为读 writer 配置打开过模块目录 fd；本分支
            // 直接返回，按其它 bypass 的做法一并关掉（未打开时该调用是空操作）。
            self.close_module_dir_fd();
            self.log_specialize_exit(
                "monitor_no_rules",
                config.get_app_count(),
                is_system_writer,
                &perf_stages,
            );
            return;
        }

        log::info!(
            "mount request cfg pkg={} backend_requested=auto file_monitor={} allow={} excl={} sandbox={} ro={} map={} map_only={}",
            self.package_name,
            is_file_monitor_enabled,
            allowed_real_paths.len(),
            excluded_real_paths.len(),
            sandboxed_paths.len(),
            read_only_paths.len(),
            path_mappings.len(),
            is_mapping_mode_only
        );

        let payload_started_ms = monotonic_ms();
        let payload = build_companion_request_payload(&CompanionMountRequest {
            pid: self.app_pid,
            uid: self.app_uid,
            package_name: &self.package_name,
            app_data_dir: &self.app_data_dir,
            storage_backend_mode,
            is_file_monitor_enabled,
            redirect_target: &redirect_base,
            allowed_real_paths: &allowed_real_paths,
            excluded_real_paths: &excluded_real_paths,
            sandboxed_paths: &sandboxed_paths,
            read_only_paths: &read_only_paths,
            path_mappings: &path_mappings,
            is_mapping_mode_only,
            is_monitor_only,
            operation: "apply",
            config_version: config.config_version(),
        });
        perf_stages.payload_ms = monotonic_ms().saturating_sub(payload_started_ms);
        perf_stages.payload_bytes = payload.len();
        if payload.is_empty() {
            self.log_specialize_exit(
                "empty_payload",
                config.get_app_count(),
                is_system_writer,
                &perf_stages,
            );
            return;
        }

        // 这里不再写 mount intent。应用进程（zygote 域、uid 10xxx）对模块目录没有写
        // 权限，`mark_planned` 必然失败——真机一轮开机里它留下 71 条
        // `mount intent write failed`，而意图状态本身并没有写进去。意图从 daemon /
        // companion 收到请求时写 `applying` 开始记录，结束后写 mounted / failed。

        // 预挂载路径与兜底路径的发送动作完全一致，只有额外日志和退出原因不同
        let is_pre_mount_request = !is_system_writer && !is_shared_uid_writer && !is_monitor_bridge;
        let send_started_ms = monotonic_ms();
        self.is_mount_request_sent = send_mount_request(self.api.as_ref(), &payload);
        perf_stages.send_ms = monotonic_ms().saturating_sub(send_started_ms);
        if is_pre_mount_request {
            log::info!(
                "mount request sent pre pkg={} sent={} payload={} map_only={}",
                self.package_name,
                self.is_mount_request_sent,
                perf_stages.payload_bytes,
                is_mapping_mode_only
            );
        }
        self.log_specialize_exit(
            if is_pre_mount_request {
                "mount_request_pre"
            } else {
                "mount_request"
            },
            config.get_app_count(),
            is_system_writer,
            &perf_stages,
        );
    }

    pub(super) fn send_deferred_mount_request(&mut self) {
        if self.deferred_mount_payload.is_empty() {
            return;
        }

        let payload = std::mem::take(&mut self.deferred_mount_payload);
        if send_mount_request(self.api.as_ref(), &payload) {
            self.is_mount_request_sent = true;
        }
        log::info!(
            "post mount request sent pkg={} sent={} payload={}",
            self.package_name,
            self.is_mount_request_sent,
            payload.len()
        );
    }

    fn writer_config_dir(&self) -> String {
        if self.module_dir_fd >= 0 {
            format!("/proc/self/fd/{}/config", self.module_dir_fd)
        } else {
            module_paths::CONFIG_DIR.to_string()
        }
    }

    fn open_module_dir_fd_for_writer(&mut self) {
        if self.module_dir_fd >= 0 {
            return;
        }
        let Some(api) = self.api.as_ref() else {
            return;
        };
        let fd = api.get_module_dir();
        if fd < 0 {
            return;
        }
        if !api.exempt_fd(fd) {
            // info 而非 warn：zygisk 未导出 `exempt_fd`（或本机 ABI 不提供）时这里恒为假，
            // 而 fd 只在 pre 阶段用于读配置，不豁免不影响功能——它只影响该 fd 能否活到
            // specialize 之后。真机每个应用启动固定刷一条 warn，是纯噪音。
            log::info!("module dir fd exempt unavailable fd={}", fd);
        }
        log::info!("module dir fd open fd={}", fd);
        self.module_dir_fd = fd;
    }

    fn close_module_dir_fd(&mut self) {
        if self.module_dir_fd < 0 {
            return;
        }
        let fd = self.module_dir_fd;
        self.module_dir_fd = -1;
        unsafe {
            libc::close(fd);
        }
        log::info!("module dir fd closed fd={}", fd);
    }

    fn configure_monitoring(&self) {
        let trail = AuditTrail::instance();
        if !self.should_monitor {
            trail.set_enabled(false);
            // 「关掉监视」与「根本没走到这里」在事后完全无法区分，而系统链路的
            // 进程恰恰最需要这个区分（真机实测 MP 从来没打过 monitor init，
            // 到底是这里关掉了、还是更早的分支就返回了，只能靠猜）。
            if self.is_diagnostic_process {
                log::warn!(
                    "monitor disabled pkg={} uid={} redirect={} hook_redirect={}",
                    self.package_name,
                    self.app_uid,
                    self.should_redirect,
                    self.is_system_writer_hook_redirect
                );
            }
            return;
        }

        trail.set_enabled(true);

        let mut monitor_package = self.package_name.clone();
        if policy::is_shared_uid_process(self.app_uid) {
            let shared_uid = policy::get_shared_uid_packages_string(self.app_uid);
            if !shared_uid.is_empty() {
                monitor_package = shared_uid;
            }
        }
        trail.init(&monitor_package, self.app_uid);

        let monitor_fd = trail.get_log_fd();
        if let Some(api) = self.api.as_ref()
            && monitor_fd >= 0
        {
            if api.exempt_fd(monitor_fd) {
                log::info!("monitor log fd exempt fd={}", monitor_fd);
            } else {
                log::info!("monitor log fd exempt unavailable fd={}", monitor_fd);
            }
        }

        let hook_count = MONITOR_HOOK_PROCESS_COUNT.fetch_add(1, Ordering::Relaxed) + 1;
        log::info!(
            "monitor hook procs total={} cur={}",
            hook_count,
            self.package_name
        );
    }

    fn configure_writer_runtime_watch(
        &self,
        writer_context: &SystemWriterContext,
        writer_config_dir: Option<&str>,
    ) {
        if !writer_context.is_system_writer && !writer_context.is_monitor_bridge {
            return;
        }

        log::info!("runtime config watch: file log off, logcat only");
        let config_watch_dir = writer_config_dir.unwrap_or(module_paths::CONFIG_DIR);
        let inotify_fd = watcher::init(config_watch_dir);
        if let Some(api) = self.api.as_ref()
            && inotify_fd >= 0
        {
            if api.exempt_fd(inotify_fd) {
                log::info!("config watch fd exempt fd={}", inotify_fd);
            } else {
                log::info!("config watch fd exempt unavailable fd={}", inotify_fd);
            }
        }
    }

    // 只产生副作用，不返回判定结果：调用方不需要知道是否推迟，
    // Java hook 的安装决策与推迟状态无关。
    fn defer_media_boot_extras_if_needed(&mut self, writer_context: &SystemWriterContext) {
        let should_defer = should_defer_media_boot_extras(
            writer_context.is_media_provider,
            self.is_system_writer_hook_redirect,
            self.should_install_fuse_fix,
        );
        if !should_defer {
            return;
        }

        self.is_system_writer_boot_lite = self.is_system_writer_hook_redirect;
        // Android 17 不能靠 heal 重启 Provider，必须保持 fuse fix 武装并在
        // boot 完成后由 libfuse_jni/dlopen 触发安装；旧版本沿用推迟清零。
        if !should_keep_fuse_fix_armed_before_boot() {
            if self.should_install_fuse_fix {
                self.should_install_fuse_fix = false;
                self.should_keep_module_loaded = false;
            }
        } else {
            self.should_keep_module_loaded = true;
        }
        mark_media_hook_deferred();
        log::warn!(
            "writer boot extras deferred until boot_completed pkg={} uid={} redirect_hook={} boot_lite={} fuse_fix={}",
            self.package_name,
            self.app_uid,
            self.is_system_writer_hook_redirect,
            self.is_system_writer_boot_lite,
            writer_context.should_install_fuse_fix
        );
    }
}

/// 诊断开关：`.disable_mp_hooks` 存在时跳过 MediaProvider 进程内全部模块 hook
/// （Java hook / PLT hook / fuse-fix），用于二分定位「hook 引发应用行为异常」类
/// 问题；正常构建与用户环境不存在该文件，零影响。
pub(crate) fn mp_hooks_disabled() -> bool {
    std::path::Path::new(crate::platform::module_paths::MODULE_DIR)
        .join(".disable_mp_hooks")
        .exists()
}

/// 诊断开关：`.disable_fuse_fix` 只跳过 fuse-fix（对 MP 原生 FuseDaemon 的
/// native 补丁），Java hook 与 PLT hook 保持安装。
pub(crate) fn fuse_fix_disabled() -> bool {
    std::path::Path::new(crate::platform::module_paths::MODULE_DIR)
        .join(".disable_fuse_fix")
        .exists()
}

/// 诊断开关：`.disable_plt_hook` 只跳过 MP 的 PLT/media-runtime hook。
pub(crate) fn plt_hook_disabled() -> bool {
    std::path::Path::new(crate::platform::module_paths::MODULE_DIR)
        .join(".disable_plt_hook")
        .exists()
}

/// 诊断开关：`.disable_java_hook` 只跳过 MP 的 Java hook（LSPlant）。
pub(crate) fn java_hook_disabled() -> bool {
    std::path::Path::new(crate::platform::module_paths::MODULE_DIR)
        .join(".disable_java_hook")
        .exists()
}

fn install_java_hook(env: *mut jni_sys::JNIEnv) {
    if java_hook_disabled() {
        log::info!("java hook skip: disabled by diagnostic marker");
        record_media_hook_install_state("java_hook_disabled");
        return;
    }
    // MediaProvider 主进程的 Java hook 保持启用
    // 用于 Caller 识别，工作稳定
    if !java_hook::is_available() {
        log::info!("java hook skip: hooker dex unavailable");
        record_media_hook_install_state("dex_unavailable");
        return;
    }
    log::info!("java hook available dex_bytes={}", java_hook::dex_len());
    if java_hook::init_once(env) {
        log::info!("java hook init ok");
        record_media_hook_install_state("init_ok");
    } else {
        log::warn!("java hook init failed");
        record_media_hook_install_state("init_failed");
    }
}

fn has_effective_app_config_for_uid(package_name: &str, uid: i32) -> bool {
    if package_name.is_empty() || uid < 0 {
        return false;
    }

    let user_id = platform::user_id_from_uid(uid);
    if user_id < 0 {
        return false;
    }

    SettingsHub::instance().has_enabled_user_profile_in_raw_config(package_name, user_id)
}

fn should_fast_bypass_app_config(
    is_system_writer: bool,
    is_shared_uid_writer: bool,
    is_monitor_bridge: bool,
    has_effective_config: bool,
    file_monitor_enabled: bool,
    package_name: &str,
    uid: i32,
) -> bool {
    !is_system_writer
        && !is_shared_uid_writer
        && !is_monitor_bridge
        && !has_effective_config
        && !crate::config::should_capture_unconfigured_app(package_name, uid, file_monitor_enabled)
}

fn config_file_monitor_enabled() -> bool {
    SettingsHub::instance().is_file_monitor_enabled()
}

fn should_open_writer_config_fd_before_uid_resolution(package_name: &str) -> bool {
    policy::is_system_writer_package(package_name)
        || policy::is_legacy_writer_process_name(package_name)
        || policy::is_file_monitor_bridge_package(package_name)
}

fn is_file_monitor_ui_process(package_name: &str, nice_name: &str) -> bool {
    policy::is_file_monitor_ui_package(package_name) || is_legacy_file_monitor_ui_process(nice_name)
}

fn is_legacy_file_monitor_ui_process(nice_name: &str) -> bool {
    nice_name == "android.process.mediaUI" || nice_name.ends_with(":PhotoPicker")
}

fn should_skip_isolated_uid(uid: i32) -> bool {
    platform::is_isolated_uid(uid)
}

fn resolve_config_package_for_uid(package_name: &str, uid: i32) -> Option<String> {
    if uid < 0 || package_name.is_empty() || has_effective_app_config_for_uid(package_name, uid) {
        return None;
    }

    if package_name == "android.process.media"
        && policy::get_uid_for_package_in_user(
            "com.android.providers.downloads",
            platform::user_id_from_uid(uid),
        ) == uid
    {
        return Some("com.android.providers.downloads".to_string());
    }

    let mut configured_packages: Vec<String> = policy::get_packages_for_uid(uid)
        .into_iter()
        .filter(|pkg| !pkg.is_empty() && !policy::is_system_writer_package(pkg))
        .filter(|pkg| has_effective_app_config_for_uid(pkg, uid))
        .collect();
    configured_packages.sort();
    configured_packages.dedup();

    if configured_packages.len() == 1 {
        return configured_packages.pop();
    }

    if package_name == "android.process.mediaUI"
        && configured_packages
            .iter()
            .any(|pkg| pkg == "com.android.providers.downloads.ui")
    {
        return Some("com.android.providers.downloads.ui".to_string());
    }

    None
}

/// 判断普通应用是否需要安装重定向 hook。
///
/// 按架构约束，普通应用只走 companion mount 路径，因此这里恒定返回 `None`：
/// PLT 写入 hook 可能碰到 JIT/memfd 保护页，也会破坏测试流要求的
/// “普通应用不安装 hook”边界。保留该函数是为了让调用点显式表达这一决策，
/// 不要按“未实现”补回 hook 分支；若确实需要该能力，属于上游 hook 库的缺口，
/// 应按 docs/upstream-hook-dependencies.md 单独提出。
fn app_redirect_hook_reason_for_process() -> Option<&'static str> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_monitor_ui_bypass_covers_system_oem_and_legacy_names() {
        assert!(is_file_monitor_ui_process(
            "com.android.documentsui",
            "com.android.documentsui"
        ));
        assert!(is_file_monitor_ui_process(
            "com.coloros.filemanager",
            "com.coloros.filemanager"
        ));
        assert!(is_file_monitor_ui_process(
            "com.android.providers.media",
            "com.android.providers.media:PhotoPicker"
        ));
        assert!(is_file_monitor_ui_process(
            "android.process.mediaUI",
            "android.process.mediaUI"
        ));
        assert!(!is_file_monitor_ui_process(
            "com.android.providers.downloads",
            "com.android.providers.downloads"
        ));
    }
}
