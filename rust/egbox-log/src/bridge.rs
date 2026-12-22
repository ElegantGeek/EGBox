//! Process-local EGLC core state and business operations behind the JNI shell.
//!
//! The JNI layer in `lib.rs` only converts strings and dispatches here; every
//! failure is recorded in `LAST_ERROR` and surfaced as a plain `Result` /
//! error JSON so nothing panics across the FFI boundary.
//!
//! The reusable operations take a [`&Core`](eglc::Core) so host-side tests can
//! exercise them against a temporary directory without touching the process
//! static.

use std::sync::Mutex;

use eglc::{Config, Core, Health, Query, Stats};
use serde_json::{json, Value};

use crate::parse::{normalize_fields, parse_level, parse_phase, parse_query_json};

/// Contract §2: stable app identity when the caller passes an empty value.
pub const DEFAULT_APP_ID: &str = "egbox";
/// Contract §2: app version embedded in the support environment report.
pub const DEFAULT_APP_VERSION: &str = "1.0.0-egbox";
/// Contract §2: retained segment count.
const MAX_FILES: usize = 8;
/// Contract §2: 64 MiB total byte budget.
const MAX_TOTAL_BYTES: u64 = 64 * 1024 * 1024;
/// Contract §2: UTC+8 offset hint for export file naming.
const TZ_OFFSET_MIN: i32 = 480;

static CORE: Mutex<Option<Core>> = Mutex::new(None);
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

/// Replace the recorded last error (mutex poison falls back to the inner guard).
pub fn set_last_error(msg: impl Into<String>) {
    *LAST_ERROR.lock().unwrap_or_else(|e| e.into_inner()) = msg.into();
}

/// Read the most recent error text; empty when no error has been recorded.
pub fn last_error() -> String {
    LAST_ERROR
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone()
}

fn core_guard() -> std::sync::MutexGuard<'static, Option<Core>> {
    CORE.lock().unwrap_or_else(|e| e.into_inner())
}

/// Clone the process-wide core, or an error if `nOpen` has not run yet.
pub(crate) fn require_core() -> Result<Core, String> {
    match &*core_guard() {
        Some(c) => Ok(c.clone()),
        None => Err("EGLC core is not opened: call nOpen first".to_string()),
    }
}

/// Build the contract configuration and open a core. Installs the EGLC panic
/// hook. Does not touch the process static.
pub fn build_core(app_id: &str, dir: &str, version: &str) -> Result<Core, String> {
    if dir.trim().is_empty() {
        return Err("log dir is empty".to_string());
    }
    let cfg = Config {
        dir: std::path::PathBuf::from(dir),
        app_id: if app_id.trim().is_empty() {
            DEFAULT_APP_ID.to_string()
        } else {
            app_id.to_string()
        },
        app_version: if version.trim().is_empty() {
            DEFAULT_APP_VERSION.to_string()
        } else {
            version.to_string()
        },
        max_files: MAX_FILES,
        max_total_bytes: MAX_TOTAL_BYTES,
        queue_capacity: 0, // synchronous writes: audit records are never dropped.
        console: false,
        tz_offset_min: TZ_OFFSET_MIN,
        ..Config::default()
    };
    let core = Core::open(cfg).map_err(|e| format!("Core::open failed: {e}"))?;
    core.install_panic_hook();
    Ok(core)
}

/// Open the process-wide core once. Idempotent: a repeat open reports success
/// without replacing the already-running core and its on-disk segments.
pub fn open(app_id: &str, dir: &str, version: &str) -> Result<(), String> {
    let mut guard = core_guard();
    if guard.is_some() {
        return Ok(());
    }
    let core = build_core(app_id, dir, version)?;
    *guard = Some(core);
    Ok(())
}

/// Write an audit event through the given core.
pub fn event_with(core: &Core, action: &str, phase: &str, message: &str, fields: &str) -> Result<(), String> {
    let fields = normalize_fields(fields);
    core.event(action, parse_phase(phase), message, &fields)
        .map_err(|e| format!("event write failed: {e}"))
}

