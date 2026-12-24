//! Rules NovaAgent runs by itself (`docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`): checks the
//! flat `schedule` tool arguments, and writes the plain text shown on the card and in the Schedule list. Shared
//! by Android and the Mac so both say and check the same thing.

use std::collections::BTreeMap;

use crate::tool_specs::SCHEDULE_DAYS;

/// A checked rule, ready to save. Empty strings mean "not set".
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RuleDraft {
    pub request: String,
    pub time: String,
    pub days: String,
    pub trigger: String,
    pub contact: String,
    pub app: String,
    pub window_from: String,
    pub window_to: String,
    pub action: String,
    pub text: String,
    pub note: String,
    pub deliver: String,
    pub mode: String,
}

const DAY_NAMES: [&str; 7] = [
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
];

fn arg(args: &BTreeMap<String, String>, key: &str) -> String {
    args.get(key)
        .map(|v| v.trim().to_string())
        .unwrap_or_default()
}

/// "7:05" or "07:05" -> "07:05"; anything else -> None.
fn hhmm(v: &str) -> Option<String> {
    let (h, m) = v.trim().split_once(':')?;
    let h: u32 = h.parse().ok()?;
    let m: u32 = m.parse().ok()?;
    (h < 24 && m < 60).then(|| format!("{h:02}:{m:02}"))
}

fn days_ok(days: &str) -> bool {
    SCHEDULE_DAYS.contains(&days)
        || days
            .split(',')
            .all(|d| DAY_NAMES.contains(&d.trim().to_ascii_lowercase().as_str()))
}

/// Checks the `schedule_task` tool's arguments. The error is one short question the model passes on to the user.
pub fn rule_from_args(args: &BTreeMap<String, String>) -> Result<RuleDraft, String> {
    let mut d = RuleDraft {
        request: arg(args, "request"),
        time: arg(args, "time"),
        days: arg(args, "days").to_ascii_lowercase(),
        trigger: arg(args, "trigger").to_ascii_lowercase(),
        contact: arg(args, "contact"),
        app: arg(args, "app").to_ascii_lowercase(),
        window_from: arg(args, "window_from"),
        window_to: arg(args, "window_to"),
        action: arg(args, "action").to_ascii_lowercase(),
        text: arg(args, "text"),
        note: arg(args, "note"),
        deliver: arg(args, "deliver"),
        mode: arg(args, "mode").to_ascii_lowercase(),
    };

    if d.trigger.is_empty() {
        d.trigger = if !d.time.is_empty() {
            "time".into()
        } else if !d.contact.is_empty() {
            "message".into()
        } else {
            return Err("What time, or whose message, should start it?".into());
        };
    }
    match d.trigger.as_str() {
        "time" => {
            if d.time.is_empty() {
                return Err("What time?".into());
            }
            d.time = hhmm(&d.time).ok_or("Please give the time like 22:00.")?;
            if d.days.is_empty() {
                d.days = "daily".into();
            }
            if !days_ok(&d.days) {
                return Err("Which days: every day, weekdays or weekends?".into());
            }
        }
        "message" => {
            if d.contact.is_empty() {
                return Err("Whose messages should start it?".into());
            }
            if d.app.is_empty() {
                d.app = "whatsapp".into();
            }
            if d.app != "whatsapp" {
                return Err("I can only watch WhatsApp messages for now.".into());
            }
            d.time.clear();
            d.days.clear();
        }
        _ => return Err("Should it start at a time, or when someone messages?".into()),
    }

    match (d.window_from.is_empty(), d.window_to.is_empty()) {
        (true, true) => {}
        (false, false) => {
            d.window_from = hhmm(&d.window_from).ok_or("Please give times like 22:00.")?;
            d.window_to = hhmm(&d.window_to).ok_or("Please give times like 22:00.")?;
        }
        _ => return Err("From what time to what time?".into()),
    }

    if d.action.is_empty() {
        d.action = match d.trigger.as_str() {
            "message" if !d.note.is_empty() => "write_reply",
            "message" => "send_text",
            _ if !d.request.is_empty() => "agent",
            _ => "send_text",
        }
        .into();
    }
    match d.action.as_str() {
        "send_text" => {
            if d.text.is_empty() {
                return Err("What should I send?".into());
            }
            if d.trigger == "time" && d.contact.is_empty() {
                return Err("Who should I send it to?".into());
            }
            if d.app.is_empty() {
                d.app = "whatsapp".into();
            }
        }
        "write_reply" => {
            if d.trigger != "message" {
                return Err("I can only write a reply when someone messages.".into());
            }
            if d.note.is_empty() {
                return Err("What should the reply say?".into());
            }
        }
        "agent" => {
            if d.request.is_empty() {
                return Err("What should I do each time?".into());
            }
        }
        _ => {
            return Err(
                "Should I send the same words, write a reply, or do a task each time?".into(),
            )
        }
    }

    if d.deliver.is_empty()
        || d.deliver.eq_ignore_ascii_case("notify")
        || d.deliver.eq_ignore_ascii_case("me")
    {
        d.deliver = "notify".into();
    }
    if d.mode != "ask_me" {
        d.mode = "auto".into();
    }
    Ok(d)
}

