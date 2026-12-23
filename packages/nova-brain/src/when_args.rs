use std::sync::LazyLock;

use nova_types::{ParamType, ToolCall, ToolSpec};
use regex::Regex;

use crate::prompts::{self, parse_iso_local_datetime};
use crate::tool_registry;

static WS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("valid WS"));
static DUR_PART: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(\d+)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\s*").unwrap()
});
static DUR_JOINER: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)\band\b").expect("valid DUR_JOINER"));
static TIME_WORDS: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(\d{1,2})(?:[:.](\d{2}))?\s*(a\.?m\.?|p\.?m\.?)?$").expect("valid TIME_WORDS")
});
static IN_DAYS: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(?:(\d+)|an?|one)\s+days?(?:\s+(?:at\s+)?(.+))?$").expect("valid IN_DAYS")
});

/// Converts natural time/date/duration words in tool arguments to canonical formats when possible.
pub fn normalize_when(call: &ToolCall, specs: &[ToolSpec], now_iso: &str) -> ToolCall {
    let Some(spec) = specs.iter().find(|s| s.name == call.tool) else {
        return call.clone();
    };
    let args = call
        .args
        .iter()
        .map(|(k, v)| {
            let Some(p) = spec.params.iter().find(|p| p.name == *k) else {
                return (k.clone(), v.clone());
            };
            let needs_convert = matches!(p.param_type, ParamType::TimeHhmm | ParamType::Datetime)
                || (call.tool == "set_timer" && p.name == "seconds");
            if !needs_convert || tool_registry::is_valid_param(p, v) {
                return (k.clone(), v.clone());
            }
            let converted = match p.param_type {
                ParamType::TimeHhmm => parse_time_words(v, now_iso),
                ParamType::Datetime => parse_datetime_words(v, now_iso),
                _ => parse_duration_secs(v, true).map(|s| s.to_string()),
            };
            (k.clone(), converted.unwrap_or_else(|| v.clone()))
        })
        .collect();
    ToolCall {
        tool: call.tool.clone(),
        args,
    }
}

/// Seconds in a duration such as "10 minutes", "90s" or "1h30m"; `None` for anything else.
pub(crate) fn duration_secs(raw: &str) -> Option<i64> {
    parse_duration_secs(raw, true)
}

fn parse_duration_secs(raw: &str, allow_words: bool) -> Option<i64> {
    let owned;
    let s = if allow_words {
        let lower = raw
            .trim()
            .to_lowercase()
            .replace(',', " ")
            .replace("half an hour", "30m")
            .replace("half hour", "30m")
            .replace("half a minute", "30s")
            .replace("an hour", "1h")
            .replace("a minute", "1m")
            .replace("a second", "1s");
        let joined = DUR_JOINER.replace_all(lower.trim(), " ");
        owned = WS.replace_all(joined.trim(), " ").into_owned();
        owned.as_str()
    } else {
        raw
    };
    let mut total: i64 = 0;
    let mut pos = 0;
    for caps in DUR_PART.captures_iter(s) {
        let m = caps.get(0)?;
        if m.start() != pos {
            return None;
        }
        pos = m.end();
        let n: i64 = caps[1].parse().ok()?;
        let unit: i64 = match caps[2].chars().next()?.to_ascii_lowercase() {
            'h' => 3600,
            'm' => 60,
            _ => 1,
        };
        total = total.checked_add(n.checked_mul(unit)?)?;
        if total > i32::MAX as i64 {
            return None;
        }
    }
    if pos != s.len() || total <= 0 {
        return None;
    }
    Some(total)
}

fn resolve_bare_hour(h: u32, min: u32, ref_h: u32, ref_m: u32) -> u32 {
    let am_h = h % 12;
    let pm_h = am_h + 12;
    let am_key = next_occurrence_key(ref_h, ref_m, am_h, min);
    let pm_key = next_occurrence_key(ref_h, ref_m, pm_h, min);
    if pm_key < am_key {
        pm_h
    } else {
        am_h
    }
}

