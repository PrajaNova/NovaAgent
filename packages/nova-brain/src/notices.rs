//! Notification grouping and reply-suggestion context. Pure text, no state.

use nova_types::NoticeItem;

const MAX_APP_LINES: usize = 5;
const CHAT_TEXTS: usize = 5;

struct AppGroup<'a> {
    app: &'a str,
    count: usize,
    repliable: bool,
    people: Vec<(&'a str, usize)>,
}

/// Summary of `items` (newest first), one line per app.
pub fn summary(items: &[NoticeItem]) -> String {
    if items.is_empty() {
        return "No new notifications.".to_string();
    }
    let mut groups: Vec<AppGroup> = Vec::new();
    for it in items {
        let idx = match groups.iter().position(|g| g.app == it.app) {
            Some(i) => i,
            None => {
                groups.push(AppGroup {
                    app: &it.app,
                    count: 0,
                    repliable: false,
                    people: Vec::new(),
                });
                groups.len() - 1
            }
        };
        let g = &mut groups[idx];
        g.count += 1;
        g.repliable |= it.can_reply;
        match g.people.iter_mut().find(|(t, _)| *t == it.title) {
            Some((_, n)) => *n += 1,
            None => g.people.push((&it.title, 1)),
        }
    }
    let lines: Vec<String> = groups
        .iter()
        .map(|g| {
            if g.repliable {
                let people: Vec<String> = g
                    .people
                    .iter()
                    .map(|(t, n)| format!("{n} from {t}"))
                    .collect();
                format!("{}: {}", g.app, people.join(", "))
            } else {
                format!("{}: {}", g.app, g.count)
            }
        })
        .collect();
    let mut out = if items.len() == 1 {
        "1 new notification:".to_string()
    } else {
        format!("{} new notifications:", items.len())
    };
    if groups.len() > MAX_APP_LINES {
        let keep = MAX_APP_LINES - 1;
        for l in &lines[..keep] {
            out.push('\n');
            out.push_str(l);
        }
        let rest = &groups[keep..];
        let m: usize = rest.iter().map(|g| g.count).sum();
        out.push_str(&format!("\n{m} more from {} other apps", rest.len()));
    } else {
        for l in &lines {
            out.push('\n');
            out.push_str(l);
        }
    }
    out
}