/// Write a diagnostic record through the given core.
pub fn diag_with(core: &Core, target: &str, level: &str, message: &str, fields: &str) -> Result<(), String> {
    let fields = normalize_fields(fields);
    core.diag(parse_level(level), target, message, &fields)
        .map_err(|e| format!("diag write failed: {e}"))
}

/// Static wrapper around [`event_with`].
pub fn event(action: &str, phase: &str, message: &str, fields: &str) -> Result<(), String> {
    let core = require_core()?;
    event_with(&core, action, phase, message, fields)
}

/// Static wrapper around [`diag_with`].
pub fn diag(target: &str, level: &str, message: &str, fields: &str) -> Result<(), String> {
    let core = require_core()?;
    diag_with(&core, target, level, message, fields)
}

/// Run a paged query and return the EGLC `Page::to_json()` payload.
pub fn query_core(core: &Core, query_json: &str) -> Result<String, String> {
    let q = parse_query_json(query_json)?;
    let page = core.query(&q).map_err(|e| format!("query failed: {e}"))?;
    Ok(page.to_json())
}

/// Static wrapper around [`query_core`].
pub fn query(query_json: &str) -> Result<String, String> {
    let core = require_core()?;
    query_core(&core, query_json)
}

/// Serialize [`Stats`] as a JSON object (shared with triage).
pub fn stats_value(s: &Stats) -> Value {
    json!({
        "records": s.records,
        "bytes": s.bytes,
        "segments": s.segments,
        "dropped": s.dropped,
        "oldest_ns": s.oldest_ns,
        "newest_ns": s.newest_ns,
    })
}

/// Serialize [`Health`] as a JSON object (shared with triage).
pub fn health_value(h: &Health) -> Value {
    json!({
        "queued": h.queued,
        "dropped": h.dropped,
        "failed_writes": h.failed_writes,
        "last_failure": h.last_failure,
        "last_failure_ns": h.last_failure_ns,
    })
}

/// `nStats` payload: `{"stats": <Stats JSON>, "health": <Health JSON>}`.
pub fn stats_core(core: &Core) -> Result<String, String> {
    let stats = core.stats().map_err(|e| format!("stats failed: {e}"))?;
    let health = core.health();
    Ok(json!({
        "stats": stats_value(&stats),
        "health": health_value(&health),
    })
    .to_string())
}

/// Static wrapper around [`stats_core`].
pub fn stats_json() -> Result<String, String> {
    let core = require_core()?;
    stats_core(&core)
}

/// Export every record (chronological, oldest-first) to a JSONL file.
///
/// `out_dir` empty: EGLC default `<dir>/exports/<host>-<stamp>.jsonl`.
/// Non-empty: `<out_dir>/<host>-<stamp>.jsonl`; same-second collisions are
/// de-duplicated by EGLC (`-2`, `-3`, …) so an existing file is never overwritten.
/// Returns the report JSON string directly (failure is `{"ok":false,...}`).
pub fn export_core(core: &Core, host: &str, out_dir: &str) -> String {
    match export_inner(core, host, out_dir) {
        Ok((path, count)) => json!({"ok": true, "path": path, "count": count}).to_string(),
        Err(e) => {
            set_last_error(&e);
            json!({"ok": false, "error": e}).to_string()
        }
    }
}

fn export_inner(core: &Core, host: &str, out_dir: &str) -> Result<(String, u64), String> {
    let host = if host.trim().is_empty() { DEFAULT_APP_ID } else { host };
    // Full export: default query, chronological order.
    let q = Query::default();
    let (path, count) = if out_dir.trim().is_empty() {
        core.export_default(&q, host)
    } else {
        std::fs::create_dir_all(out_dir)
            .map_err(|e| format!("create export dir {out_dir}: {e}"))?;
        core.export_named(&q, std::path::Path::new(out_dir), host)
    }
    .map_err(|e| format!("export failed: {e}"))?;
    Ok((path.display().to_string(), count))
}