fn app_name(app: &str) -> &str {
    match app {
        "" | "whatsapp" => "WhatsApp",
        other => other,
    }
}

fn when_text(time: &str, days: &str) -> String {
    let prefix = match days {
        "daily" => "Every day".to_string(),
        "weekdays" => "Weekdays".to_string(),
        "weekends" => "Weekends".to_string(),
        other => {
            let names: Vec<String> = other
                .split(',')
                .map(|d| {
                    let d = d.trim();
                    let mut c = d.chars();
                    c.next()
                        .map(|f| f.to_uppercase().collect::<String>() + c.as_str())
                        .unwrap_or_default()
                })
                .collect();
            if names.len() == 1 {
                format!("Every {}", names[0])
            } else {
                names.join(", ")
            }
        }
    };
    format!("{prefix} at {time}")
}

/// The rule in plain words, for the confirm card and the Schedule list.
pub fn describe_rule(d: &RuleDraft) -> String {
    let start = if d.trigger == "message" {
        let window = if d.window_from.is_empty() {
            String::new()
        } else {
            format!(" ({}–{})", d.window_from, d.window_to)
        };
        format!(
            "When {} messages on {}{window}",
            d.contact,
            app_name(&d.app)
        )
    } else {
        when_text(&d.time, &d.days)
    };
    let what = match d.action.as_str() {
        "write_reply" => format!("Write a reply: {}", d.note),
        "send_text" if d.trigger == "message" => format!("Reply: \"{}\"", d.text),
        "send_text" => format!("{} {}: \"{}\"", app_name(&d.app), d.contact, d.text),
        _ => {
            let to = if d.deliver == "notify" {
                "notification".to_string()
            } else {
                format!("WhatsApp {}", d.deliver)
            };
            format!("Agent: {} → {to}", d.request)
        }
    };
    let ask = if d.mode == "ask_me" {
        " · Ask me first"
    } else {
        ""
    };
    format!("{start} · {what}{ask}")
}

/// True when `hhmm` is inside the window `from`–`to` (which may cross midnight); an empty window is always open.
pub fn in_window(from: &str, to: &str, hhmm_now: &str) -> bool {
    if from.is_empty() || to.is_empty() {
        return true;
    }
    let (Some(f), Some(t), Some(n)) = (hhmm(from), hhmm(to), hhmm(hhmm_now)) else {
        return true;
    };
    if f <= t {
        f <= n && n < t
    } else {
        n >= f || n < t
    }
}

