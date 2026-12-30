#[path = "../../../rust/ahramit_planner.rs"]
mod planner;

pub use planner::{recommend, recommend_json};

use std::ffi::{CStr, CString};
use std::os::raw::c_char;

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_recommend(input: *const c_char) -> *mut c_char {
    if input.is_null() {
        return std::ptr::null_mut();
    }

    let text = unsafe { CStr::from_ptr(input) }.to_string_lossy();
    let output = planner::recommend_json(&text);

    CString::new(output)
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_planner_free_string(value: *mut c_char) {
    if !value.is_null() {
        drop(unsafe { CString::from_raw(value) });
    }
}