/// Static wrapper around [`export_core`].
pub fn export(host: &str, out_dir: &str) -> String {
    match require_core() {
        Ok(core) => export_core(&core, host, out_dir),
        Err(e) => {
            set_last_error(&e);
            json!({"ok": false, "error": e}).to_string()
        }
    }
}

/// Delete segments older than `before_ns`; 0 clears everything. Returns removed
/// segment count.
pub fn clear_core(core: &Core, before_ns: u64) -> Result<u64, String> {
    core.clear(before_ns).map_err(|e| format!("clear failed: {e}"))
}

/// Static wrapper around [`clear_core`].
pub fn clear(before_ns: u64) -> Result<u64, String> {
    let core = require_core()?;
    clear_core(&core, before_ns)
}

/// Bridge version string: host crate version plus the bundled EGLC SDK version.
pub fn version() -> String {
    format!("egbox-log/{} eglc/{}", env!("CARGO_PKG_VERSION"), "0.16.0")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp_dir(name: &str) -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!("egbox-bridge-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&p);
        p
    }

    fn open_test(name: &str) -> Core {
        let dir = tmp_dir(name);
        build_core("egbox", dir.to_str().unwrap(), "1.0.0-egbox").unwrap()
    }

    #[test]
    fn write_query_stats_export_clear_roundtrip() {
        let core = open_test("roundtrip");

        event_with(&core, "app.start", "start", "cold start", "{\"v\":\"1\"}").unwrap();
        event_with(&core, "app.stop", "end", "shutdown", "{}").unwrap();
        diag_with(&core, "egbox", "warn", "a warning", "{}").unwrap();
        diag_with(&core, "egbox", "error", "a failure", "{}").unwrap();

        let page_json = query_core(&core, "{\"limit\":100,\"order\":\"oldest\"}").unwrap();
        let page: Value = serde_json::from_str(&page_json).unwrap();
        assert_eq!(page["count"], 4);

        let stats: Value = serde_json::from_str(&stats_core(&core).unwrap()).unwrap();
        assert_eq!(stats["stats"]["records"], 4);
        assert!(stats["stats"]["bytes"].as_u64().unwrap() > 0);
        assert_eq!(stats["health"]["last_failure"], "none");

        // Export to an explicit directory.
        let out = tmp_dir("roundtrip-out");
        let report: Value =
            serde_json::from_str(&export_core(&core, "egbox", out.to_str().unwrap())).unwrap();
        assert_eq!(report["ok"], true);
        assert_eq!(report["count"], 4);
        let path = report["path"].as_str().unwrap().to_string();
        assert!(path.ends_with(".jsonl"));
        let lines = std::fs::read_to_string(&path).unwrap();
        assert_eq!(lines.lines().count(), 4);

        // Default export goes under <dir>/exports.
        let report2: Value = serde_json::from_str(&export_core(&core, "egbox", "")).unwrap();
        assert_eq!(report2["ok"], true);
        assert_eq!(report2["count"], 4);

        let removed = clear_core(&core, 0).unwrap();
        assert!(removed >= 1);
        let after: Value = serde_json::from_str(&query_core(&core, "").unwrap()).unwrap();
        assert_eq!(after["count"], 0);
    }

    #[test]
    fn export_failure_is_json_not_panic() {
        let core = open_test("export-fail");
        event_with(&core, "app.start", "none", "x", "{}").unwrap();
        // A regular file where a directory is expected -> export dir creation fails.
        let blocker = tmp_dir("export-fail-blocker");
        std::fs::write(&blocker, b"x").unwrap();
        let report: Value =
            serde_json::from_str(&export_core(&core, "egbox", blocker.to_str().unwrap())).unwrap();
        assert_eq!(report["ok"], false);
        assert!(report["error"].as_str().unwrap().contains("create export dir"));
        assert!(!last_error().is_empty());
    }

    #[test]
    fn open_rejects_empty_dir() {
        assert!(build_core("egbox", "", "1.0.0-egbox").is_err());
    }
}
