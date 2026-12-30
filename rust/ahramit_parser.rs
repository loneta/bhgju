//! Small offline Persian task-intent and time parser used by Ahramit.
//! This deliberately handles the common phrases from the product brief without a neural LLM.
use std::ffi::{CStr, CString};
use std::os::raw::c_char;

struct Parsed {
    intent: &'static str,
    title: String,
    description: String,
    category_name: String,
    day_offset: Option<i32>,
    hour: Option<u32>,
    minute: Option<u32>,
    duration_minutes: Option<u32>,
}

impl Default for Parsed {
    fn default() -> Self {
        Self {
            intent: "task",
            title: String::new(),
            description: String::new(),
            category_name: String::new(),
            day_offset: None,
            hour: None,
            minute: None,
            duration_minutes: None,
        }
    }
}

fn normalize(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        let c = match ch {
            '۰'..='۹' => char::from(b'0' + (ch as u32 - '۰' as u32) as u8),
            '٠'..='٩' => char::from(b'0' + (ch as u32 - '٠' as u32) as u8),
            'ي' | 'ى' => 'ی',
            'ك' => 'ک',
            '\u{200c}' | '\u{200f}' | '\u{202a}' | '\u{202b}' | '\u{202c}' => ' ',
            _ => ch,
        };
        out.push(c);
    }
    out.to_lowercase().split_whitespace().collect::<Vec<_>>().join(" ")
}

fn contains_any(text: &str, patterns: &[&str]) -> bool {
    patterns.iter().any(|pattern| text.contains(pattern))
}

fn number_word(token: &str) -> Option<u32> {
    match token.trim_matches(|c: char| !c.is_alphanumeric()) {
        "صفر" => Some(0), "یک" | "یه" | "اول" => Some(1), "دو" | "دوم" => Some(2),
        "سه" | "سوم" => Some(3), "چهار" | "چهارم" => Some(4), "پنج" | "پنجم" => Some(5),
        "شش" | "شیش" | "ششم" => Some(6), "هفت" | "هفتم" => Some(7),
        "هشت" | "هشتم" => Some(8), "نه" | "نهم" => Some(9), "ده" | "دهم" => Some(10),
        "یازده" => Some(11), "دوازده" => Some(12), _ => token.parse::<u32>().ok(),
    }
}

fn extract_duration(text: &str) -> Option<u32> {
    if contains_any(text, &["چهل و پنج دقیقه", "چهل وپنج دقیقه", "چهل‌وپنج دقیقه", "45 دقیقه"]) { return Some(45); }
    if contains_any(text, &["ربع ساعت", "یک ربع", "یه ربع"]) { return Some(15); }
    if contains_any(text, &["نیم ساعت", "نصف ساعت", "نیم‌ساعت"]) { return Some(30); }
    if contains_any(text, &["یه ساعت", "یک ساعت", "یک‌ساعت"]) { return Some(60); }
    // The brief also names standalone colloquial duration words. Do not treat
    // the same words as durations when a clock expression is present.
    if !text.contains("ساعت") && !contains_any(text, &["ربع کم", "نیم کم", "ربع مونده", "نیم مونده"]) {
        if text.split_whitespace().any(|word| word == "ربع") { return Some(15); }
        if text.split_whitespace().any(|word| word == "نیم" || word == "نصف") { return Some(30); }
    }
    let words: Vec<&str> = text.split_whitespace().collect();
    for pair in words.windows(2) {
        if pair[1].starts_with("دقیقه") {
            if let Some(value) = number_word(pair[0]) { if value > 0 && value <= 1440 { return Some(value); } }
        }
    }
    None
}

