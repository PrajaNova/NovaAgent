use std::collections::{HashMap, HashSet};

use nova_types::Skill;
use regex::Regex;

/// Maximum body length in characters for a valid skill.
pub const MAX_BODY_CHARS: usize = 1_200;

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

    let apps = front
        .get("apps")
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
        apps,
    })
}

/// Returns the first skill whose app name appears in `text` as a whole word (any case).
pub fn for_app<'a>(skills: &'a [Skill], text: &str) -> Option<&'a Skill> {
    let t = text.to_lowercase();
    skills.iter().find(|s| {
        s.apps.iter().any(|app| {
            let pattern = format!(r"\b{}\b", regex::escape(app));
            Regex::new(&pattern)
                .map(|re| re.is_match(&t))
                .unwrap_or(false)
        })
    })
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
    fn apps_key_is_parsed_and_matches_whole_words_only() {
        let raw = md_default().replace("tools: ", "apps: YouTube, you tube\ntools: ");
        let yt = parse_skill("youtube", &raw, &known()).unwrap();
        assert_eq!(yt.apps, vec!["youtube", "you tube"]);
        let other = parse_skill("other", &md_default(), &known()).unwrap();
        let list = vec![yt, other];
        assert_eq!(
            for_app(&list, "Play lofi on YouTube").map(|s| s.id.as_str()),
            Some("youtube")
        );
        assert_eq!(
            for_app(&list, "open you tube please").map(|s| s.id.as_str()),
            Some("youtube")
        );
        assert!(for_app(&list, "my youtubers list").is_none());
        assert!(for_app(&list, "set an alarm").is_none());
    }

    #[test]
    fn empty_catalog_index_is_empty() {
        assert_eq!(index(&[]), "");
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
        assert_eq!(folders.len(), 11);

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
    fn app_skills_start_from_the_app_name() {
        let root = skills_dir();
        let mut folders: Vec<PathBuf> = fs::read_dir(&root)
            .unwrap()
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.is_dir())
            .collect();
        folders.sort();

        let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
        let skills: Vec<Skill> = folders
            .into_iter()
            .filter_map(|dir| {
                let id = dir.file_name()?.to_str()?;
                let text = fs::read_to_string(dir.join("SKILL.md")).ok()?;
                parse_skill(id, &text, &names)
            })
            .collect();

        assert_eq!(
            for_app(&skills, "play lofi beats on youtube").map(|s| s.id.as_str()),
            Some("youtube")
        );
        assert_eq!(
            for_app(&skills, "show cafes in Google Maps").map(|s| s.id.as_str()),
            Some("maps")
        );
        assert_eq!(
            for_app(&skills, "any new mail in gmail").map(|s| s.id.as_str()),
            Some("gmail")
        );
        assert_eq!(
            for_app(&skills, "whatsapp my sister hi").map(|s| s.id.as_str()),
            Some("whatsapp")
        );
        assert!(for_app(&skills, "what is the weather").is_none());
    }
}
