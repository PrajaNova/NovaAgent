use std::collections::{HashMap, HashSet};
use std::sync::{Mutex, OnceLock};

use nova_types::Skill;
use regex::Regex;

/// Maximum body length in characters for a valid skill.
pub const MAX_BODY_CHARS: usize = 1_200;

/// Maximum number of skills activated for a single user request.
pub const MAX_ACTIVE_SKILLS: usize = 2;

/// Parses `---` / `key: value` lines / `---` followed by the body.
/// Returns `None` when malformed, the id is invalid, the description is empty,
/// or the body is empty or over `MAX_BODY_CHARS`. Unknown tool names are dropped.
pub fn parse_skill(id: &str, text: &str, known_tools: &HashSet<String>) -> Option<Skill> {
    if id.is_empty()
        || !id
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
    {
        return None;
    }

    let lines: Vec<&str> = text.trim().lines().collect();
    if lines.first().map(|l| l.trim()) != Some("---") {
        return None;
    }

    let end = lines[1..].iter().position(|l| l.trim() == "---")?;
    let mut front = HashMap::new();
    for line in &lines[1..1 + end] {
        if let Some((k, v)) = line.split_once(':') {
            front.insert(k.trim(), v.trim());
        }
    }

    let body = lines[end + 2..].join("\n").trim().to_string();
    let description = front.get("description").copied().unwrap_or("");
    if description.is_empty() || body.is_empty() || body.chars().count() > MAX_BODY_CHARS {
        return None;
    }

    let tools = front
        .get("tools")
        .copied()
        .unwrap_or("")
        .split(',')
        .map(str::trim)
        .filter(|t| known_tools.contains(*t))
        .map(str::to_string)
        .collect();

    let triggers = front
        .get("triggers")
        .copied()
        .unwrap_or("")
        .split(',')
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    let name = front
        .get("name")
        .copied()
        .filter(|s| !s.is_empty())
        .unwrap_or(id)
        .to_string();

    Some(Skill {
        id: id.to_string(),
        name,
        description: description.to_string(),
        tools,
        body,
        triggers,
    })
}

fn trigger_regex(trigger: &str) -> Option<Regex> {
    static CACHE: OnceLock<Mutex<HashMap<String, Regex>>> = OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    let mut guard = match cache.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    if let Some(re) = guard.get(trigger) {
        return Some(re.clone());
    }
    let pattern = format!(r"\b{}\b", regex::escape(trigger));
    let re = Regex::new(&pattern).ok()?;
    guard.insert(trigger.to_string(), re.clone());
    Some(re)
}

/// Returns up to `MAX_ACTIVE_SKILLS` skills whose trigger appears in `text` as a whole word or phrase (any case), ordered by earliest matching trigger position in `text` (ties in catalog order). Drops `web` when another matched skill's own name appears in `text`.
pub fn for_request<'a>(skills: &'a [Skill], text: &str) -> Vec<&'a Skill> {
    let t = text.to_lowercase();
    let mut matched: Vec<(usize, usize, &'a Skill)> = skills
        .iter()
        .enumerate()
        .filter_map(|(idx, s)| {
            let earliest = s
                .triggers
                .iter()
                .filter_map(|trigger| {
                    trigger_regex(trigger).and_then(|re| re.find(&t).map(|m| m.start()))
                })
                .min()?;
            Some((earliest, idx, s))
        })
        .collect();
    if matched.iter().any(|(_, _, s)| {
        s.id != "web" && trigger_regex(&s.name.to_lowercase()).is_some_and(|re| re.is_match(&t))
    }) {
        matched.retain(|(_, _, s)| s.id != "web");
    }
    matched.sort_by_key(|&(pos, idx, _)| (pos, idx));
    matched
        .into_iter()
        .take(MAX_ACTIVE_SKILLS)
        .map(|(_, _, s)| s)
        .collect()
}

