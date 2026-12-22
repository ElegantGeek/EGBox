//! On-site triage snapshot assembled from EGLC stats / health / queries.
//!
//! All numbers come from real EGLC reads; nothing is fabricated. Records are
//! serialized through [`Record::to_json_line`](eglc::Record::to_json_line) so
//! they are byte-isomorphic to the items in a `Page::to_json()` payload.

use std::collections::BTreeMap;

use eglc::{Core, Kind, Level, Order, Query, Record};
use serde_json::{json, Value};

use crate::bridge::{health_value, require_core};

/// Max records kept per fatal / error bucket.
const TOP_LEVEL: usize = 10;
/// Max recent sessions reported.
const TOP_SESSIONS: usize = 10;
/// Scan window for session aggregation.
const SCAN_LIMIT: usize = 10_000;

struct SessionAgg {
    count: u64,
    errors: u64,
    last_ns: u64,
}

/// Serialize one record into a JSON value, matching `Page::to_json()` items.
fn record_value(r: &Record) -> Value {
    serde_json::from_str::<Value>(&r.to_json_line()).unwrap_or(Value::Null)
}

fn collect(core: &Core, q: Query) -> Result<Vec<Value>, String> {
    let page = core.query(&q).map_err(|e| format!("triage query failed: {e}"))?;
    Ok(page.items.iter().map(record_value).collect())
}

/// Build the triage snapshot JSON for the process-wide core.
pub fn triage() -> Result<String, String> {
    let core = require_core()?;
    triage_core(&core)
}

/// Build the triage snapshot JSON for an explicit core (used by host tests).
pub fn triage_core(core: &Core) -> Result<String, String> {
    let stats = core.stats().map_err(|e| format!("triage stats failed: {e}"))?;
    let health = core.health();

    let fatal = collect(
        core,
        Query {
            min_level: Some(Level::Fatal),
            order: Order::NewestFirst,
            limit: TOP_LEVEL,
            ..Query::default()
        },
    )?;
    let errors = collect(
        core,
        Query {
            min_level: Some(Level::Error),
            max_level: Some(Level::Error),
            order: Order::NewestFirst,
            limit: TOP_LEVEL,
            ..Query::default()
        },
    )?;

    // Session aggregation over the most recent scan window.
    let scan = core
        .query(&Query {
            order: Order::NewestFirst,
            limit: SCAN_LIMIT,
            ..Query::default()
        })
        .map_err(|e| format!("triage session scan failed: {e}"))?;
    let mut sessions: BTreeMap<String, SessionAgg> = BTreeMap::new();
    for r in &scan.items {
        if r.session.is_empty() {
            continue;
        }
        let agg = sessions.entry(r.session.clone()).or_insert(SessionAgg {
            count: 0,
            errors: 0,
            last_ns: 0,
        });
        agg.count += 1;
        if r.level >= Level::Error {
            agg.errors += 1;
        }
        agg.last_ns = agg.last_ns.max(r.ts_ns);
    }
    let mut recent_sessions: Vec<Value> = sessions
        .into_iter()
        .map(|(session, a)| {
            json!({
                "session": session,
                "count": a.count,
                "errors": a.errors,
                "last_ns": a.last_ns,
            })
        })
        .collect();
    recent_sessions.sort_by(|a, b| {
        b["last_ns"]
            .as_u64()
            .unwrap_or(0)
            .cmp(&a["last_ns"].as_u64().unwrap_or(0))
    });
    recent_sessions.truncate(TOP_SESSIONS);

    // Most recent event action (diagnostics are excluded).
    let last_event = core
        .query(&Query {
            kind: Some(Kind::Event),
            order: Order::NewestFirst,
            limit: 1,
            ..Query::default()
        })
        .map_err(|e| format!("triage last-event query failed: {e}"))?;
    let last_event_action = last_event
        .items
        .first()
        .map(|r| r.action.clone())
        .unwrap_or_default();

    let value = json!({
        "generated_at_ns": eglc::now_ns(),
        "coverage": {
            "from_ns": stats.oldest_ns,
            "to_ns": stats.newest_ns,
            "records": stats.records,
            "segments": stats.segments,
            "bytes": stats.bytes,
        },
        "fatal": fatal,
        "errors": errors,
        "recent_sessions": recent_sessions,
        "health": health_value(&health),
        "last_event_action": last_event_action,
    });
    Ok(value.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bridge::build_core;

    fn tmp_dir(name: &str) -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!("egbox-triage-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&p);
        p
    }

    #[test]
    fn triage_reports_real_buckets_and_coverage() {
        let dir = tmp_dir("basic");
        let core = build_core("egbox", dir.to_str().unwrap(), "1.0.0-egbox").unwrap();

        let session = core.start_session("checkout");
        crate::bridge::event_with(&core, "app.start", "start", "boot", "{}").unwrap();
        crate::bridge::diag_with(&core, "egbox", "error", "boom", "{}").unwrap();
        crate::bridge::diag_with(&core, "egbox", "fatal", "crash", "{}").unwrap();
        session.finish().unwrap();

        let json = triage_core(&core).unwrap();
        let v: Value = serde_json::from_str(&json).unwrap();

        // session.start + app.start + diag error + diag fatal + session.end = 5.
        assert!(v["generated_at_ns"].as_u64().unwrap() > 0);
        assert_eq!(v["coverage"]["records"], 5);
        assert!(v["coverage"]["bytes"].as_u64().unwrap() > 0);
        assert_eq!(v["fatal"].as_array().unwrap().len(), 1);
        assert_eq!(v["errors"].as_array().unwrap().len(), 1);
        // Newest event record is the session.end written by finish().
        assert_eq!(v["last_event_action"], "session.end");

        let sessions = v["recent_sessions"].as_array().unwrap();
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0]["count"].as_u64().unwrap(), 5);
        assert_eq!(sessions[0]["errors"].as_u64().unwrap(), 2);
        assert!(sessions[0]["last_ns"].as_u64().unwrap() > 0);

        // Record objects match the page item shape.
        let fatal_item = &v["fatal"][0];
        assert!(fatal_item.get("action").is_some());
        assert!(fatal_item.get("level").is_some());
        assert!(fatal_item.get("ts_ns").is_some());
    }

    #[test]
    fn triage_empty_log_is_valid_json() {
        let dir = tmp_dir("empty");
        let core = build_core("egbox", dir.to_str().unwrap(), "1.0.0-egbox").unwrap();
        let v: Value = serde_json::from_str(&triage_core(&core).unwrap()).unwrap();
        assert_eq!(v["coverage"]["records"], 0);
        assert!(v["fatal"].as_array().unwrap().is_empty());
        assert!(v["errors"].as_array().unwrap().is_empty());
        assert!(v["recent_sessions"].as_array().unwrap().is_empty());
        assert_eq!(v["last_event_action"], "");
    }
}