fn extract_clock(text: &str) -> (Option<u32>, Option<u32>) {
    if contains_any(text, &["یه ساعت", "یک ساعت", "یک‌ساعت"]) { return (None, None); }
    let words: Vec<&str> = text.split_whitespace().collect();
    let mut hour = None;
    let mut explicit_minute = None;
    for (index, word) in words.iter().enumerate() {
        if *word == "ساعت" {
            if let Some(next) = words.get(index + 1) {
                if let Some((h, m)) = next.split_once(':') {
                    hour = h.parse::<u32>().ok();
                    explicit_minute = m.trim_matches(|c: char| !c.is_ascii_digit()).parse::<u32>().ok();
                } else {
                    hour = number_word(next);
                }
                break;
            }
        }
    }
    if hour.is_none() { return (None, None); }
    let mut h = hour.unwrap_or(0);
    if h > 23 { return (None, None); }
    if contains_any(text, &["نیمه شب"]) {
        if h == 12 { h = 0; }
    } else if contains_any(text, &["شب", "عصر"]) {
        if h < 12 { h += 12; }
    } else if contains_any(text, &["ظهر"]) {
        if h < 12 { h += 12; }
    } else if contains_any(text, &["صبح"]) {
        if h == 12 { h = 0; }
    }
    let minute = if explicit_minute.is_some() {
        explicit_minute.unwrap_or(0)
    } else if contains_any(text, &["ربع کم", "ربع مونده", "یک ربع به"]) {
        h = if h == 0 { 23 } else { h - 1 }; 45
    } else if contains_any(text, &["نیم کم", "نیم مونده", "نصف به"]) {
        h = if h == 0 { 23 } else { h - 1 }; 30
    } else if contains_any(text, &["ربع", "یک ربع"]) && !contains_any(text, &["ربع ساعت"]) {
        15
    } else if contains_any(text, &["نیم", "نصف"]) && !contains_any(text, &["نیم ساعت", "نصف ساعت"]) {
        30
    } else { 0 };
    if minute > 59 { return (None, None); }
    (Some(h), Some(minute))
}

fn extract_description(text: &str) -> (String, String) {
    for marker in [" توضیحات ", " توضیح ", " یادداشت "] {
        if let Some(index) = text.find(marker) {
            return (text[..index].trim().to_string(), text[index + marker.len()..].trim().to_string());
        }
    }
    (text.to_string(), String::new())
}

fn remove_phrases(mut text: String, phrases: &[&str]) -> String {
    for phrase in phrases { text = text.replace(phrase, " "); }
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn detect_intent(text: &str) -> &'static str {
    let category_request = text.contains("دسته بندی")
        && contains_any(text, &["بساز", "ایجاد", "اضافه", "درست کن", "جدید", "به اسم", "به نام", "با اسم", "با نام"]);
    if category_request {
        "create_category"
    } else if contains_any(text, &["برنامه ریزی این هفته", "برنامه ریزی هفته", "برنامه این هفته", "کارهای این هفته"]) {
        "plan_week"
    } else if contains_any(text, &[
        "برنامه ریزی امروز", "برنامه امروز", "کارهای امروز رو بچین", "برنامه امروز من",
        "امروز برنامه مو بچین", "امروز برنامه منو بچین",
        "کارهای امروز رو مرتب کن", "کارهای امروز را مرتب کن"
    ]) {
        "plan_today"
    } else if contains_any(text, &[
        "پیشنهاد یه کار", "پیشنهاد یک کار", "چی کار کنم", "الان چه کار کنم",
        "یه کار پیشنهاد بده", "یه کار سبک پیشنهاد بده", "یک کار سبک پیشنهاد بده",
        "یه کار مرتبط با", "یک کار مرتبط با", "پیشنهاد کار مرتبط با",
        "الان از بین کارهام چی رو انجام بدم", "از بین کارهام چی رو انجام بدم",
        "کدوم کار رو انجام بدم", "کدوم کارو انجام بدم"
    ]) {
        "suggest_now"
    } else {
        "task"
    }
}


fn extract_category_name(text: &str) -> String {
    let markers = [
        "دسته بندی به اسم ", "دسته بندی به نام ", "دسته بندی با اسم ", "دسته بندی با نام ",
        "به اسم ", "به نام ", "با اسم ", "با نام ", "اسم ", "نام ", "دسته بندی ",
    ];
    for marker in markers {
        if let Some(index) = text.find(marker) {
            let mut name = text[index + marker.len()..].to_string();
            for ending in [" رو ایجاد کن", " را ایجاد کن", " رو اضافه کن", " را اضافه کن", " رو درست کن", " را درست کن", " را بساز", " رو بساز", " بساز", " ایجاد کن", " ایجاد", " اضافه کن", " اضافه", " درست کن", " بسازش", " رو", " را"] {
                if let Some(end) = name.find(ending) { name.truncate(end); }
            }
            let name = name.trim().trim_matches(|c: char| matches!(c, ',' | '،' | '.' | '!' | '؟' | '"' | '\''));
            let name = name.strip_prefix("جدید ").unwrap_or(name).trim();
            if !name.is_empty() && !["جدید", "بساز", "ایجاد", "اضافه", "درست کن"].contains(&name) {
                return name.to_string();
            }
        }
    }
    String::new()
}

