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

    let mut tools: Vec<String> = Vec::new();
    let mut actions: Vec<String> = Vec::new();
    for entry in front
        .get("tools")
        .copied()
        .unwrap_or("")
        .split(',')
        .map(str::trim)
        .filter(|t| !t.is_empty())
    {
        let (tool, action) = match entry.split_once('.') {
            Some((t, a)) => (t.trim(), Some(a.trim()).filter(|a| !a.is_empty())),
            None => (entry, None),
        };
        if !is_known_tool(tool, known_tools) {
            continue;
        }
        if !tools.iter().any(|t| t == tool) {
            tools.push(tool.to_string());
        }
        if let Some(a) = action {
            let key = format!("{tool}.{a}");
            if !actions.iter().any(|x| x == &key) {
                actions.push(key);
            }
        }
    }

    let name = front
        .get("name")
        .copied()
        .filter(|s| !s.is_empty())
        .unwrap_or(id)
        .to_string();

    let pickable = front.get("pickable").copied() == Some("true");
    let hint = front
        .get("hint")
        .copied()
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    Some(Skill {
        id: id.to_string(),
        name,
        description: description.to_string(),
        tools,
        body,
        pickable,
        hint,
        actions,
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

/// Non-pickable skills that the model may discover through `search_tools` and `skill_read`.
pub fn found(skills: &[Skill]) -> impl Iterator<Item = &Skill> {
    skills.iter().filter(|s| !s.pickable)
}

/// Formats one line per found skill, `- <id>: <description>`; empty when there are none.
pub fn index(skills: &[Skill]) -> String {
    found(skills)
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
        assert_eq!(folders.len(), 29);

        let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
        let tools_re = Regex::new(r"(?m)^tools:[ \t]*(.*)$").unwrap();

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
            let mut declared_tools = Vec::new();
            let mut declared_actions = Vec::new();
            for entry in &declared {
                let (tool, action) = match entry.split_once('.') {
                    Some((t, a)) => (t.trim(), Some(a.trim()).filter(|a| !a.is_empty())),
                    None => (entry.as_str(), None),
                };
                if !declared_tools.iter().any(|t| t == tool) {
                    declared_tools.push(tool.to_string());
                }
                if let Some(a) = action {
                    let key = format!("{tool}.{a}");
                    if !declared_actions.iter().any(|x| x == &key) {
                        declared_actions.push(key);
                    }
                }
            }
            assert_eq!(declared_tools, skill.tools, "{id}: unknown tool names");
            assert_eq!(declared_actions, skill.actions, "{id}: action mismatch");
            let model: HashSet<String> = crate::tool_specs::model_specs()
                .into_iter()
                .map(|s| s.name)
                .collect();
            for t in &declared_tools {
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

    #[test]
    fn parses_pickable_and_hint() {
        let raw = "---\nname: Brainstorm\ndescription: Ideas.\ntools:\npickable: true\nhint: Ideas for what?\n---\n\n1. Give ideas.\n";
        let s = parse_skill("brainstorm", raw, &known()).expect("valid skill");
        assert!(s.pickable);
        assert_eq!(s.hint.as_deref(), Some("Ideas for what?"));
    }

    #[test]
    fn pickable_defaults_false() {
        let s = parse_skill("find_my_file", &md_default(), &known()).expect("valid skill");
        assert!(!s.pickable);
        assert_eq!(s.hint, None);
    }

    #[test]
    fn empty_tools_line_is_allowed() {
        let raw = md("Ideas.", "", "1. Give ideas.");
        let s = parse_skill("ideas", &raw, &known()).expect("valid skill");
        assert!(s.tools.is_empty());
    }

    #[test]
    fn shipped_pickable_skills() {
        let skills = load_shipped_skills();
        let mut pickable: Vec<String> = skills
            .iter()
            .filter(|s| s.pickable)
            .map(|s| {
                assert!(
                    s.hint.as_deref().is_some_and(|h| !h.is_empty()),
                    "{}: missing hint",
                    s.id
                );
                s.id.clone()
            })
            .collect();
        pickable.sort();
        assert_eq!(
            pickable,
            vec![
                "brainstorm",
                "decide",
                "draft_reply",
                "explain_simply",
                "plan_a_day",
                "quiz_me",
                "rewrite",
                "summarize",
            ]
        );
    }

    #[test]
    fn index_skips_pickable() {
        let found_skill = parse_skill("find_my_file", &md_default(), &known()).unwrap();
        let pickable_skill = parse_skill(
            "rewrite",
            "---\nname: Rewrite\ndescription: Rewrite text.\ntools:\npickable: true\nhint: Paste text\n---\n\n1. Rewrite.\n",
            &known(),
        )
        .unwrap();
        let out = index(&[found_skill, pickable_skill]);
        assert_eq!(out, "- find_my_file: Find a file.");
    }

    #[test]
    fn parses_tool_actions_and_dedups_tools() {
        let names: HashSet<String> = all_specs().into_iter().map(|s| s.name).collect();
        let s = parse_skill(
            "plan_my_day",
            &md(
                "Plan.",
                "calendar.read, notes.list, get_time, clock.reminder",
                "1. Plan.",
            ),
            &names,
        )
        .expect("valid skill");
        assert_eq!(s.tools, vec!["calendar", "notes", "get_time", "clock"]);
        assert_eq!(
            s.actions,
            vec!["calendar.read", "notes.list", "clock.reminder"]
        );

        let dup = parse_skill("x", &md("D.", "calendar, calendar.read", "1. Do."), &names)
            .expect("valid skill");
        assert_eq!(dup.tools, vec!["calendar"]);
        assert_eq!(dup.actions, vec!["calendar.read"]);
    }

    #[test]
    fn shipped_plan_a_day_limits_actions() {
        let skills = load_shipped_skills();
        let plan = skills
            .iter()
            .find(|s| s.id == "plan_a_day")
            .expect("plan_a_day skill");
        assert_eq!(plan.tools, vec!["web", "notes", "clock"]);
        assert_eq!(
            plan.actions,
            vec![
                "web.search",
                "web.read_page",
                "notes.save",
                "clock.reminder"
            ]
        );
    }
}