/// Formats one line per skill, `- <id>: <description>`; empty when there are no skills.
pub fn index(skills: &[Skill]) -> String {
    skills
        .iter()
        .map(|s| format!("- {}: {}", s.id, s.description))
        .collect::<Vec<_>>()
        .join("\n")
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::PathBuf;

    use crate::tool_specs::all_specs;

    use super::*;

    fn known() -> HashSet<String> {
        ["find_files", "open_file", "device_info"]
            .into_iter()
            .map(str::to_string)
            .collect()
    }

    fn md(description: &str, tools: &str, body: &str) -> String {
        format!("---\nname: Find my file\ndescription: {description}\ntools: {tools}\n---\n\n{body}\n\n")
    }

    fn md_default() -> String {
        md("Find a file.", "find_files, open_file", "1. Do it.")
    }

    fn skills_dir() -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../skills")
    }

    #[test]
    fn parses_front_matter_and_body() {
        let s = parse_skill("find_my_file", &md_default(), &known()).expect("valid skill");
        assert_eq!(s.id, "find_my_file");
        assert_eq!(s.name, "Find my file");
        assert_eq!(s.description, "Find a file.");
        assert_eq!(s.tools, vec!["find_files", "open_file"]);
        assert_eq!(s.body, "1. Do it.");
    }

    #[test]
    fn unknown_tool_is_dropped() {
        let s = parse_skill(
            "x",
            &md("Find a file.", "find_files, launch_missiles", "1. Do it."),
            &known(),
        )
        .expect("valid skill");
        assert_eq!(s.tools, vec!["find_files"]);
    }

    #[test]
    fn missing_description_is_none() {
        assert!(parse_skill("x", &md("", "find_files", "1. Do it."), &known()).is_none());
    }

    #[test]
    fn body_over_1200_chars_is_none() {
        let too_long = "a".repeat(1201);
        let exact = "a".repeat(1200);
        assert!(parse_skill("x", &md("D", "find_files", &too_long), &known()).is_none());
        assert!(parse_skill("x", &md("D", "find_files", &exact), &known()).is_some());
    }

    #[test]
    fn bad_id_is_none() {
        assert!(parse_skill("Bad Id", &md_default(), &known()).is_none());
    }

    #[test]
    fn no_front_matter_is_none() {
        assert!(parse_skill("x", "just text", &known()).is_none());
    }

    #[test]
    fn index_lists_one_line_per_skill() {
        let a = parse_skill("find_my_file", &md_default(), &known()).unwrap();
        let b = parse_skill("b", &md("Other.", "find_files", "1. Do it."), &known()).unwrap();
        let list = vec![a, b];
        assert_eq!(index(&list), "- find_my_file: Find a file.\n- b: Other.");
    }

    #[test]
    fn triggers_key_is_parsed_and_matches_whole_words_only() {
        let raw = md_default().replace("tools: ", "triggers: YouTube, you tube\ntools: ");
        let yt = parse_skill("youtube", &raw, &known()).unwrap();
        assert_eq!(yt.triggers, vec!["youtube", "you tube"]);
        let other = parse_skill("other", &md_default(), &known()).unwrap();
        let list = vec![yt, other];
        assert_eq!(
            for_request(&list, "Play lofi on YouTube")
                .first()
                .map(|s| s.id.as_str()),
            Some("youtube")
        );
        assert_eq!(
            for_request(&list, "open you tube please")
                .first()
                .map(|s| s.id.as_str()),
            Some("youtube")
        );
        assert!(for_request(&list, "my youtubers list").is_empty());
        assert!(for_request(&list, "set an alarm").is_empty());
    }

    #[test]
    fn for_request_returns_at_most_two_skills_in_catalog_order() {
        let s1 = parse_skill(
            "a",
            &md_default().replace("tools: ", "triggers: torch, light\ntools: "),
            &known(),
        )
        .unwrap();
        let s2 = parse_skill(
            "b",
            &md_default().replace("tools: ", "triggers: timer\ntools: "),
            &known(),
        )
        .unwrap();
        let s3 = parse_skill(
            "c",
            &md_default().replace("tools: ", "triggers: note\ntools: "),
            &known(),
        )
        .unwrap();
        let list = vec![s1, s2, s3];
        let matched: Vec<&str> = for_request(&list, "turn on torch, set timer, save note")
            .into_iter()
            .map(|s| s.id.as_str())
            .collect();
        assert_eq!(matched, vec!["a", "b"]);
    }

    #[test]
    fn for_request_orders_by_earliest_trigger_position_then_catalog_order() {
        let media = parse_skill(
            "media",
            &md_default().replace("tools: ", "triggers: play\ntools: "),
            &known(),
        )
        .unwrap();
        let phone_settings = parse_skill(
            "phone_settings",
            &md_default().replace("tools: ", "triggers: volume\ntools: "),
            &known(),
        )
        .unwrap();
        let youtube = parse_skill(
            "youtube",
            &md_default().replace("tools: ", "triggers: youtube\ntools: "),
            &known(),
        )
        .unwrap();
        let list = vec![media, phone_settings, youtube];
        let matched: Vec<&str> =
            for_request(&list, "play a song on youtube and turn the volume up")
                .into_iter()
                .map(|s| s.id.as_str())
                .collect();
        assert_eq!(matched, vec!["media", "youtube"]);
    }

    #[test]
    fn empty_catalog_index_is_empty() {
        assert_eq!(index(&[]), "");
    }

    fn load_shipped_skills() -> Vec<Skill> {
        let root = skills_dir();
        let mut folders: Vec<PathBuf> = fs::read_dir(&root)
            .expect("core/skills exists")
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.is_dir())
            .collect();
        folders.sort();
        let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
        folders
            .into_iter()
            .filter_map(|dir| {
                let id = dir.file_name()?.to_str()?;
                let text = fs::read_to_string(dir.join("SKILL.md")).ok()?;
                parse_skill(id, &text, &names)
            })
            .collect()
    }

    #[test]
    fn shipped_skills_all_parse() {
        let root = skills_dir();
        let mut folders: Vec<PathBuf> = fs::read_dir(&root)
            .expect("core/skills exists")
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.is_dir())
            .collect();
        folders.sort();
        assert_eq!(folders.len(), 20);

        let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
        let tools_re = Regex::new(r"(?m)^tools:\s*(.*)$").unwrap();

        for dir in folders {
            let id = dir.file_name().unwrap().to_str().unwrap();
            let file = dir.join("SKILL.md");
            assert!(file.is_file(), "{id}: no SKILL.md");
            let text = fs::read_to_string(&file).unwrap();
            let skill =
                parse_skill(id, &text, &names).unwrap_or_else(|| panic!("{id} does not parse"));
            let declared: Vec<String> = tools_re.captures(&text).unwrap()[1]
                .split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .collect();
            assert_eq!(declared, skill.tools, "{id}: unknown tool names");
        }
    }

    #[test]
    fn every_tool_is_covered_by_a_shipped_skill() {
        let skills = load_shipped_skills();
        let covered: HashSet<&str> = skills
            .iter()
            .flat_map(|s| s.tools.iter().map(String::as_str))
            .collect();
        let uncovered: Vec<String> = all_specs()
            .into_iter()
            .map(|s| s.name)
            .filter(|n| !matches!(n.as_str(), "screen_confirm" | "skill_read" | "use_app"))
            .filter(|n| !covered.contains(n.as_str()))
            .collect();
        assert!(uncovered.is_empty(), "uncovered tools: {uncovered:?}");
    }

    #[test]
    fn app_skills_start_from_the_app_name() {
        let skills = load_shipped_skills();
        let ids = |q: &str| -> Vec<String> {
            for_request(&skills, q)
                .into_iter()
                .map(|s| s.id.clone())
                .collect()
        };

        assert!(ids("play lofi beats on youtube").contains(&"youtube".to_string()));
        assert!(ids("show cafes in Google Maps").contains(&"maps".to_string()));
        assert!(ids("any new mail in gmail").contains(&"gmail".to_string()));
        assert!(ids("whatsapp my sister hi").contains(&"whatsapp".to_string()));
        assert!(ids("hello there").is_empty());
    }

    #[test]
    fn route_and_bus_questions_pick_maps_skill() {
        let skills = load_shipped_skills();
        let picks_maps = |q: &str| for_request(&skills, q).iter().any(|s| s.id == "maps");

        assert!(picks_maps("what is the fastest route to the airport"));
        assert!(picks_maps("how long to drive to work"));
        assert!(picks_maps("which bus goes to Changi Airport"));
        assert!(!picks_maps("open camera"));
    }

    #[test]
    fn named_app_skill_drops_web_search() {
        let skills = load_shipped_skills();
        let ids = |q: &str| -> Vec<String> {
            for_request(&skills, q)
                .into_iter()
                .map(|s| s.id.clone())
                .collect()
        };

        assert_eq!(ids("search volleyball song on youtube"), vec!["youtube"]);
        assert_eq!(ids("search the news"), vec!["web"]);
        assert_eq!(ids("play arijit songs"), vec!["youtube"]);
    }
}
