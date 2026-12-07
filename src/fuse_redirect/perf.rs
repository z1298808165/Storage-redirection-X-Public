use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Instant;

const DIR_CACHE_SAMPLE_STEP: u64 = 256;

#[derive(Clone, Copy)]
pub(super) enum DirectoryCacheMissReason {
    NotCached,
    TtlExpired,
    SourceChanged,
    SourceMissing,
}

pub(super) struct FusePerfStats {
    pub(super) package_name: String,
    pub(super) calls: AtomicU64,
    pub(super) lookup_calls: AtomicU64,
    pub(super) metadata_calls: AtomicU64,
    pub(super) open_calls: AtomicU64,
    pub(super) read_calls: AtomicU64,
    pub(super) read_bytes: AtomicU64,
    pub(super) read_buffer_hits: AtomicU64,
    pub(super) read_buffer_allocations: AtomicU64,
    pub(super) write_calls: AtomicU64,
    pub(super) mutation_calls: AtomicU64,
    pub(super) sampled_calls: AtomicU64,
    pub(super) sampled_ns: AtomicU64,
    pub(super) slow_samples: AtomicU64,
    pub(super) dir_scans: AtomicU64,
    pub(super) dir_scan_ns: AtomicU64,
    pub(super) dir_lock_wait_ns: AtomicU64,
    pub(super) dir_scan_retries: AtomicU64,
    pub(super) dir_entries: AtomicU64,
    pub(super) dir_cache_decisions: AtomicU64,
    pub(super) dir_cache_hits: AtomicU64,
    pub(super) dir_cache_misses: AtomicU64,
    pub(super) dir_cache_ttl_expired: AtomicU64,
    pub(super) dir_cache_source_changed: AtomicU64,
    pub(super) dir_cache_source_missing: AtomicU64,
    pub(super) dir_cache_evictions: AtomicU64,
    pub(super) dir_cache_peak_entries: AtomicU64,
    pub(super) dir_cache_capacity: AtomicU64,
    pub(super) dir_cache_max_capacity: AtomicU64,
    pub(super) dir_cache_bytes: AtomicU64,
    pub(super) dir_cache_byte_budget: AtomicU64,
    pub(super) dir_cache_oversize: AtomicU64,
}

pub(super) struct FusePerfSample<'a> {
    pub(super) stats: Option<&'a FusePerfStats>,
    pub(super) started: Option<Instant>,
    pub(super) snapshot: bool,
}

impl FusePerfStats {
    pub(super) fn new(package_name: String) -> Self {
        Self {
            package_name,
            calls: AtomicU64::new(0),
            lookup_calls: AtomicU64::new(0),
            metadata_calls: AtomicU64::new(0),
            open_calls: AtomicU64::new(0),
            read_calls: AtomicU64::new(0),
            read_bytes: AtomicU64::new(0),
            read_buffer_hits: AtomicU64::new(0),
            read_buffer_allocations: AtomicU64::new(0),
            write_calls: AtomicU64::new(0),
            mutation_calls: AtomicU64::new(0),
            sampled_calls: AtomicU64::new(0),
            sampled_ns: AtomicU64::new(0),
            slow_samples: AtomicU64::new(0),
            dir_scans: AtomicU64::new(0),
            dir_scan_ns: AtomicU64::new(0),
            dir_lock_wait_ns: AtomicU64::new(0),
            dir_scan_retries: AtomicU64::new(0),
            dir_entries: AtomicU64::new(0),
            dir_cache_decisions: AtomicU64::new(0),
            dir_cache_hits: AtomicU64::new(0),
            dir_cache_misses: AtomicU64::new(0),
            dir_cache_ttl_expired: AtomicU64::new(0),
            dir_cache_source_changed: AtomicU64::new(0),
            dir_cache_source_missing: AtomicU64::new(0),
            dir_cache_evictions: AtomicU64::new(0),
            dir_cache_peak_entries: AtomicU64::new(0),
            dir_cache_capacity: AtomicU64::new(0),
            dir_cache_max_capacity: AtomicU64::new(0),
            dir_cache_bytes: AtomicU64::new(0),
            dir_cache_byte_budget: AtomicU64::new(0),
            dir_cache_oversize: AtomicU64::new(0),
        }
    }

    pub(super) fn record_dir_cache_capacity(&self, capacity: usize, max_capacity: usize) {
        self.dir_cache_capacity
            .store(capacity.min(u64::MAX as usize) as u64, Ordering::Relaxed);
        self.dir_cache_max_capacity.store(
            max_capacity.min(u64::MAX as usize) as u64,
            Ordering::Relaxed,
        );
    }

    pub(super) fn record_dir_cache_budget(&self, bytes: usize, budget: usize) {
        self.dir_cache_bytes
            .store(bytes.min(u64::MAX as usize) as u64, Ordering::Relaxed);
        self.dir_cache_byte_budget
            .store(budget.min(u64::MAX as usize) as u64, Ordering::Relaxed);
    }

