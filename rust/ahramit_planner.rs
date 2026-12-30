use serde_json::{json, Value};

fn normalize(input: &str) -> String {
    let mut out = String::new();
    for ch in input.chars() {
        let c = match ch {
            '۰'..='۹' => char::from(b'0' + (ch as u32 - '۰' as u32) as u8),
            '٠'..='٩' => char::from(b'0' + (ch as u32 - '٠' as u32) as u8),
            'ي' | 'ى' => 'ی',
            'ك' => 'ک',
            '\u{200c}' | '\u{200f}' => ' ',
            _ => ch,
        };
        out.push(c);
    }
    out.to_lowercase().split_whitespace().collect::<Vec<_>>().join(" ")
}

fn contains_any(text: &str, patterns: &[&str]) -> bool {
    patterns.iter().any(|p| text.contains(p))
}

fn parse_clock(token: &str) -> Option<u32> {
    let clean: String = token.chars()
        .filter(|c| c.is_ascii_digit() || *c == ':')
        .collect();

    if let Some((h, m)) = clean.split_once(':') {
        let hour = h.parse::<u32>().ok()?;
        let minute = m.parse::<u32>().ok()?;
        if hour <= 23 && minute <= 59 {
            return Some(hour * 60 + minute);
        }
        return None;
    }

    let hour = clean.parse::<u32>().ok()?;
    if hour <= 23 { Some(hour * 60) } else { None }
}

// Profile boundaries are hard constraints, never ordinary score penalties.
fn boundary_blocks_work(boundaries: &str, now_minute: u32) -> bool {
    let normalized = normalize(boundaries);
    let words: Vec<&str> = normalized.split_whitespace().collect();

    for i in 0..words.len() {
        if words[i] == "بعد" {
            let mut j = i + 1;
            if words.get(j) == Some(&"از") { j += 1; }
            if words.get(j) == Some(&"ساعت") {
                if let Some(token) = words.get(j + 1) {
                    if let Some(limit) = parse_clock(token) {
                        if now_minute >= limit { return true; }
                    }
                }
            }
        }

        if words[i] == "قبل" {
            let mut j = i + 1;
            if words.get(j) == Some(&"از") { j += 1; }
            if words.get(j) == Some(&"ساعت") {
                if let Some(token) = words.get(j + 1) {
                    if let Some(limit) = parse_clock(token) {
                        if now_minute < limit { return true; }
                    }
                }
            }
        }

        // Also understand: «ساعت ۲۲ به بعد کار نکن».
        if words[i] == "ساعت" {
            if let (Some(token), Some("به"), Some("بعد")) =
                (words.get(i + 1).copied(), words.get(i + 2).copied(), words.get(i + 3).copied())
            {
                if let Some(limit) = parse_clock(token) {
                    if now_minute >= limit { return true; }
                }
            }
        }
    }
    false
}

fn concepts(text: &str) -> Vec<&'static str> {
    let t = normalize(text);
    let mut result = Vec::new();

    let groups: &[(&str, &[&str])] = &[
        ("photography", &["عکاسی", "عکاس", "عکس", "تصویر", "دوربین"]),
        ("editing", &["تدوین", "ادیت", "ویرایش"]),
        ("video", &["ویدئو", "ویدیو", "فیلم"]),
        ("study", &["مطالعه", "درس", "دانشگاه", "امتحان", "آموزش"]),
        ("language", &["زبان", "انگلیسی", "فارسی"]),
        ("health", &["سلامت", "پیاده روی", "ورزش", "دویدن", "تمرین"]),
        ("home", &["خانه", "اتاق", "نظافت", "مرتب", "لباس"]),
        ("finance", &["مالی", "قبض", "پرداخت", "پول", "فروش", "حساب"]),
        ("shopping", &["خرید", "فروشگاه", "بازار"]),
        ("work", &["کار", "مشتری", "گزارش", "پروژه", "جلسه"]),
        ("content", &["محتوا", "تولید محتوا"]),
    ];

    for (name, words) in groups {
        if contains_any(&t, words) {
            result.push(*name);
        }
    }
    result
}

fn low_energy_request(query: &str) -> bool {
    let q = normalize(query);
    contains_any(&q, &[
        "انرژی ندارم", "خسته ام", "خسته شدم", "بی حال", "کار سبک",
        "حوصله ندارم", "کم انرژی", "توان ندارم"
    ])
}

struct Candidate {
    id: String,
    score: i64,
    reason: &'static str,
    due_day: i64,
    due_minute: Option<u32>,
}