fn extract_day_offset(text: &str) -> Option<i32> {
    if contains_any(text, &["پس فردا"]) { Some(2) }
    else if text.contains("فردا") { Some(1) }
    else if text.contains("دیروز") { Some(-1) }
    else if contains_any(text, &["امروز", "امشب"]) { Some(0) }
    else { None }
}

fn extract_title(text: &str) -> String {
    let (main_text, _) = extract_description(text);
    let clock_words: Vec<&str> = main_text.split_whitespace().collect();
    let mut without_clock = Vec::new();
    let mut skip_hour = false;
    for (index, word) in clock_words.iter().enumerate() {
        if skip_hour { skip_hour = false; continue; }
        if *word == "ساعت" {
            let previous = index.checked_sub(1).map(|i| clock_words[i]);
            if previous == Some("یک") || previous == Some("یه") {
                without_clock.pop();
            } else {
                skip_hour = true;
            }
            continue;
        }
        without_clock.push(*word);
    }
    let mut title = without_clock.join(" ");
    let removals = [
        "پس فردا", "فردا", "دیروز", "امروز", "امشب", "ساعت",
        "ربع کم", "نیم کم", "ربع مونده", "نیم مونده", "یک ربع به", "نصف به",
        "ربع ساعت", "نیم ساعت", "نصف ساعت",
        "چهل و پنج دقیقه", "چهل وپنج دقیقه", "چهل‌وپنج دقیقه", "45 دقیقه",
        "یه ساعت", "یک ساعت", "یک ربع", "یه ربع",
        " و ربع", " و نیم",
        "صبح", "ظهر", "عصر", "شب", "ربع", "نیم", "نصف",
        "برای پنجشنبه", "برای چهارشنبه", "برای سه شنبه", "برای دوشنبه",
        "برای یکشنبه", "برای شنبه", "برای جمعه",
        "روز پنجشنبه", "روز چهارشنبه", "روز سه شنبه", "روز دوشنبه",
        "روز یکشنبه", "روز شنبه", "روز جمعه",
        "پنجشنبه", "چهارشنبه", "سه شنبه", "دوشنبه", "یکشنبه", "شنبه", "جمعه",
        "لطفا", "لطفاً", "حتما", "حتماً", "باید", "یادم نره", "یادم باشه",
    ];
    title = remove_phrases(title, &removals);
    let words: Vec<&str> = title.split_whitespace().collect();
    let mut clean = Vec::new();
    let mut skip_next = false;
    for (i, word) in words.iter().enumerate() {
        if skip_next { skip_next = false; continue; }
        if word.ends_with("دقیقه") && i > 0 { continue; }
        if number_word(word).is_some() && i + 1 < words.len() && words[i + 1].starts_with("دقیقه") {
            skip_next = true;
            continue;
        }
        clean.push(*word);
    }
    clean.join(" ").trim_matches(|c: char| c == ',' || c == '،' || c == '.' || c == '!' || c == '؟').trim().to_string()
}

enum ParsePart {
    Title(String),
    Description(String),
    DayOffset(Option<i32>),
    Time(Option<u32>, Option<u32>, Option<u32>),
    Intent(&'static str, String),
}

fn parse(input: &str) -> Parsed {

    let normalized = normalize(input);

    // Four task extractors and one non-task intent processor run concurrently.
    // The compiler receives each result as soon as its worker finishes.
    let (title, description, day_offset, time, intent, category_name) =
        std::thread::scope(|scope| {
            let (tx, rx) = std::sync::mpsc::channel();
            let text = normalized.as_str();

            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let _ = sender.send(ParsePart::Title(extract_title(text)));
            });

            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let _ = sender.send(ParsePart::Description(extract_description(text).1));
            });

            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let _ = sender.send(ParsePart::DayOffset(extract_day_offset(text)));
            });

            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let (hour, minute) = extract_clock(text);
                let duration = extract_duration(text);
                let _ = sender.send(ParsePart::Time(hour, minute, duration));
            });

            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let intent = detect_intent(text);
                let category = if intent == "create_category" {
                    extract_category_name(text)
                } else {
                    String::new()
                };
                let _ = sender.send(ParsePart::Intent(intent, category));
            });

            drop(tx);

            let mut title = String::new();
            let mut description = String::new();
            let mut day_offset = None;
            let mut time = (None, None, None);
            let mut intent = "task";
            let mut category_name = String::new();

            for result in rx {
                match result {
                    ParsePart::Title(value) => title = value,
                    ParsePart::Description(value) => description = value,
                    ParsePart::DayOffset(value) => day_offset = value,
                    ParsePart::Time(hour, minute, duration) => {
                        time = (hour, minute, duration);
                    }
                    ParsePart::Intent(value, category) => {
                        intent = value;
                        category_name = category;
                    }
                }
            }

            (title, description, day_offset, time, intent, category_name)
        });

    let (hour, minute, duration_minutes) = time;

    // The compiler combines results in arrival order; intent was parsed concurrently.
    if intent == "create_category" {
        return Parsed { intent, title: normalized.clone(), category_name, ..Parsed::default() };
    }
    if intent != "task" {
        return Parsed { intent, title: normalized, ..Parsed::default() };
    }
    Parsed {
        intent,
        title: if title.is_empty() { normalized } else { title },
        description,
        category_name: String::new(),
        day_offset,
        hour,
        minute,
        duration_minutes,
    }
}


