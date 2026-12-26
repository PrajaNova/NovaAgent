use std::collections::{HashMap, HashSet};

use nova_types::Skill;

/// Maximum body length in characters for a valid skill.
pub const MAX_BODY_CHARS: usize = 1_200;

/// Parses `---` / `key: value` lines / `---` followed by the body.
/// Returns `None` when malformed, the id is invalid, the description is empty,
/// or the body is empty or over `MAX_BODY_CHARS`. Unknown tool names are dropped (see `is_known_tool`).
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
        .filter(|t| is_known_tool(t, known_tools))
        .map(str::to_string)
        .collect();

    let examples = front
        .get("examples")
        .copied()
        .unwrap_or("")
        .split('|')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .collect();

    let search = front
        .get("search")
        .copied()
        .unwrap_or("")
        .split('|')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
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
        examples,
        search,
        body,
    })
}

/// A tool named in a skill is known when the host has it, or, for a merged tool (`clock`), when
/// the host has any tool behind it (hosts list their own tools, e.g. `set_alarm`).
fn is_known_tool(name: &str, known_tools: &HashSet<String>) -> bool {
    known_tools.contains(name)
        || crate::merged_tools::ROUTES
            .iter()
            .any(|r| r.tool == name && known_tools.contains(r.exec))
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

    use regex::Regex;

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
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills")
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
    fn frontmatter_without_triggers_parses() {
        let raw = md_default().replace("tools: ", "triggers: old_word\ntools: ");
        let s = parse_skill("youtube", &raw, &known()).expect("stray key is ignored");
        assert_eq!(s.id, "youtube");
        assert_eq!(s.tools, vec!["find_files", "open_file"]);
        assert!(s.examples.is_empty());
    }

    #[test]
    fn parses_examples_frontmatter() {
        let raw = md_default().replace(
            "tools: ",
            "examples: find a doc | open my invoice | | check downloads\ntools: ",
        );
        let s = parse_skill("find_my_file", &raw, &known()).expect("valid skill");
        assert_eq!(
            s.examples,
            vec!["find a doc", "open my invoice", "check downloads"]
        );
        assert!(s.search.is_empty());
    }

    #[test]
    fn parses_search_frontmatter_and_ignores_when_missing() {
        let raw = md_default().replace(
            "tools: ",
            "search: invoice pdf | scan receipt | | file lookup\ntools: ",
        );
        let s = parse_skill("find_my_file", &raw, &known()).expect("valid skill");
        assert_eq!(s.search, vec!["invoice pdf", "scan receipt", "file lookup"]);

        let missing = parse_skill("find_my_file", &md_default(), &known()).expect("valid skill");
        assert!(missing.search.is_empty());
    }

    #[test]
    fn empty_catalog_index_is_empty() {
        assert_eq!(index(&[]), "");
    }

    fn load_shipped_skills() -> Vec<Skill> {
        let root = skills_dir();
        let mut folders: Vec<PathBuf> = fs::read_dir(&root)
            .expect("packages/skills exists")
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
    fn merged_tool_is_known_when_the_host_has_a_tool_behind_it() {
        let host: HashSet<String> = ["set_timer".to_string()].into_iter().collect();
        let s = parse_skill("x", &md("D", "clock, notes, set_timer", "1. Do it."), &host)
            .expect("valid skill");
        assert_eq!(s.tools, vec!["clock", "set_timer"]);
    }

    #[test]
    fn shipped_skills_all_parse() {
        let root = skills_dir();
        let mut folders: Vec<PathBuf> = fs::read_dir(&root)
            .expect("packages/skills exists")
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.is_dir())
            .collect();
        folders.sort();
        assert_eq!(folders.len(), 21);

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
            let model: HashSet<String> = crate::tool_specs::model_specs()
                .into_iter()
                .map(|s| s.name)
                .collect();
            for t in &declared {
                assert!(model.contains(t), "{id}: {t} is not a tool the model sees");
            }
        }
    }

    #[test]
    fn every_tool_is_covered_by_a_shipped_skill() {
        let skills = load_shipped_skills();
        let covered: HashSet<&str> = skills
            .iter()
            .flat_map(|s| s.tools.iter().map(String::as_str))
            .collect();
        let uncovered: Vec<String> = crate::tool_specs::model_specs()
            .into_iter()
            .map(|s| s.name)
            .filter(|n| {
                !matches!(
                    n.as_str(),
                    "get_time" | "search_tools" | "skill_read" | "use_app"
                )
            })
            .filter(|n| !covered.contains(n.as_str()))
            .collect();
        assert!(uncovered.is_empty(), "uncovered tools: {uncovered:?}");
    }
}