fn parse_time_parts(raw: &str, ref_hm: Option<(u32, u32)>) -> Option<(u32, u32)> {
    let s = WS.replace_all(raw.trim(), " ").to_lowercase();
    match s.as_str() {
        "noon" => return Some((12, 0)),
        "midnight" => return Some((0, 0)),
        _ => {}
    }
    let caps = TIME_WORDS.captures(&s)?;
    let mut h: u32 = caps[1].parse().ok()?;
    let min: u32 = caps.get(2).map_or(Ok(0), |m| m.as_str().parse()).ok()?;
    if min > 59 {
        return None;
    }
    if let Some(ap) = caps.get(3) {
        if !(1..=12).contains(&h) {
            return None;
        }
        h = (h % 12) + if ap.as_str().starts_with('p') { 12 } else { 0 };
        return Some((h, min));
    }
    if h > 23 {
        return None;
    }
    let explicit_24h = caps[1].len() == 2 && caps[1].starts_with('0');
    if (1..=12).contains(&h) && !explicit_24h {
        let (ref_h, ref_m) = ref_hm?;
        h = resolve_bare_hour(h, min, ref_h, ref_m);
    }
    Some((h, min))
}

fn parse_time_words(raw: &str, now_iso: &str) -> Option<String> {
    let ref_hm = parse_iso_local_datetime(now_iso).map(|(_, _, _, h, m)| (h, m));
    let (h, m) = parse_time_parts(raw, ref_hm)?;
    Some(format!("{h:02}:{m:02}"))
}

#[derive(Clone, Copy)]
enum DayKind {
    Today,
    Tonight,
    Tomorrow,
    Weekday(usize),
}

fn split_day_prefix(s: &str) -> Option<(DayKind, &str)> {
    let s = s.strip_prefix("on ").unwrap_or(s).trim_start();
    let end = s
        .find(|c: char| c.is_whitespace() || c == ',')
        .unwrap_or(s.len());
    let head = &s[..end];
    let kind = match head {
        "today" => DayKind::Today,
        "tonight" => DayKind::Tonight,
        "tomorrow" => DayKind::Tomorrow,
        "sunday" | "sun" => DayKind::Weekday(0),
        "monday" | "mon" => DayKind::Weekday(1),
        "tuesday" | "tue" | "tues" => DayKind::Weekday(2),
        "wednesday" | "wed" => DayKind::Weekday(3),
        "thursday" | "thu" | "thur" | "thurs" => DayKind::Weekday(4),
        "friday" | "fri" => DayKind::Weekday(5),
        "saturday" | "sat" => DayKind::Weekday(6),
        _ => return None,
    };
    let rest = s[end..].trim_start_matches(|c: char| c == ',' || c.is_whitespace());
    let rest = rest.strip_prefix("at ").unwrap_or(rest).trim();
    Some((kind, rest))
}

