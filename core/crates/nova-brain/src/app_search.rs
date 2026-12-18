use std::cmp::Ordering;

use nova_types::{AppSearchHit, AppSearchItem};

pub const EXACT: i32 = 0;
pub const PREFIX: i32 = 1;
pub const WORD_PREFIX: i32 = 2;
pub const CONTAINS: i32 = 3;
pub const SUBSEQUENCE: i32 = 4;

/// Lowercase, strip accents, non-alphanumerics to a single space, trimmed.
pub fn normalize(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut pending_space = false;
    for ch in s.chars() {
        if is_combining_mark(ch) {
            continue;
        }
        let base = strip_latin_accent(ch);
        if base.is_alphanumeric() {
            if pending_space && !out.is_empty() {
                out.push(' ');
            }
            pending_space = false;
            for lc in base.to_lowercase() {
                out.push(lc);
            }
        } else {
            pending_space = true;
        }
    }
    out
}

pub fn filter(query: &str, apps: &[AppSearchItem]) -> Vec<AppSearchHit> {
    let q = normalize(query);
    if q.is_empty() {
        return Vec::new();
    }
    let mut hits: Vec<(&AppSearchItem, i32)> = apps
        .iter()
        .filter_map(|app| {
            let tier = tier_of(&q, &app.search_key);
            (tier >= 0).then_some((app, tier))
        })
        .collect();

    hits.sort_by(|(a, ta), (b, tb)| {
        ta.cmp(tb)
            .then_with(|| a.is_work.cmp(&b.is_work))
            .then_with(|| cmp_case_insensitive(&a.label, &b.label))
    });

    hits.into_iter()
        .map(|(app, tier)| AppSearchHit {
            id: app.id.clone(),
            label: app.label.clone(),
            tier,
        })
        .collect()
}

fn cmp_case_insensitive(a: &str, b: &str) -> Ordering {
    let mut ia = a.chars().flat_map(char::to_lowercase);
    let mut ib = b.chars().flat_map(char::to_lowercase);
    loop {
        match (ia.next(), ib.next()) {
            (Some(ca), Some(cb)) => match ca.cmp(&cb) {
                Ordering::Equal => continue,
                non_eq => return non_eq,
            },
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
            (None, None) => return Ordering::Equal,
        }
    }
}

fn tier_of(q: &str, key: &str) -> i32 {
    if key == q {
        return EXACT;
    }
    if key.starts_with(q) {
        return PREFIX;
    }
    let mut start = 0;
    let mut contains = false;
    while let Some(rel) = key[start..].find(q) {
        let idx = start + rel;
        if idx > 0 && key.as_bytes()[idx - 1] == b' ' {
            return WORD_PREFIX;
        }
        contains = true;
        start = idx + 1;
        while start < key.len() && !key.is_char_boundary(start) {
            start += 1;
        }
    }
    if contains {
        return CONTAINS;
    }
    let mut q_chars = q.chars().peekable();
    for c in key.chars() {
        if q_chars.peek() == Some(&c) {
            q_chars.next();
            if q_chars.peek().is_none() {
                return SUBSEQUENCE;
            }
        }
    }
    -1
}

fn is_combining_mark(ch: char) -> bool {
    matches!(ch, '\u{0300}'..='\u{036F}' | '\u{1AB0}'..='\u{1AFF}' | '\u{1DC0}'..='\u{1DFF}' | '\u{20D0}'..='\u{20FF}' | '\u{FE20}'..='\u{FE2F}')
}