// Persian weekday markers: Saturday=0 ... Friday=6.
fn weekday_markers(text: &str) -> Vec<(usize, i32)> {
    let tokens: Vec<&str> = text.split_whitespace().collect();
    let mut markers = Vec::new();
    let mut i = 0;

    while i < tokens.len() {
        let clean = tokens[i].trim_matches(|c: char|
            matches!(c, ',' | '،' | '.' | '!' | '؟' | ':' | ';' | '؛' | '«' | '»' | '(' | ')')
        );

        let (weekday, consumed) = if clean == "سه"
            && tokens.get(i + 1).map(|s| s.trim_matches(|c: char|
                matches!(c, ',' | '،' | '.' | '!' | '؟' | ':' | ';' | '؛' | '«' | '»' | '(' | ')')
            )) == Some("شنبه") {
                (Some(3), 2)
        } else {
            let day = match clean {
                "شنبه" => Some(0),
                "یکشنبه" => Some(1),
                "دوشنبه" => Some(2),
                "چهارشنبه" => Some(4),
                "پنجشنبه" => Some(5),
                "جمعه" => Some(6),
                _ => None,
            };
            (day, 1)
        };

        if let Some(day) = weekday {
            let start = if i > 0 {
                let previous = tokens[i - 1].trim_matches(|c: char|
                    matches!(c, ',' | '،' | '.' | '!' | '؟' | ':' | ';' | '؛')
                );
                if previous == "برای" || previous == "روز" { i - 1 } else { i }
            } else {
                i
            };
            markers.push((start, day));
            i += consumed;
        } else {
            i += 1;
        }
    }

    markers
}

// Each task segment gets its own five parallel extractors and final compiler.
fn parse_weekday_tasks(input: &str, current_weekday: i32) -> Vec<Parsed> {
    let normalized = normalize(input);
    if detect_intent(&normalized) != "task" {
        return Vec::new();
    }

    let tokens: Vec<&str> = normalized.split_whitespace().collect();
    let markers = weekday_markers(&normalized);

    if markers.is_empty() {
        return vec![parse(&normalized)];
    }

    let current = current_weekday.clamp(0, 6);
    let mut segments: Vec<(String, i32)> = Vec::new();

    for (index, (start, weekday)) in markers.iter().enumerate() {
        let end = markers.get(index + 1)
            .map(|marker| marker.0)
            .unwrap_or(tokens.len());

        if *start >= end || end > tokens.len() {
            continue;
        }

        let segment = tokens[*start..end].join(" ");
        if segment.trim().is_empty() {
            continue;
        }

        let offset = (*weekday - current).rem_euclid(7);
        segments.push((segment, offset));
    }

    if segments.is_empty() {
        return vec![parse(&normalized)];
    }

    // Run each task independently; each parse() also runs its field extractors
    // and non-task intent processor concurrently.
    let count = segments.len();
    std::thread::scope(|scope| {
        let (tx, rx) = std::sync::mpsc::channel();

        for (index, (segment, offset)) in segments.into_iter().enumerate() {
            let sender = tx.clone();
            let _ = scope.spawn(move || {
                let mut result = parse(&segment);
                result.day_offset = Some(offset);
                let _ = sender.send((index, result));
            });
        }

        drop(tx);
        let mut ordered: Vec<Option<Parsed>> =
            (0..count).map(|_| None).collect();

        for (index, result) in rx {
            if index < ordered.len() {
                ordered[index] = Some(result);
            }
        }

        ordered.into_iter().flatten().collect()
    })
}