    pub(super) fn log_dir_cache_config(&self) {
        log::debug!(
            "fuse_dir_cache_config pkg={} capacity={} max_capacity={} byte_budget={}",
            self.package_name,
            self.dir_cache_capacity.load(Ordering::Relaxed),
            self.dir_cache_max_capacity.load(Ordering::Relaxed),
            self.dir_cache_byte_budget.load(Ordering::Relaxed),
        );
    }

    pub(super) fn record_dir_cache_oversize(&self) {
        if crate::logging::is_debug_logging_enabled() {
            self.dir_cache_oversize.fetch_add(1, Ordering::Relaxed);
        }
    }

    pub(super) fn record_dir_scan(
        &self,
        scan_ns: u64,
        lock_wait_ns: u64,
        retries: u64,
        entries: usize,
    ) {
        if !crate::logging::is_debug_logging_enabled() {
            return;
        }
        self.dir_scans.fetch_add(1, Ordering::Relaxed);
        self.dir_scan_ns.fetch_add(scan_ns, Ordering::Relaxed);
        self.dir_lock_wait_ns
            .fetch_add(lock_wait_ns, Ordering::Relaxed);
        self.dir_scan_retries.fetch_add(retries, Ordering::Relaxed);
        self.dir_entries
            .fetch_add(entries.min(u64::MAX as usize) as u64, Ordering::Relaxed);
    }

    pub(super) fn record_read_buffer(&self, bytes: usize, reused: bool) {
        if !crate::logging::is_debug_logging_enabled() {
            return;
        }
        self.read_bytes
            .fetch_add(bytes.min(u64::MAX as usize) as u64, Ordering::Relaxed);
        let counter = if reused {
            &self.read_buffer_hits
        } else {
            &self.read_buffer_allocations
        };
        counter.fetch_add(1, Ordering::Relaxed);
    }

    pub(super) fn record_dir_cache_hit(&self) {
        self.record_dir_cache_decision(true, None);
    }

    pub(super) fn record_dir_cache_miss(&self, reason: DirectoryCacheMissReason) {
        self.record_dir_cache_decision(false, Some(reason));
    }

    pub(super) fn record_dir_cache_eviction(&self) {
        if crate::logging::is_debug_logging_enabled() {
            self.dir_cache_evictions.fetch_add(1, Ordering::Relaxed);
        }
    }

    pub(super) fn record_dir_cache_peak_entries(&self, entries: usize) {
        if !crate::logging::is_debug_logging_enabled() {
            return;
        }
        let entries = entries.min(u64::MAX as usize) as u64;
        let mut current = self.dir_cache_peak_entries.load(Ordering::Relaxed);
        while entries > current {
            match self.dir_cache_peak_entries.compare_exchange_weak(
                current,
                entries,
                Ordering::Relaxed,
                Ordering::Relaxed,
            ) {
                Ok(_) => break,
                Err(updated) => current = updated,
            }
        }
    }

    fn record_dir_cache_decision(&self, hit: bool, reason: Option<DirectoryCacheMissReason>) {
        if !crate::logging::is_debug_logging_enabled() {
            return;
        }

        if hit {
            self.dir_cache_hits.fetch_add(1, Ordering::Relaxed);
        } else {
            self.dir_cache_misses.fetch_add(1, Ordering::Relaxed);
            if let Some(reason) = reason {
                let counter = match reason {
                    DirectoryCacheMissReason::NotCached => None,
                    DirectoryCacheMissReason::TtlExpired => Some(&self.dir_cache_ttl_expired),
                    DirectoryCacheMissReason::SourceChanged => Some(&self.dir_cache_source_changed),
                    DirectoryCacheMissReason::SourceMissing => Some(&self.dir_cache_source_missing),
                };
                if let Some(counter) = counter {
                    counter.fetch_add(1, Ordering::Relaxed);
                }
            }
        }

        let decisions = self.dir_cache_decisions.fetch_add(1, Ordering::Relaxed) + 1;
        if decisions == 1 || decisions.is_multiple_of(DIR_CACHE_SAMPLE_STEP) {
            let hits = self.dir_cache_hits.load(Ordering::Relaxed);
            let misses = self.dir_cache_misses.load(Ordering::Relaxed);
            log::debug!(
                "fuse_dir_cache_sample pkg={} decisions={} hits={} misses={} hit_ratio_pct={} ttl_expired={} source_changed={} source_missing={} evictions={} oversize={} peak_entries={} capacity={} max_capacity={} bytes={} byte_budget={}",
                self.package_name,
                decisions,
                hits,
                misses,
                hits.saturating_mul(100) / decisions.max(1),
                self.dir_cache_ttl_expired.load(Ordering::Relaxed),
                self.dir_cache_source_changed.load(Ordering::Relaxed),
                self.dir_cache_source_missing.load(Ordering::Relaxed),
                self.dir_cache_evictions.load(Ordering::Relaxed),
                self.dir_cache_oversize.load(Ordering::Relaxed),
                self.dir_cache_peak_entries.load(Ordering::Relaxed),
                self.dir_cache_capacity.load(Ordering::Relaxed),
                self.dir_cache_max_capacity.load(Ordering::Relaxed),
                self.dir_cache_bytes.load(Ordering::Relaxed),
                self.dir_cache_byte_budget.load(Ordering::Relaxed),
            );
        }
    }

