#[path = "../../../rust/ahramit_planner.rs"]
mod planner;

use std::io::{self, BufRead};

fn main() {
    for line in io::stdin().lock().lines() {
        match line {
            Ok(input) => println!("{}", planner::recommend_json(&input)),
            Err(error) => {
                eprintln!("Input error: {error}");
                std::process::exit(2);
            }
        }
    }
}
