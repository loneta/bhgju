#[path = "../../../rust/ahramit_planner.rs"]
mod planner;

pub use planner::{recommend, recommend_json};

use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use tokenizers::{Tokenizer, TruncationParams};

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


// Shared Hugging Face tokenizer used by the offline E5 model.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_tokenizer_load(
    path: *const c_char
) -> *mut c_void {
    if path.is_null() {
        return std::ptr::null_mut();
    }

    let path = match unsafe { CStr::from_ptr(path) }.to_str() {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };

    let mut tokenizer = match Tokenizer::from_file(path) {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };

    let truncation = TruncationParams {
        max_length: 192,
        ..Default::default()
    };

    if tokenizer.with_truncation(Some(truncation)).is_err() {
        return std::ptr::null_mut();
    }

    Box::into_raw(Box::new(tokenizer)) as *mut c_void
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_tokenizer_encode_json(
    handle: *mut c_void,
    text: *const c_char
) -> *mut c_char {
    if handle.is_null() || text.is_null() {
        return std::ptr::null_mut();
    }

    let tokenizer = unsafe { &*(handle as *const Tokenizer) };
    let text = unsafe { CStr::from_ptr(text) }.to_string_lossy();
    let input = format!("query: {text}");

    let encoding = match tokenizer.encode(input, true) {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };

    let output = serde_json::json!({
        "input_ids": encoding.get_ids(),
        "attention_mask": encoding.get_attention_mask()
    });

    CString::new(output.to_string())
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_tokenizer_free(handle: *mut c_void) {
    if !handle.is_null() {
        drop(unsafe { Box::from_raw(handle as *mut Tokenizer) });
    }
}