fn parse_datetime_words(raw: &str, now_iso: &str) -> Option<String> {
    let (now_y, now_m, now_d, now_h, now_min) = parse_iso_local_datetime(now_iso)?;
    let s = WS.replace_all(raw.trim(), " ").to_lowercase();
    if s.is_empty() {
        return None;
    }

    if let Some(rest) = s.strip_prefix("in ") {
        if let Some(caps) = IN_DAYS.captures(rest) {
            let days: i64 = caps.get(1).map_or(Ok(1), |m| m.as_str().parse()).ok()?;
            if days > 365_000 {
                return None;
            }
            let (y, m, d) = add_days(now_y, now_m, now_d, days)?;
            let (hh, mm) = match caps.get(2) {
                Some(t) => {
                    let ref_hm = if days == 0 { (now_h, now_min) } else { (0, 0) };
                    parse_time_parts(t.as_str(), Some(ref_hm))?
                }
                None => (9, 0),
            };
            return Some(format!("{y:04}-{m:02}-{d:02}T{hh:02}:{mm:02}"));
        }
        let secs = parse_duration_secs(rest, true)?;
        let add_mins = (secs / 60).max(1);
        let total_mins = (now_h as i64) * 60 + (now_min as i64) + add_mins;
        let extra_days = total_mins.div_euclid(1440);
        let rem_mins = total_mins.rem_euclid(1440);
        let (y, m, d) = add_days(now_y, now_m, now_d, extra_days)?;
        let hh = (rem_mins / 60) as u32;
        let mm = (rem_mins % 60) as u32;
        return Some(format!("{y:04}-{m:02}-{d:02}T{hh:02}:{mm:02}"));
    }

    if let Some((kind, rest)) = split_day_prefix(&s) {
        let (y, m, d) = match kind {
            DayKind::Today | DayKind::Tonight => (now_y, now_m, now_d),
            DayKind::Tomorrow => add_days(now_y, now_m, now_d, 1)?,
            DayKind::Weekday(target) => {
                let now_dow = prompts::day_of_week(now_y, now_m, now_d) as i32;
                let offset = match (target as i32 - now_dow).rem_euclid(7) {
                    0 => 7,
                    n => n as i64,
                };
                add_days(now_y, now_m, now_d, offset)?
            }
        };
        let (hh, mm) = if rest.is_empty() {
            match kind {
                DayKind::Tonight => (20, 0),
                _ => (9, 0),
            }
        } else {
            let ref_hm = match kind {
                DayKind::Tonight => (18, 0),
                DayKind::Today => (now_h, now_min),
                DayKind::Tomorrow | DayKind::Weekday(_) => (0, 0),
            };
            parse_time_parts(rest, Some(ref_hm))?
        };
        return Some(format!("{y:04}-{m:02}-{d:02}T{hh:02}:{mm:02}"));
    }

    let time_str = s.strip_prefix("at ").unwrap_or(&s).trim();
    let (hh, mm) = parse_time_parts(time_str, Some((now_h, now_min)))?;
    let (y, m, d) = if (hh, mm) <= (now_h, now_min) {
        add_days(now_y, now_m, now_d, 1)?
    } else {
        (now_y, now_m, now_d)
    };
    Some(format!("{y:04}-{m:02}-{d:02}T{hh:02}:{mm:02}"))
}

fn add_days(y: i32, m: u32, d: u32, delta: i64) -> Option<(i32, u32, u32)> {
    let z = days_from_civil(y, m, d).checked_add(delta)?;
    Some(civil_from_days(z))
}

fn days_from_civil(y: i32, m: u32, d: u32) -> i64 {
    let y = y as i64 - i64::from(m <= 2);
    let era = y.div_euclid(400);
    let yoe = y.rem_euclid(400);
    let m = m as i64;
    let doy = (153 * (m + if m > 2 { -3 } else { 9 }) + 2) / 5 + d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146097 + doe - 719468
}

fn civil_from_days(z: i64) -> (i32, u32, u32) {
    let z = z + 719468;
    let era = z.div_euclid(146097);
    let doe = z.rem_euclid(146097);
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = mp + if mp < 10 { 3 } else { -9 };
    let y = y + i64::from(m <= 2);
    (y as i32, m as u32, d as u32)
}

fn next_occurrence_key(now_h: u32, now_m: u32, h: u32, m: u32) -> (u8, u32, u32) {
    let day_offset = if (h, m) > (now_h, now_m) { 0 } else { 1 };
    (day_offset, h, m)
}

#[cfg(test)]
mod tests {
    use super::*;
    use nova_types::{ParamSpec, ParamType};
    use std::collections::HashMap;

    fn param(name: &str, param_type: ParamType, required: bool, enum_values: &[&str]) -> ParamSpec {
        ParamSpec {
            name: name.to_string(),
            param_type,
            description: String::new(),
            required,
            enum_values: enum_values.iter().map(|s| (*s).to_string()).collect(),
        }
    }

    fn spec(name: &str, params: Vec<ParamSpec>) -> ToolSpec {
        ToolSpec {
            name: name.to_string(),
            description: String::new(),
            params,
            direct_reply: false,
            direct_text: false,
        }
    }

