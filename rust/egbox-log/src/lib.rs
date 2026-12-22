//! # egbox-log — EGLC log bridge (JNI cdylib)
//!
//! Bridges the Kotlin singleton `dev.eg.box.core.EgLogNative` to the embedded
//! EGLC 0.16 log core. This crate is the only place that touches JNI; all
//! real logic lives in [`bridge`] / [`parse`] / [`triage`] so it can be tested
//! on the host without a JVM.
//!
//! ## JNI contract (CONTRACT §2)
//!
//! The Kotlin side declares an `object EgLogNative`; its external methods carry
//! the singleton `jobject` as the second JNI argument (a receiver, **not** a
//! `jclass`). Every string argument is a `java.lang.String`; `null` arrives as
//! a null JNI reference and is treated as an empty string.
//!
//! Error policy: business failures are recorded in the bridge `last_error`
//! and reported as a non-zero int or an `{"ok":false,...}` / error JSON string.
//! No panic is allowed to unwind across the FFI boundary — `with_env` already
//! wraps the closure in `catch_unwind`, and the fallback policy returns a
//! zero / null default after logging.

mod bridge;
mod parse;
mod triage;

use jni::errors::{Error, LogErrorAndDefault};
use jni::objects::{JObject, JString};
use jni::sys::{jint, jlong, jstring};
use jni::{Env, EnvUnowned};

/// Read a JNI string as Rust `String`; null becomes empty.
fn jstr(_env: &mut Env, s: JString) -> String {
    if s.is_null() {
        String::new()
    } else {
        s.to_string()
    }
}

/// Build a JNI string from Rust text; failure returns a null reference.
fn new_jstring(env: &mut Env, value: String) -> jstring {
    match env.new_string(value) {
        Ok(j) => j.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// `nOpen(appId, dir, version) -> Int` (0 = ok, -1 = failure).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nOpen(
    mut env: EnvUnowned,
    _obj: JObject,
    app_id: JString,
    dir: JString,
    version: JString,
) -> jint {
    let outcome = env.with_env(|env| -> Result<jint, Error> {
        let app_id = jstr(env, app_id);
        let dir = jstr(env, dir);
        let version = jstr(env, version);
        match bridge::open(&app_id, &dir, &version) {
            Ok(()) => Ok(0),
            Err(e) => {
                bridge::set_last_error(e);
                Ok(-1)
            }
        }
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nEvent(action, phase, message, fieldsJson) -> Int`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nEvent(
    mut env: EnvUnowned,
    _obj: JObject,
    action: JString,
    phase: JString,
    message: JString,
    fields_json: JString,
) -> jint {
    let outcome = env.with_env(|env| -> Result<jint, Error> {
        let action = jstr(env, action);
        let phase = jstr(env, phase);
        let message = jstr(env, message);
        let fields = jstr(env, fields_json);
        match bridge::event(&action, &phase, &message, &fields) {
            Ok(()) => Ok(0),
            Err(e) => {
                bridge::set_last_error(e);
                Ok(-1)
            }
        }
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nDiag(target, level, message, fieldsJson) -> Int`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nDiag(
    mut env: EnvUnowned,
    _obj: JObject,
    target: JString,
    level: JString,
    message: JString,
    fields_json: JString,
) -> jint {
    let outcome = env.with_env(|env| -> Result<jint, Error> {
        let target = jstr(env, target);
        let level = jstr(env, level);
        let message = jstr(env, message);
        let fields = jstr(env, fields_json);
        match bridge::diag(&target, &level, &message, &fields) {
            Ok(()) => Ok(0),
            Err(e) => {
                bridge::set_last_error(e);
                Ok(-1)
            }
        }
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nQuery(queryJson) -> String` (EGLC `Page::to_json()`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nQuery(
    mut env: EnvUnowned,
    _obj: JObject,
    query_json: JString,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        let query_json = jstr(env, query_json);
        let json = match bridge::query(&query_json) {
            Ok(json) => json,
            Err(e) => {
                bridge::set_last_error(&e);
                format!(r#"{{"items":[],"has_more":false,"next_cursor":null,"count":0,"error":{}}}"#,
                    serde_json::to_string(&e).unwrap_or_else(|_| "\"\"".into()))
            }
        };
        Ok(new_jstring(env, json))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nStats() -> String` (`{"stats":...,"health":...}`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nStats(
    mut env: EnvUnowned,
    _obj: JObject,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        let json = match bridge::stats_json() {
            Ok(json) => json,
            Err(e) => {
                bridge::set_last_error(&e);
                format!(r#"{{"stats":null,"health":null,"error":{}}}"#,
                    serde_json::to_string(&e).unwrap_or_else(|_| "\"\"".into()))
            }
        };
        Ok(new_jstring(env, json))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nExport(host, outDir) -> String` (`{"ok":true,"path":...,"count":N}`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nExport(
    mut env: EnvUnowned,
    _obj: JObject,
    host: JString,
    out_dir: JString,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        let host = jstr(env, host);
        let out_dir = jstr(env, out_dir);
        let json = bridge::export(&host, &out_dir);
        Ok(new_jstring(env, json))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nClear(beforeNs) -> String` (removed segment count as a decimal string).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nClear(
    mut env: EnvUnowned,
    _obj: JObject,
    before_ns: jlong,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        let json = match bridge::clear(before_ns as u64) {
            Ok(n) => n.to_string(),
            Err(e) => {
                bridge::set_last_error(&e);
                "-1".to_string()
            }
        };
        Ok(new_jstring(env, json))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nTriage() -> String` (on-site conclusion JSON).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nTriage(
    mut env: EnvUnowned,
    _obj: JObject,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        let json = match triage::triage() {
            Ok(json) => json,
            Err(e) => {
                bridge::set_last_error(&e);
                format!(r#"{{"error":{}}}"#,
                    serde_json::to_string(&e).unwrap_or_else(|_| "\"\"".into()))
            }
        };
        Ok(new_jstring(env, json))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nVersion() -> String` (egbox-log / eglc version).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nVersion(
    mut env: EnvUnowned,
    _obj: JObject,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        Ok(new_jstring(env, bridge::version()))
    });
    outcome.resolve::<LogErrorAndDefault>()
}

/// `nLastError() -> String` (most recent bridge error text).
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_eg_box_core_EgLogNative_nLastError(
    mut env: EnvUnowned,
    _obj: JObject,
) -> jstring {
    let outcome = env.with_env(|env| -> Result<jstring, Error> {
        Ok(new_jstring(env, bridge::last_error()))
    });
    outcome.resolve::<LogErrorAndDefault>()
}
