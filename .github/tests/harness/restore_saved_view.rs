#![feature(lock_value_accessors)]
use std::ffi::CString;
use std::sync::Mutex;
extern crate self as log;
#[macro_export]
macro_rules! warn { ($($arg:tt)*) => {{}}; }

#[derive(Clone, PartialEq, Debug)]
pub struct LiveMount { mount_id: u64, dev: String }
struct State { saved: Option<LiveMount>, target: Option<LiveMount>, receipt: bool, move_ok: bool }
static STATE: Mutex<State> = Mutex::new(State { saved: None, target: None, receipt: false, move_ok: true });
fn layer(mount_id: u64, dev: &str) -> LiveMount { LiveMount {mount_id, dev:dev.into()} }
mod mount_ledger {
    use super::*;
    pub fn system_storage_view_anchor(_: i32) -> Option<LiveMount> { Some(layer(1, "system")) }
    pub fn try_topmost_live_mount(_: i32, path: &str) -> Result<Option<LiveMount>, ()> {
        let state = STATE.lock().unwrap();
        Ok(if path == "saved" { state.saved.clone() } else { state.target.clone() })
    }
    pub fn is_system_storage_view(_: &str, view: &LiveMount, _: i32, anchor: Option<&LiveMount>) -> bool {
        anchor.is_some_and(|anchor| anchor.dev == view.dev)
    }
}
fn saved_view_path(_: &str, _: i32) -> String { "saved".into() }
fn saved_view_receipt_path(_: &str, _: i32) -> Option<String> { None }
fn remove_saved_view_receipt(_: &str, _: i32, _: &LiveMount) -> bool { true }
fn current_host_dev() -> Option<String> { Some("srx".into()) }
fn discard_stale_saved_view(_: &str, _: i32, _: &str, old: &LiveMount) -> bool {
    let mut s = STATE.lock().unwrap();
    if s.receipt && s.saved.as_ref()==Some(old) && s.target.as_ref().is_some_and(|l| l.dev=="system") {
        s.saved=None; true
    } else { false }
}
fn detach_all_layers_at_target(_: &str, _: &std::ffi::CStr, _: i32, _: &str) -> Result<usize, usize> {
    let mut s=STATE.lock().unwrap();
    if s.target.as_ref().is_some_and(|v| v.dev=="foreign") { return Err(0); }
    Ok(usize::from(s.target.take().is_some()))
}
fn move_view_mount(_: &str, _: &str, id:u64) -> Result<(),()> {
    let mut s=STATE.lock().unwrap();
    if !s.move_ok || !s.saved.as_ref().is_some_and(|v| v.mount_id==id) { return Err(()); }
    s.target=s.saved.take(); Ok(())
}
// __RESTORE__
fn main() {
    let origin=layer(7,"system"); let current=layer(9,"system"); let stale=layer(7,"stale"); let foreign=layer(8,"foreign");
    for (saved, target, receipt, move_ok, expected, saved_after, target_after) in [
        (Some(origin.clone()),None,false,true,Ok(true),None,Some(origin.clone())),
        (Some(origin.clone()),None,true,false,Err(()),Some(origin.clone()),None),
        (None,Some(current.clone()),false,true,Ok(true),None,Some(current.clone())),
        (Some(stale.clone()),Some(current.clone()),true,true,Ok(true),None,Some(current.clone())),
        (Some(stale.clone()),Some(current.clone()),false,true,Err(()),Some(stale.clone()),Some(current.clone())),
        (Some(stale.clone()),None,true,true,Err(()),Some(stale),None),
        (Some(origin.clone()),Some(foreign.clone()),true,true,Err(()),Some(origin),Some(foreign)),
    ] {
        STATE.set(State{saved,target,receipt,move_ok}).unwrap_or_else(|_| panic!("poisoned fixture mutex"));
        assert_eq!(restore_saved_view("target",10),expected);
        let s=STATE.lock().unwrap(); assert_eq!(s.saved,saved_after); assert_eq!(s.target,target_after);
    }
}