    fn make_call(tool: &str, pairs: &[(&str, &str)]) -> ToolCall {
        let mut args = HashMap::with_capacity(pairs.len());
        for (k, v) in pairs {
            args.insert((*k).to_string(), (*v).to_string());
        }
        ToolCall {
            tool: tool.to_string(),
            args,
        }
    }

    #[test]
    fn normalize_when_converts_natural_times_and_keeps_valid_or_unknown() {
        let now = "2026-12-15T10:00";
        let specs = vec![
            spec(
                "set_timer",
                vec![
                    param("seconds", ParamType::Int, true, &[]),
                    param("label", ParamType::String, false, &[]),
                ],
            ),
            spec(
                "set_alarm",
                vec![
                    param("time", ParamType::TimeHhmm, true, &[]),
                    param("label", ParamType::String, false, &[]),
                ],
            ),
            spec(
                "remind",
                vec![
                    param("text", ParamType::String, true, &[]),
                    param("at", ParamType::Datetime, true, &[]),
                ],
            ),
            spec(
                "add_event",
                vec![
                    param("title", ParamType::String, true, &[]),
                    param("start", ParamType::Datetime, true, &[]),
                    param("end", ParamType::Datetime, false, &[]),
                ],
            ),
        ];

        let norm = |tool: &str, pairs: &[(&str, &str)]| -> ToolCall {
            normalize_when(&make_call(tool, pairs), &specs, now)
        };

        assert_eq!(
            norm("remind", &[("text", "dentist"), ("at", "tomorrow 9am")]).args["at"],
            "2026-12-16T09:00"
        );
        assert_eq!(
            norm("add_event", &[("title", "sync"), ("start", "friday 5pm")]).args["start"],
            "2026-12-18T17:00"
        );
        assert_eq!(
            norm("remind", &[("text", "call"), ("at", "in 2 hours")]).args["at"],
            "2026-12-15T12:00"
        );
        assert_eq!(
            norm("set_alarm", &[("time", "7:30 pm")]).args["time"],
            "19:30"
        );
        assert_eq!(
            norm("set_timer", &[("seconds", "1h 30m")]).args["seconds"],
            "5400"
        );
        assert_eq!(
            norm("set_alarm", &[("time", "banana")]).args["time"],
            "banana"
        );

        assert_eq!(norm("set_alarm", &[("time", "7")]).args["time"], "19:00");
        assert_eq!(norm("set_alarm", &[("time", "7am")]).args["time"], "07:00");
        assert_eq!(
            norm("set_alarm", &[("time", "19:30")]).args["time"],
            "19:30"
        );
        assert_eq!(norm("set_alarm", &[("time", "7.30")]).args["time"], "19:30");
        assert_eq!(norm("set_alarm", &[("time", "noon")]).args["time"], "12:00");
        assert_eq!(
            norm("set_alarm", &[("time", "midnight")]).args["time"],
            "00:00"
        );

        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "today")]).args["at"],
            "2026-12-15T09:00"
        );
        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "tonight")]).args["at"],
            "2026-12-15T20:00"
        );
        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "tonight 8")]).args["at"],
            "2026-12-15T20:00"
        );
        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "tuesday 9am")]).args["at"],
            "2026-12-22T09:00"
        );
        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "in 2 days")]).args["at"],
            "2026-12-17T09:00"
        );
        assert_eq!(
            norm("remind", &[("text", "x"), ("at", "2026-12-20T14:00")]).args["at"],
            "2026-12-20T14:00"
        );

        assert_eq!(
            norm("set_timer", &[("seconds", "5 minutes")]).args["seconds"],
            "300"
        );
        assert_eq!(
            norm("set_timer", &[("seconds", "90 seconds")]).args["seconds"],
            "90"
        );
        assert_eq!(
            norm("set_timer", &[("seconds", "half an hour")]).args["seconds"],
            "1800"
        );
        assert_eq!(
            norm("set_timer", &[("seconds", "an hour")]).args["seconds"],
            "3600"
        );
        assert_eq!(
            norm("set_timer", &[("seconds", "300")]).args["seconds"],
            "300"
        );
    }
}