fn strip_latin_accent(ch: char) -> char {
    match ch {
        'À'..='Å' => 'A',
        'à'..='å' => 'a',
        'Ç' => 'C',
        'ç' => 'c',
        'È'..='Ë' => 'E',
        'è'..='ë' => 'e',
        'Ì'..='Ï' => 'I',
        'ì'..='ï' => 'i',
        'Ñ' => 'N',
        'ñ' => 'n',
        'Ò'..='Ö' | 'Ø' => 'O',
        'ò'..='ö' | 'ø' => 'o',
        'Ù'..='Ü' => 'U',
        'ù'..='ü' => 'u',
        'Ý' | 'Ÿ' => 'Y',
        'ý' | 'ÿ' => 'y',
        'Ā' | 'Ă' | 'Ą' => 'A',
        'ā' | 'ă' | 'ą' => 'a',
        'Ć' | 'Ĉ' | 'Ċ' | 'Č' => 'C',
        'ć' | 'ĉ' | 'ċ' | 'č' => 'c',
        'Ď' | 'Đ' => 'D',
        'ď' | 'đ' => 'd',
        'Ē' | 'Ĕ' | 'Ė' | 'Ę' | 'Ě' => 'E',
        'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' => 'e',
        'Ĝ' | 'Ğ' | 'Ġ' | 'Ģ' => 'G',
        'ĝ' | 'ğ' | 'ġ' | 'ģ' => 'g',
        'Ĥ' | 'Ħ' => 'H',
        'ĥ' | 'ħ' => 'h',
        'Ĩ' | 'Ī' | 'Ĭ' | 'Į' | 'İ' => 'I',
        'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' => 'i',
        'Ĵ' => 'J',
        'ĵ' => 'j',
        'Ķ' => 'K',
        'ķ' => 'k',
        'Ĺ' | 'Ļ' | 'Ľ' | 'Ŀ' | 'Ł' => 'L',
        'ĺ' | 'ļ' | 'ľ' | 'ŀ' | 'ł' => 'l',
        'Ń' | 'Ņ' | 'Ň' => 'N',
        'ń' | 'ņ' | 'ň' => 'n',
        'Ō' | 'Ŏ' | 'Ő' => 'O',
        'ō' | 'ŏ' | 'ő' => 'o',
        'Ŕ' | 'Ŗ' | 'Ř' => 'R',
        'ŕ' | 'ŗ' | 'ř' => 'r',
        'Ś' | 'Ŝ' | 'Ş' | 'Š' => 'S',
        'ś' | 'ŝ' | 'ş' | 'š' => 's',
        'Ţ' | 'Ť' | 'Ŧ' => 'T',
        'ţ' | 'ť' | 'ŧ' => 't',
        'Ũ' | 'Ū' | 'Ŭ' | 'Ů' | 'Ű' | 'Ų' => 'U',
        'ũ' | 'ū' | 'ŭ' | 'ů' | 'ű' | 'ų' => 'u',
        'Ŵ' => 'W',
        'ŵ' => 'w',
        'Ŷ' => 'Y',
        'ŷ' => 'y',
        'Ź' | 'Ż' | 'Ž' => 'Z',
        'ź' | 'ż' | 'ž' => 'z',
        _ => ch,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn app(label: &str, work: bool) -> AppSearchItem {
        let pkg: String = label
            .to_lowercase()
            .chars()
            .filter(|c| c.is_alphanumeric())
            .collect();
        AppSearchItem {
            id: format!("pkg.{pkg}/Main#{}", if work { 10 } else { 0 }),
            label: label.to_string(),
            search_key: normalize(label),
            is_work: work,
        }
    }

    #[test]
    fn normalize_rules() {
        assert_eq!("cafe coffee", normalize("  Café---Coffee!! "));
        assert_eq!("a b", normalize("A    B"));
        assert_eq!("", normalize("  !! "));
    }

    #[test]
    fn prefix_beats_contains() {
        let apps = vec![
            app("Spotify", false),
            app("Maps", false),
            app("Spark", false),
            app("Wasp", false),
        ];
        let r = filter("sp", &apps);
        let labels: Vec<&str> = r.iter().map(|m| m.label.as_str()).collect();
        let tiers: Vec<i32> = r.iter().map(|m| m.tier).collect();
        assert_eq!(vec!["Spark", "Spotify", "Wasp"], labels);
        assert_eq!(vec![1, 1, 3], tiers);
        assert!(!r.iter().any(|m| m.label == "Maps"));
    }

    #[test]
    fn ranks_tiers() {
        let apps = vec![
            app("Calculator", false),
            app("Google Calendar", false),
            app("Cal AI", false),
            app("Local", false),
        ];
        let r = filter("cal", &apps);
        let labels: Vec<&str> = r.iter().map(|m| m.label.as_str()).collect();
        let tiers: Vec<i32> = r.iter().map(|m| m.tier).collect();
        assert_eq!(
            vec!["Cal AI", "Calculator", "Google Calendar", "Local"],
            labels
        );
        assert_eq!(vec![1, 1, 2, 3], tiers);
    }

    #[test]
    fn exact_is_tier_zero() {
        let r = filter("Maps", &[app("Maps Go", false), app("Maps", false)]);
        let labels: Vec<&str> = r.iter().map(|m| m.label.as_str()).collect();
        let tiers: Vec<i32> = r.iter().map(|m| m.tier).collect();
        assert_eq!(vec!["Maps", "Maps Go"], labels);
        assert_eq!(vec![0, 1], tiers);
    }

    #[test]
    fn subsequence_matches() {
        let apps = vec![app("Maps", false), app("WhatsApp", false)];
        let r = filter("wtsp", &apps);
        assert_eq!(1, r.len());
        assert_eq!("WhatsApp", r[0].label);
        assert_eq!(4, r[0].tier);
    }

    #[test]
    fn accents_ignored() {
        let apps = vec![app("Maps", false), app("Café Coffee", false)];
        assert_eq!("Café Coffee", filter("cafe", &apps)[0].label);
        assert_eq!("Café Coffee", filter("CAFÉ", &apps)[0].label);
    }

    #[test]
    fn duplicate_label_personal_first() {
        let apps = vec![
            AppSearchItem {
                id: "com.google.android.gm/Main#10".to_string(),
                label: "Gmail".to_string(),
                search_key: normalize("Gmail"),
                is_work: true,
            },
            AppSearchItem {
                id: "com.google.android.gm/Main#0".to_string(),
                label: "Gmail".to_string(),
                search_key: normalize("Gmail"),
                is_work: false,
            },
        ];
        let r = filter("gmail", &apps);
        assert_eq!(2, r.len());
        assert_eq!("com.google.android.gm/Main#0", r[0].id);
        assert_eq!("com.google.android.gm/Main#10", r[1].id);
    }

    #[test]
    fn blank_query_empty() {
        let apps = vec![app("Maps", false)];
        assert!(filter("  ", &apps).is_empty());
        assert!(filter("", &apps).is_empty());
        assert!(filter("!!", &apps).is_empty());
    }

    #[test]
    fn no_match_empty() {
        assert!(filter("zzz", &[app("Maps", false)]).is_empty());
    }
}