fn to_tasks_json(input: &str, current_weekday: i32) -> String {
    let overall = parse(input);
    let mut root = to_json(overall);

    if root.pop() != Some('}') {
        return String::from("{\"intent\":\"task\",\"tasks\":[]}");
    }

    let tasks = parse_weekday_tasks(input, current_weekday);
    let encoded = tasks.into_iter()
        .map(to_json)
        .collect::<Vec<_>>()
        .join(",");

    root.push_str(",\"tasks\":[");
    root.push_str(&encoded);
    root.push_str("]}");
    root
}

fn json_escape(value: &str) -> String {
    let mut out = String::with_capacity(value.len() + 2);
    for ch in value.chars() {
        match ch {
            '"' => out.push_str("\\\""), '\\' => out.push_str("\\\\"), '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"), '\t' => out.push_str("\\t"),
            c if c < ' ' => out.push(' '), c => out.push(c),
        }
    }
    out
}

fn to_json(parsed: Parsed) -> String {
    let optional = |value: Option<u32>| value.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string());
    let day = parsed.day_offset.map(|v| v.to_string()).unwrap_or_else(|| "null".to_string());
    format!(
        "{{\"intent\":\"{}\",\"title\":\"{}\",\"description\":\"{}\",\"categoryName\":\"{}\",\"dayOffset\":{},\"hour\":{},\"minute\":{},\"durationMinutes\":{}}}",
        parsed.intent, json_escape(&parsed.title), json_escape(&parsed.description), json_escape(&parsed.category_name), day,
        optional(parsed.hour), optional(parsed.minute), optional(parsed.duration_minutes)
    )
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_parse_task(input: *const c_char) -> *mut c_char {
    if input.is_null() { return std::ptr::null_mut(); }
    let text = unsafe { CStr::from_ptr(input) }.to_string_lossy();
    CString::new(to_json(parse(&text))).map(CString::into_raw).unwrap_or(std::ptr::null_mut())
}