    pub(super) fn observe<'a>(&'a self, counter: &AtomicU64) -> FusePerfSample<'a> {
        if !crate::logging::is_debug_logging_enabled() {
            return FusePerfSample {
                stats: None,
                started: None,
                snapshot: false,
            };
        }
        counter.fetch_add(1, Ordering::Relaxed);
        let calls = self.calls.fetch_add(1, Ordering::Relaxed) + 1;
        FusePerfSample {
            stats: Some(self),
            started: calls.is_multiple_of(256).then(Instant::now),
            snapshot: calls.is_multiple_of(4096),
        }
    }

    pub(super) fn log_snapshot(&self) {
        let sampled = self.sampled_calls.load(Ordering::Relaxed);
        let sampled_ns = self.sampled_ns.load(Ordering::Relaxed);
        let dir_scans = self.dir_scans.load(Ordering::Relaxed);
        log::debug!(
            "perf_snapshot component=fuse pkg={} calls={} lookup={} metadata={} open={} read={} read_bytes={} read_buffer_hits={} read_buffer_allocations={} write={} mutation={} samples={} avg_sample_us={} slow_samples={} dir_scans={} dir_cache_decisions={} dir_cache_hits={} dir_cache_misses={} dir_cache_hit_ratio_pct={} dir_cache_ttl_expired={} dir_cache_source_changed={} dir_cache_source_missing={} dir_cache_evictions={} dir_cache_oversize={} dir_cache_peak_entries={} dir_cache_capacity={} dir_cache_max_capacity={} dir_cache_bytes={} dir_cache_byte_budget={} avg_dir_scan_us={} avg_dir_lock_wait_us={} dir_scan_retries={} avg_dir_entries={}",
            self.package_name,
            self.calls.load(Ordering::Relaxed),
            self.lookup_calls.load(Ordering::Relaxed),
            self.metadata_calls.load(Ordering::Relaxed),
            self.open_calls.load(Ordering::Relaxed),
            self.read_calls.load(Ordering::Relaxed),
            self.read_bytes.load(Ordering::Relaxed),
            self.read_buffer_hits.load(Ordering::Relaxed),
            self.read_buffer_allocations.load(Ordering::Relaxed),
            self.write_calls.load(Ordering::Relaxed),
            self.mutation_calls.load(Ordering::Relaxed),
            sampled,
            sampled_ns.checked_div(sampled.max(1)).unwrap_or(0) / 1000,
            self.slow_samples.load(Ordering::Relaxed),
            dir_scans,
            self.dir_cache_decisions.load(Ordering::Relaxed),
            self.dir_cache_hits.load(Ordering::Relaxed),
            self.dir_cache_misses.load(Ordering::Relaxed),
            self.dir_cache_hits
                .load(Ordering::Relaxed)
                .saturating_mul(100)
                / self.dir_cache_decisions.load(Ordering::Relaxed).max(1),
            self.dir_cache_ttl_expired.load(Ordering::Relaxed),
            self.dir_cache_source_changed.load(Ordering::Relaxed),
            self.dir_cache_source_missing.load(Ordering::Relaxed),
            self.dir_cache_evictions.load(Ordering::Relaxed),
            self.dir_cache_oversize.load(Ordering::Relaxed),
            self.dir_cache_peak_entries.load(Ordering::Relaxed),
            self.dir_cache_capacity.load(Ordering::Relaxed),
            self.dir_cache_max_capacity.load(Ordering::Relaxed),
            self.dir_cache_bytes.load(Ordering::Relaxed),
            self.dir_cache_byte_budget.load(Ordering::Relaxed),
            self.dir_scan_ns.load(Ordering::Relaxed) / dir_scans.max(1) / 1000,
            self.dir_lock_wait_ns.load(Ordering::Relaxed) / dir_scans.max(1) / 1000,
            self.dir_scan_retries.load(Ordering::Relaxed),
            self.dir_entries.load(Ordering::Relaxed) / dir_scans.max(1),
        );
    }
}

impl Drop for FusePerfSample<'_> {
    fn drop(&mut self) {
        let Some(stats) = self.stats else {
            return;
        };
        if let Some(started) = self.started {
            let elapsed_ns = started.elapsed().as_nanos().min(u128::from(u64::MAX)) as u64;
            stats.sampled_calls.fetch_add(1, Ordering::Relaxed);
            stats.sampled_ns.fetch_add(elapsed_ns, Ordering::Relaxed);
            if elapsed_ns >= 5_000_000 {
                stats.slow_samples.fetch_add(1, Ordering::Relaxed);
            }
        }
        if self.snapshot {
            stats.log_snapshot();
        }
    }
}