fn score_task(
    task: &Value,
    now_minute: u32,
    low_energy: bool,
    profile_concepts: &[&str],
    query_concepts: &[&str],
) -> Option<Candidate> {
    if task.get("state").and_then(Value::as_str).unwrap_or("ACTIVE") != "ACTIVE" {
        return None;
    }

    let id = task.get("id")?.as_str()?.to_string();
    let title = task.get("title").and_then(Value::as_str).unwrap_or("");
    let description = task.get("description").and_then(Value::as_str).unwrap_or("");
    let category = task.get("categoryName").and_then(Value::as_str).unwrap_or("");
    let task_concepts = concepts(&format!("{title} {description} {category}"));

    let due_day = task.get("dueDayOffset")
        .or_else(|| task.get("dayOffset"))
        .and_then(Value::as_i64)
        .unwrap_or(0);

    let has_time = task.get("hasTime").and_then(Value::as_bool).unwrap_or(false);
    let due_minute = task.get("dueMinuteOfDay").and_then(Value::as_u64)
        .map(|v| v as u32)
        .or_else(|| {
            let hour = task.get("hour")?.as_u64()? as u32;
            let minute = task.get("minute").and_then(Value::as_u64).unwrap_or(0) as u32;
            Some(hour * 60 + minute)
        });

    let duration = task.get("durationMinutes").and_then(Value::as_i64);

    let mut score: i64 = 0;
    let mut reason = "best_available";
    let mut due_delta: Option<i64> = None;

    if has_time {
        if let Some(minute) = due_minute {
            let delta = due_day * 1440 + minute as i64 - now_minute as i64;
            due_delta = Some(delta);

            if delta < 0 {
                score += 600 + (-delta).min(240);
                reason = "overdue";
            } else if delta <= 180 {
                score += 600 - delta;
                reason = "deadline_soon";
            } else if due_day == 0 {
                score += 150 - ((delta - 180) / 60);
            } else {
                score += 100 - due_day.max(0) * 20;
            }
        }
    } else {
        score += match due_day {
            d if d < 0 => 600,
            0 => 200,
            1 => 100,
            2 => 50,
            d => 0 - d.min(30) * 5,
        };
    }

    let profile_match = task_concepts.iter().any(|c| profile_concepts.contains(c));
    let query_match = task_concepts.iter().any(|c| query_concepts.contains(c));

    if profile_match || query_match {
        score += if query_match { 320 } else { 180 };
        if reason == "best_available" {
            reason = "profile_interest";
        }
    }

    if low_energy {
        match duration {
            Some(d) if d <= 15 => {
                score += 350;
                reason = "low_energy_fit";
            }
            Some(d) if d <= 30 => {
                score += 250;
                reason = "low_energy_fit";
            }
            Some(d) if d <= 45 => {
                score += 120;
                reason = "low_energy_fit";
            }
            Some(d) if d > 60 => score -= 500,
            Some(_) => score -= 180,
            None => {}
        }
    }

    Some(Candidate {
        id,
        score,
        reason,
        due_day,
        due_minute: due_delta.map(|_| due_minute.unwrap_or(0)),
    })
}

pub fn recommend(input: &Value) -> Value {
    let query = input.get("query").and_then(Value::as_str).unwrap_or("");
    let profile = input.get("profile").unwrap_or(&Value::Null);
    let boundaries = profile.get("boundaries").and_then(Value::as_str).unwrap_or("");
    let now_minute = input.get("nowMinuteOfDay")
        .and_then(Value::as_u64).unwrap_or(12 * 60) as u32;

    if boundary_blocks_work(boundaries, now_minute) {
        return json!({
            "recommendTaskId": null,
            "reason": "profile_boundary",
            "candidates": []
        });
    }

    let interests = profile.get("interests").and_then(Value::as_str).unwrap_or("");
    let experience = profile.get("experience").and_then(Value::as_str).unwrap_or("");
    let extra = profile.get("extra").and_then(Value::as_str).unwrap_or("");
    let profile_tags = concepts(&format!("{interests} {experience} {extra}"));
    let query_tags = concepts(query);
    let low_energy = low_energy_request(query);

    let tasks = match input.get("tasks").and_then(Value::as_array) {
        Some(value) => value,
        None => return json!({
            "recommendTaskId": null,
            "reason": "no_active_tasks",
            "candidates": []
        }),
    };

    let mut candidates: Vec<Candidate> = tasks.iter()
        .filter_map(|task| score_task(
            task, now_minute, low_energy, &profile_tags, &query_tags
        ))
        .collect();

    if candidates.is_empty() {
        return json!({
            "recommendTaskId": null,
            "reason": "no_active_tasks",
            "candidates": []
        });
    }

    candidates.sort_by(|a, b| {
        b.score.cmp(&a.score)
            .then_with(|| a.due_day.cmp(&b.due_day))
            .then_with(|| a.id.cmp(&b.id))
    });

    let best = &candidates[0];
    let list: Vec<Value> = candidates.iter().map(|c| json!({
        "taskId": c.id,
        "score": c.score,
        "reason": c.reason,
        "dueDayOffset": c.due_day,
        "dueMinuteOfDay": c.due_minute
    })).collect();

    json!({
        "recommendTaskId": best.id,
        "reason": best.reason,
        "score": best.score,
        "candidates": list
    })
}

