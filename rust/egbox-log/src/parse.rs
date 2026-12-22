//! Pure parsing helpers: query JSON, levels, phases and fields normalization.
//!
//! These functions have no JNI dependency so they can be exercised directly
//! from host-side `cargo test`.

use eglc::{Kind, Level, Order, Phase, Query};
use serde_json::Value;

/// Contract hard cap on one page (mirrors EGLC `MAX_PAGE_LIMIT`).
pub const MAX_LIMIT: usize = 10_000;
/// Contract default page size.
pub const DEFAULT_LIMIT: usize = 200;

/// Map a caller-supplied level string to [`Level`]. Unknown values fall back to
/// [`Level::Info`] per CONTRACT §2.
pub fn parse_level(s: &str) -> Level {
    Level::parse(s).unwrap_or(Level::Info)
}

/// Map a caller-supplied phase string to [`Phase`]. Unknown values fall back to
/// [`Phase::None`] per CONTRACT §2.
pub fn parse_phase(s: &str) -> Phase {
    Phase::parse(s).unwrap_or(Phase::None)
}

/// Normalize caller-supplied `fields` JSON.
///
/// Empty / non-object / invalid JSON becomes `"{}"`. A valid JSON object is
/// kept verbatim (EGLC stores it as-is and wraps invalid objects itself).
pub fn normalize_fields(raw: &str) -> String {
    let raw = raw.trim();
    if raw.is_empty() {
        return "{}".to_string();
    }
    match serde_json::from_str::<Value>(raw) {
        Ok(Value::Object(_)) => raw.to_string(),
        _ => "{}".to_string(),
    }
}

fn parse_kind(s: &str) -> Option<Result<Kind, String>> {
    match s.to_ascii_lowercase().as_str() {
        "event" => Some(Ok(Kind::Event)),
        "diag" => Some(Ok(Kind::Diag)),
        "" => None,
        other => Some(Err(format!("unknown kind: {other}"))),
    }
}

/// Parse the contract's `queryJson` (all keys optional) into an EGLC [`Query`].
///
/// An empty string means the default query. Invalid JSON or a wrong-typed
/// value returns an error with a stable, non-sensitive description.
pub fn parse_query_json(query_json: &str) -> Result<Query, String> {
    let trimmed = query_json.trim();
    if trimmed.is_empty() {
        return Ok(Query::default());
    }
    let value: Value =
        serde_json::from_str(trimmed).map_err(|e| format!("invalid queryJson: {e}"))?;
    let obj = value
        .as_object()
        .ok_or_else(|| "queryJson must be a JSON object".to_string())?;

    let kind = match obj.get("kind").and_then(Value::as_str) {
        Some(s) => match parse_kind(s) {
            Some(Ok(k)) => Some(k),
            Some(Err(e)) => return Err(e),
            None => None,
        },
        None => None,
    };

    let min_level = obj
        .get("min_level")
        .and_then(Value::as_str)
        .and_then(Level::parse);
    let max_level = obj
        .get("max_level")
        .and_then(Value::as_str)
        .and_then(Level::parse);

    let from_ns = obj.get("from_ns").and_then(Value::as_u64).unwrap_or(0);
    let to_ns = obj.get("to_ns").and_then(Value::as_u64).unwrap_or(0);
    let action_prefix = obj
        .get("action_prefix")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    let keyword = obj
        .get("keyword")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    let session = obj.get("session").and_then(Value::as_str).map(str::to_string);
    let cursor = obj.get("cursor").and_then(Value::as_str).map(str::to_string);

    let limit = obj
        .get("limit")
        .and_then(Value::as_u64)
        .map(|n| n as usize)
        .unwrap_or(DEFAULT_LIMIT);
    let limit = limit.clamp(1, MAX_LIMIT);

    let order = match obj
        .get("order")
        .and_then(Value::as_str)
        .unwrap_or("oldest")
        .to_ascii_lowercase()
        .as_str()
    {
        "newest" | "new" | "desc" | "descending" => Order::NewestFirst,
        _ => Order::OldestFirst,
    };

    Ok(Query {
        kind,
        min_level,
        max_level,
        from_ns,
        to_ns,
        action_prefix,
        keyword,
        session,
        cursor,
        limit,
        order,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_query_is_default() {
        let q = parse_query_json("").unwrap();
        assert_eq!(q.limit, DEFAULT_LIMIT);
        assert!(q.kind.is_none());
        assert!(q.action_prefix.is_empty());
        assert_eq!(q.order, Order::OldestFirst);
    }

    #[test]
    fn parses_all_keys_case_insensitively() {
        let json = r#"{
            "kind": "Event",
            "min_level": "WARN",
            "max_level": "Fatal",
            "from_ns": 1000,
            "to_ns": 2000,
            "action_prefix": "app.",
            "keyword": "boot",
            "session": "s-1",
            "cursor": "rev:1#12",
            "limit": 500,
            "order": "Newest"
        }"#;
        let q = parse_query_json(json).unwrap();
        assert_eq!(q.kind, Some(Kind::Event));
        assert_eq!(q.min_level, Some(Level::Warn));
        assert_eq!(q.max_level, Some(Level::Fatal));
        assert_eq!(q.from_ns, 1000);
        assert_eq!(q.to_ns, 2000);
        assert_eq!(q.action_prefix, "app.");
        assert_eq!(q.keyword, "boot");
        assert_eq!(q.session.as_deref(), Some("s-1"));
        assert_eq!(q.cursor.as_deref(), Some("rev:1#12"));
        assert_eq!(q.limit, 500);
        assert_eq!(q.order, Order::NewestFirst);
    }

    #[test]
    fn limit_is_clamped() {
        let q = parse_query_json(r#"{"limit": 99999999}"#).unwrap();
        assert_eq!(q.limit, MAX_LIMIT);
        let q = parse_query_json(r#"{"limit": 0}"#).unwrap();
        assert_eq!(q.limit, 1);
    }

    #[test]
    fn invalid_json_is_error() {
        assert!(parse_query_json("{oops").is_err());
        assert!(parse_query_json("[1,2]").is_err());
        assert!(parse_query_json(r#"{"kind": "trace"}"#).is_err());
    }

    #[test]
    fn level_and_phase_fallbacks() {
        assert_eq!(parse_level("verbose"), Level::Info);
        assert_eq!(parse_level("debug"), Level::Debug);
        assert_eq!(parse_phase("xyz"), Phase::None);
        assert_eq!(parse_phase("START"), Phase::Start);
        assert_eq!(parse_phase("fail"), Phase::Fail);
    }

    #[test]
    fn fields_normalization() {
        assert_eq!(normalize_fields(""), "{}");
        assert_eq!(normalize_fields("   "), "{}");
        assert_eq!(normalize_fields("{oops"), "{}");
        assert_eq!(normalize_fields("[1,2]"), "{}");
        assert_eq!(normalize_fields(r#"{"a":1}"#), r#"{"a":1}"#);
    }
}