/// The policy key of the one outward action this rule may run, or None when it only notifies the user.
pub fn saved_action_key(d: &RuleDraft) -> Option<String> {
    match (d.action.as_str(), d.trigger.as_str()) {
        ("send_text" | "write_reply", "message") => Some("notifications.reply".into()),
        ("send_text", _) => Some("whatsapp.send".into()),
        ("agent", _) if d.deliver != "notify" => Some("whatsapp.send".into()),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
        pairs
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect()
    }

    #[test]
    fn time_send_text_needs_contact_and_text() {
        assert_eq!(
            rule_from_args(&args(&[("time", "22:00"), ("contact", "Mom")])),
            Err("What should I send?".into())
        );
        assert_eq!(
            rule_from_args(&args(&[("time", "22:00"), ("text", "Goodnight")])),
            Err("Who should I send it to?".into())
        );
        let d = rule_from_args(&args(&[
            ("time", "22:00"),
            ("contact", "Mom"),
            ("text", "Goodnight Mom ❤️"),
        ]))
        .unwrap();
        assert_eq!(
            (
                d.trigger.as_str(),
                d.action.as_str(),
                d.days.as_str(),
                d.app.as_str()
            ),
            ("time", "send_text", "daily", "whatsapp")
        );
    }

    #[test]
    fn message_with_note_defaults_to_write_reply() {
        let d = rule_from_args(&args(&[
            ("contact", "Mom"),
            ("note", "tell her I'm asleep"),
        ]))
        .unwrap();
        assert_eq!(d.trigger, "message");
        assert_eq!(d.action, "write_reply");
        assert_eq!(d.app, "whatsapp");
        assert_eq!(d.mode, "auto");
    }

    #[test]
    fn write_reply_needs_message_trigger() {
        assert_eq!(
            rule_from_args(&args(&[
                ("trigger", "time"),
                ("time", "07:00"),
                ("action", "write_reply"),
                ("note", "x")
            ])),
            Err("I can only write a reply when someone messages.".into())
        );
    }

    #[test]
    fn window_both_or_neither() {
        assert_eq!(
            rule_from_args(&args(&[
                ("contact", "Mom"),
                ("text", "hi"),
                ("window_from", "22:00")
            ])),
            Err("From what time to what time?".into())
        );
        let d = rule_from_args(&args(&[
            ("contact", "Mom"),
            ("text", "hi"),
            ("window_from", "22:00"),
            ("window_to", "8:00"),
        ]))
        .unwrap();
        assert_eq!(d.window_to, "08:00");
    }

    #[test]
    fn window_crosses_midnight() {
        assert!(in_window("22:00", "08:00", "23:30"));
        assert!(in_window("22:00", "08:00", "07:59"));
        assert!(!in_window("22:00", "08:00", "08:00"));
        assert!(!in_window("22:00", "08:00", "21:59"));
        assert!(in_window("09:00", "17:00", "12:00"));
        assert!(!in_window("09:00", "17:00", "17:00"));
        assert!(in_window("", "", "03:00"));
    }

    #[test]
    fn other_apps_and_bad_times_refused() {
        assert_eq!(
            rule_from_args(&args(&[
                ("contact", "Mom"),
                ("app", "telegram"),
                ("text", "hi")
            ])),
            Err("I can only watch WhatsApp messages for now.".into())
        );
        assert_eq!(
            rule_from_args(&args(&[("time", "25:00"), ("request", "news")])),
            Err("Please give the time like 22:00.".into())
        );
        assert_eq!(
            rule_from_args(&args(&[("request", "news")])),
            Err("What time, or whose message, should start it?".into())
        );
    }

    #[test]
    fn describe_examples() {
        let send = rule_from_args(&args(&[
            ("time", "22:00"),
            ("contact", "Mom"),
            ("text", "Goodnight Mom ❤️"),
        ]))
        .unwrap();
        assert_eq!(
            describe_rule(&send),
            "Every day at 22:00 · WhatsApp Mom: \"Goodnight Mom ❤️\""
        );
        let reply = rule_from_args(&args(&[
            ("contact", "Mom"),
            ("note", "tell her I'm asleep"),
            ("window_from", "22:00"),
            ("window_to", "08:00"),
        ]))
        .unwrap();
        assert_eq!(
            describe_rule(&reply),
            "When Mom messages on WhatsApp (22:00–08:00) · Write a reply: tell her I'm asleep"
        );
        let news = rule_from_args(&args(&[
            ("time", "07:00"),
            ("days", "weekdays"),
            ("request", "give me work news"),
            ("mode", "ask_me"),
        ]))
        .unwrap();
        assert_eq!(
            describe_rule(&news),
            "Weekdays at 07:00 · Agent: give me work news → notification · Ask me first"
        );
    }

    #[test]
    fn action_keys() {
        let k = |pairs: &[(&str, &str)]| saved_action_key(&rule_from_args(&args(pairs)).unwrap());
        assert_eq!(
            k(&[("time", "22:00"), ("contact", "Mom"), ("text", "x")]),
            Some("whatsapp.send".into())
        );
        assert_eq!(
            k(&[("contact", "Mom"), ("note", "x")]),
            Some("notifications.reply".into())
        );
        assert_eq!(
            k(&[("contact", "Mom"), ("text", "x")]),
            Some("notifications.reply".into())
        );
        assert_eq!(k(&[("time", "07:00"), ("request", "news")]), None);
        assert_eq!(
            k(&[("time", "07:00"), ("request", "news"), ("deliver", "Boss")]),
            Some("whatsapp.send".into())
        );
    }
}