/// Context for writing reply options to the chat of notification `target_id`.
pub fn suggest_context(items: &[NoticeItem], target_id: u32) -> Option<String> {
    let target = items.iter().find(|i| i.id == target_id)?;
    let chat: Vec<&NoticeItem> = items
        .iter()
        .filter(|i| i.app == target.app && i.title == target.title)
        .collect();
    let mut picked: Vec<&NoticeItem> = chat.iter().copied().take(CHAT_TEXTS).collect();
    if !picked.iter().any(|i| i.id == target.id) {
        picked.truncate(CHAT_TEXTS - 1);
        picked.push(target);
    }
    // items are newest first, so reversing prints oldest first
    let texts: Vec<&str> = picked.iter().rev().map(|i| i.text.as_str()).collect();
    let mut out = format!(
        "Chat: {} ({}), reply id {}",
        target.title, target.app, target.id
    );
    for t in texts {
        out.push_str("\n- ");
        out.push_str(t);
    }
    out.push_str(&format!(
        "\nWrite 3 short replies the user could send, numbered 1 to 3, one option per line, starting with its number, each under 12 words. Do not send anything yet: when the user picks one (\"send 2\"), call notifications with action reply, id {} and that reply's text.",
        target.id
    ));
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(id: u32, app: &str, title: &str, text: &str, can_reply: bool) -> NoticeItem {
        NoticeItem {
            id,
            app: app.into(),
            title: title.into(),
            text: text.into(),
            posted_ms: 1000 - id as i64,
            can_reply,
        }
    }

    #[test]
    fn summary_empty() {
        assert_eq!(summary(&[]), "No new notifications.");
    }

    #[test]
    fn summary_groups_people_first() {
        let items = vec![
            n(1, "WhatsApp", "Mom", "a", true),
            n(2, "Gmail", "Boss", "b", false),
            n(3, "WhatsApp", "Ravi", "c", true),
            n(4, "Gmail", "Boss", "d", false),
            n(5, "WhatsApp", "Mom", "e", true),
            n(6, "Gmail", "HR", "f", false),
        ];
        assert_eq!(
            summary(&items),
            "6 new notifications:\nWhatsApp: 2 from Mom, 1 from Ravi\nGmail: 3"
        );
    }

    #[test]
    fn summary_same_person_two_apps() {
        let items = vec![
            n(1, "WhatsApp", "Mom", "a", true),
            n(2, "Messages", "Mom", "b", true),
        ];
        assert_eq!(
            summary(&items),
            "2 new notifications:\nWhatsApp: 1 from Mom\nMessages: 1 from Mom"
        );
    }

    #[test]
    fn summary_caps_at_five_lines() {
        let mut items: Vec<NoticeItem> = (1..=7)
            .map(|i| n(i, &format!("App{i}"), "t", "x", false))
            .collect();
        items.push(n(8, "App6", "t", "x", false));
        let s = summary(&items);
        let lines: Vec<&str> = s.lines().collect();
        assert_eq!(lines.len(), 6);
        assert_eq!(lines[0], "8 new notifications:");
        assert_eq!(lines[4], "App4: 1");
        assert_eq!(lines[5], "4 more from 3 other apps");
    }

    #[test]
    fn suggest_context_last_five_oldest_first() {
        // newest first: id 1 is newest
        let items: Vec<NoticeItem> = (1..=7)
            .map(|i| n(i, "WhatsApp", "Mom", &format!("m{i}"), true))
            .collect();
        let s = suggest_context(&items, 1).unwrap();
        assert_eq!(
            s,
            "Chat: Mom (WhatsApp), reply id 1\n- m5\n- m4\n- m3\n- m2\n- m1\nWrite 3 short replies the user could send, numbered 1 to 3, one option per line, starting with its number, each under 12 words. Do not send anything yet: when the user picks one (\"send 2\"), call notifications with action reply, id 1 and that reply's text."
        );
    }

    #[test]
    fn suggest_context_other_chats_excluded() {
        let items = vec![
            n(12, "WhatsApp", "Mom", "call me when free", true),
            n(11, "WhatsApp", "Ravi", "hi", true),
            n(10, "Messages", "Mom", "sms", true),
            n(9, "WhatsApp", "Mom", "are you free?", true),
        ];
        assert_eq!(
            suggest_context(&items, 12).unwrap(),
            "Chat: Mom (WhatsApp), reply id 12\n- are you free?\n- call me when free\nWrite 3 short replies the user could send, numbered 1 to 3, one option per line, starting with its number, each under 12 words. Do not send anything yet: when the user picks one (\"send 2\"), call notifications with action reply, id 12 and that reply's text."
        );
    }

    #[test]
    fn summary_single_notification() {
        assert_eq!(
            summary(&[n(1, "Gmail", "x", "y", false)]),
            "1 new notification:\nGmail: 1"
        );
    }

    #[test]
    fn suggest_context_keeps_old_target() {
        let items: Vec<NoticeItem> = (1..=7)
            .map(|i| n(i, "WhatsApp", "Mom", &format!("m{i}"), true))
            .collect();
        let s = suggest_context(&items, 7).unwrap();
        assert_eq!(
            s,
            "Chat: Mom (WhatsApp), reply id 7\n- m7\n- m4\n- m3\n- m2\n- m1\nWrite 3 short replies the user could send, numbered 1 to 3, one option per line, starting with its number, each under 12 words. Do not send anything yet: when the user picks one (\"send 2\"), call notifications with action reply, id 7 and that reply's text."
        );
    }

    #[test]
    fn suggest_context_asks_for_one_option_per_line() {
        let s = suggest_context(&[n(1, "A", "B", "c", true)], 1).unwrap();
        assert!(
            s.contains("one option per line, starting with its number"),
            "{s}"
        );
    }

    #[test]
    fn suggest_context_unknown_id_is_none() {
        assert_eq!(suggest_context(&[n(1, "A", "B", "c", true)], 99), None);
    }
}