pub fn recommend_json(input: &str) -> String {
    match serde_json::from_str::<Value>(input) {
        Ok(value) => recommend(&value).to_string(),
        Err(_) => json!({
            "recommendTaskId": null,
            "reason": "invalid_request",
            "candidates": []
        }).to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn chooses_task_with_near_deadline() {
        let result = recommend(&json!({
            "nowMinuteOfDay": 1050,
            "tasks": [
                {"id":"t1","title":"ارسال گزارش فروش","state":"ACTIVE","hasTime":true,"dueDayOffset":0,"dueMinuteOfDay":1080,"durationMinutes":60},
                {"id":"t2","title":"مرتب کردن میز","state":"ACTIVE","hasTime":false,"dueDayOffset":1,"durationMinutes":10}
            ]
        }));
        assert_eq!(result["recommendTaskId"], "t1");
        assert_eq!(result["reason"], "deadline_soon");
    }

    #[test]
    fn matches_profile_and_query_interest_to_synonym() {
        let result = recommend(&json!({
            "query":"یه کار مرتبط با عکاسی پیشنهاد بده",
            "profile":{"interests":"عکاسی و تدوین ویدئو","experience":"تولید محتوا"},
            "nowMinuteOfDay":840,
            "tasks":[
                {"id":"t1","title":"تمرین زبان انگلیسی","state":"ACTIVE","hasTime":false,"dueDayOffset":1,"durationMinutes":30},
                {"id":"t2","title":"انتخاب عکس‌های پروژه","state":"ACTIVE","hasTime":false,"dueDayOffset":0,"durationMinutes":40}
            ]
        }));
        assert_eq!(result["recommendTaskId"], "t2");
        assert_eq!(result["reason"], "profile_interest");
    }

    #[test]
    fn prefers_short_task_when_user_has_low_energy() {
        let result = recommend(&json!({
            "query":"انرژی ندارم؛ یه کار سبک پیشنهاد بده",
            "nowMinuteOfDay":1080,
            "tasks":[
                {"id":"t1","title":"تکمیل ارائه دانشگاه","state":"ACTIVE","hasTime":true,"dueDayOffset":0,"dueMinuteOfDay":1140,"durationMinutes":90},
                {"id":"t2","title":"مرتب کردن میز کار","state":"ACTIVE","hasTime":false,"dueDayOffset":0,"durationMinutes":10}
            ]
        }));
        assert_eq!(result["recommendTaskId"], "t2");
        assert_eq!(result["reason"], "low_energy_fit");
    }

    #[test]
    fn profile_boundary_blocks_suggestions() {
        let result = recommend(&json!({
            "profile":{"boundaries":"بعد از ساعت ۲۲ کار پیشنهاد نده"},
            "nowMinuteOfDay":1350,
            "tasks":[
                {"id":"t1","title":"تماس با مشتری","state":"ACTIVE","hasTime":true,"dueDayOffset":0,"dueMinuteOfDay":1380,"durationMinutes":15}
            ]
        }));
        assert!(result["recommendTaskId"].is_null());
        assert_eq!(result["reason"], "profile_boundary");
    }

    #[test]
    fn ignores_done_and_trashed_tasks() {
        let result = recommend(&json!({
            "nowMinuteOfDay":600,
            "tasks":[
                {"id":"done","title":"کار تمام‌شده","state":"DONE","hasTime":false,"dueDayOffset":0},
                {"id":"trash","title":"کار حذف‌شده","state":"TRASH","hasTime":false,"dueDayOffset":0}
            ]
        }));
        assert!(result["recommendTaskId"].is_null());
        assert_eq!(result["reason"], "no_active_tasks");
    }

    #[test]
    fn understands_clock_boundary_without_word_after() {
        assert!(boundary_blocks_work("ساعت ۲۲ به بعد کار نکن", 22 * 60 + 5));
        assert!(!boundary_blocks_work("ساعت ۲۲ به بعد کار نکن", 21 * 60));
    }
}
