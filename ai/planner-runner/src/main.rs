use ahramit_planner_runner::recommend_json;
use std::io::{self, BufRead};

fn main() {
    for line in io::stdin().lock().lines() {
        match line {
            Ok(input) => println!("{}", recommend_json(&input)),
            Err(error) => {
                eprintln!("Input error: {error}");
                std::process::exit(2);
            }
        }
    }
}
