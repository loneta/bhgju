#[path = "ahramit_parser.rs"]
mod parser;

use std::ffi::{CStr, CString};
use std::io::{self, BufRead};

fn main() {
    for line in io::stdin().lock().lines() {
        let input = match line {
            Ok(value) => value,
            Err(error) => {
                eprintln!("Input error: {error}");
                std::process::exit(2);
            }
        };

        let input = match CString::new(input) {
            Ok(value) => value,
            Err(error) => {
                eprintln!("Invalid input: {error}");
                std::process::exit(2);
            }
        };

        let result = unsafe {
            parser::ahramit_parse_task(input.as_ptr())
        };

        if result.is_null() {
            eprintln!("Parser returned null");
            std::process::exit(2);
        }

        let output = unsafe {
            CStr::from_ptr(result).to_string_lossy().into_owned()
        };

        unsafe {
            parser::ahramit_free_string(result);
        }

        println!("{output}");
    }
}
