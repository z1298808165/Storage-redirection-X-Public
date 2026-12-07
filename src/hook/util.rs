use libc::c_char;
use std::ffi::CStr;

pub unsafe fn c_str_to_string(ptr: *const c_char) -> String {
    if ptr.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr).display().to_string()
}