#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_parse_tasks(
    input: *const c_char,
    current_weekday: i32
) -> *mut c_char {
    if input.is_null() { return std::ptr::null_mut(); }
    let text = unsafe { CStr::from_ptr(input) }.to_string_lossy();
    CString::new(to_tasks_json(&text, current_weekday))
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[allow(unsafe_code)]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn ahramit_free_string(value: *mut c_char) {
    if !value.is_null() { drop(unsafe { CString::from_raw(value) }); }
}

#[cfg(test)]
mod tests {
    use super::*;


    #[test]
    fn splits_multiple_weekday_tasks_and_assigns_independent_dates() {
        // Thursday=5, Saturday=0, Monday=2.
        let tasks = parse_weekday_tasks(
            "شنبه نوشتن کارگاه های کار اول، دوشنبه نوشتن کدها",
            5
        );

        assert_eq!(tasks.len(), 2);
        assert_eq!(tasks[0].title, "نوشتن کارگاه های کار اول");
        assert_eq!(tasks[1].title, "نوشتن کدها");
        assert_eq!(tasks[0].day_offset, Some(2));
        assert_eq!(tasks[1].day_offset, Some(4));
    }

    #[test]
    fn supports_three_part_weekday_names() {
        let tasks = parse_weekday_tasks(
            "سه شنبه مطالعه زبان، پنجشنبه نوشتن گزارش",
            0
        );

        assert_eq!(tasks.len(), 2);
        assert_eq!(tasks[0].title, "مطالعه زبان");
        assert_eq!(tasks[1].title, "نوشتن گزارش");
        assert_eq!(tasks[0].day_offset, Some(3));
        assert_eq!(tasks[1].day_offset, Some(5));
    }

    #[test]
    fn keeps_single_task_when_no_weekday_is_present() {
        let tasks = parse_weekday_tasks("فردا مطالعه زبان", 0);
        assert_eq!(tasks.len(), 1);
        assert_eq!(tasks[0].title, "مطالعه زبان");
        assert_eq!(tasks[0].day_offset, Some(1));
    }

    #[test]
    fn parses_persian_date_time_duration() {
        let parsed = parse("فردا ساعت ۹ ربع با علی تماس بگیر، چهل و پنج دقیقه");
        assert_eq!(parsed.day_offset, Some(1));
        assert_eq!(parsed.hour, Some(9));
        assert_eq!(parsed.minute, Some(15));
        assert_eq!(parsed.duration_minutes, Some(45));
        assert!(parsed.title.contains("تماس"));
    }

    #[test]
    fn detects_planning_request() {
        assert_eq!(parse("برنامه ریزی این هفته من").intent, "plan_week");
    }

    #[test]
    fn parses_standalone_colloquial_duration() {
        assert_eq!(parse("امروز مطالعه زبان ربع").duration_minutes, Some(15));
        assert_eq!(parse("امروز استراحت نیم").duration_minutes, Some(30));
        assert_eq!(parse("فردا ساعت ۹ ربع").duration_minutes, None);
        assert_eq!(parse("امروز مطالعه زبان ربع").title, "مطالعه زبان");
        assert_eq!(parse("امروز استراحت نیم").title, "استراحت");
    }

    #[test]
    fn detects_category_creation_request() {
        let parsed = parse("یه دسته بندی به اسم مطالعه و ورزش بساز");
        assert_eq!(parsed.intent, "create_category");
        assert_eq!(parsed.category_name, "مطالعه و ورزش");
    }

    #[test]
    fn detects_category_creation_without_name_marker() {
        let parsed = parse("دسته بندی مطالعه بساز");
        assert_eq!(parsed.intent, "create_category");
        assert_eq!(parsed.category_name, "مطالعه");
        let unnamed = parse("یه دسته بندی جدید بساز");
        assert_eq!(unnamed.intent, "create_category");
        assert_eq!(unnamed.category_name, "");
    }


    #[test]
    fn recognizes_tonight_as_today() {
        let parsed = parse("امشب لباس‌ها رو بشور");
        assert_eq!(parsed.day_offset, Some(0));
        assert_eq!(parsed.title, "لباس ها رو بشور");
    }

    #[test]
    fn keeps_title_after_one_hour_duration() {
        let parsed = parse("فردا یک ساعت مطالعه زبان انگلیسی");
        assert_eq!(parsed.duration_minutes, Some(60));
        assert_eq!(parsed.title, "مطالعه زبان انگلیسی");

        let colloquial = parse("فردا یه ساعت مطالعه زبان انگلیسی");
        assert_eq!(colloquial.duration_minutes, Some(60));
        assert_eq!(colloquial.title, "مطالعه زبان انگلیسی");
    }

    #[test]
    fn removes_conjunction_from_half_past_title() {
        let parsed = parse("پس‌فردا ساعت ۸ و نیم جلسه با سارا");
        assert_eq!(parsed.hour, Some(8));
        assert_eq!(parsed.minute, Some(30));
        assert_eq!(parsed.title, "جلسه با سارا");
    }

    #[test]
    fn removes_colloquial_category_suffix() {
        let parsed = parse("دسته‌بندی کارهای خونه رو ایجاد کن");
        assert_eq!(parsed.intent, "create_category");
        assert_eq!(parsed.category_name, "کارهای خونه");
    }

    #[test]
    fn recognizes_colloquial_today_planning() {
        assert_eq!(parse("امروز برنامه‌مو بچین").intent, "plan_today");
        assert_eq!(parse("کارهای امروز رو مرتب کن").intent, "plan_today");
    }


    #[test]
    fn detects_contextual_suggestion_requests() {
        assert_eq!(parse("الان از بین کارهام چی رو انجام بدم").intent, "suggest_now");
        assert_eq!(parse("یه کار مرتبط با عکاسی پیشنهاد بده").intent, "suggest_now");
        assert_eq!(parse("انرژی ندارم؛ یه کار سبک پیشنهاد بده").intent, "suggest_now");
    }

    #[test]
    fn parses_half_past_and_quarter_to() {
        let quarter_to = parse("فردا ساعت ۹ ربع کم تماس با سارا");
        assert_eq!(quarter_to.hour, Some(8));
        assert_eq!(quarter_to.minute, Some(45));
        let half_to = parse("امروز ساعت ۸ نیم کم جلسه");
        assert_eq!(half_to.hour, Some(7));
        assert_eq!(half_to.minute, Some(30));
        let evening = parse("فردا ساعت ۹ شب جلسه");
        assert_eq!(evening.hour, Some(21));
        let numeric = parse("فردا ساعت 09:30 جلسه");
        assert_eq!(numeric.hour, Some(9));
        assert_eq!(numeric.minute, Some(30));
    }
}
