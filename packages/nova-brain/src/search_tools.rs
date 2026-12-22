use nova_types::{Skill, ToolSpec};

pub const MAX_HITS: usize = 5;
pub const NO_MATCH: &str = "No tool matches. Answer without a tool.";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchHit {
    pub name: String,
    pub description: String,
    pub tools: Vec<String>,
    pub is_skill: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchResult {
    pub hits: Vec<SearchHit>,
    pub text: String,
}

fn stem(word: &str) -> &str {
    if word.len() > 2 && word.ends_with('s') {
        &word[..word.len() - 1]
    } else {
        word
    }
}

fn tokenize(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for part in text.split(|c: char| !c.is_alphanumeric()) {
        if part.is_empty() {
            continue;
        }
        let lower = part.to_lowercase();
        let stemmed = stem(&lower).to_string();
        if !stemmed.is_empty() {
            out.push(stemmed);
        }
    }
    out
}

fn unique_tokens(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for tok in tokenize(text) {
        if !out.contains(&tok) {
            out.push(tok);
        }
    }
    out
}

fn score_entry(q_tokens: &[String], name_tokens: &[String], desc_tokens: &[String]) -> usize {
    let mut matched = 0usize;
    let mut name_hits = 0usize;
    for q in q_tokens {
        if name_tokens.iter().any(|t| t == q) {
            matched += 1;
            name_hits += 1;
        } else if desc_tokens.iter().any(|t| t == q) {
            matched += 1;
        }
    }
    matched * 10 + name_hits * 2
}

fn one_line(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Deterministic keyword search over tool specs and skills (registry order breaks ties).
pub fn search(query: &str, specs: &[ToolSpec], skills: &[Skill]) -> SearchResult {
    let q_tokens = unique_tokens(query);
    if q_tokens.is_empty() {
        return SearchResult {
            hits: Vec::new(),
            text: NO_MATCH.to_string(),
        };
    }

    let mut ranked: Vec<(usize, SearchHit)> = Vec::new();

    for spec in specs {
        if spec.name == "search_tools" {
            continue;
        }
        let name_toks = tokenize(&spec.name);
        let desc_toks = tokenize(&spec.description);
        let score = score_entry(&q_tokens, &name_toks, &desc_toks);
        if score > 0 {
            ranked.push((
                score,
                SearchHit {
                    name: spec.name.clone(),
                    description: one_line(&spec.description),
                    tools: vec![spec.name.clone()],
                    is_skill: false,
                },
            ));
        }
    }

    for skill in skills {
        let mut name_toks = tokenize(&skill.id);
        name_toks.extend(tokenize(&skill.name));
        let desc_toks = tokenize(&skill.description);
        let score = score_entry(&q_tokens, &name_toks, &desc_toks);
        if score > 0 {
            ranked.push((
                score,
                SearchHit {
                    name: skill.id.clone(),
                    description: one_line(&skill.description),
                    tools: skill.tools.clone(),
                    is_skill: true,
                },
            ));
        }
    }

    // Rust's sort_by is stable, so ties keep registry order (tools first, then skills).
    ranked.sort_by_key(|a| std::cmp::Reverse(a.0));
    let hits: Vec<SearchHit> = ranked.into_iter().take(MAX_HITS).map(|(_, h)| h).collect();
    let text = if hits.is_empty() {
        NO_MATCH.to_string()
    } else {
        hits.iter()
            .map(|h| {
                if h.is_skill {
                    format!("Skill {} (read with skill_read): {}", h.name, h.description)
                } else {
                    format!("Call {}: {}", h.name, h.description)
                }
            })
            .collect::<Vec<_>>()
            .join("\n")
    };
    SearchResult { hits, text }
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;
    use std::fs;
    use std::path::PathBuf;

    use crate::skills::parse_skill;
    use crate::tool_specs::all_specs;

    use super::*;

    fn shipped_skills() -> Vec<Skill> {
        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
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
    fn example_queries_rank_expected_tools_and_skills() {
        let specs = all_specs();
        let skills = shipped_skills();

        let cases = [
            "timer",
            "set an alarm",
            "flashlight",
            "send a whatsapp message",
            "zzzz",
        ];
        for q in cases {
            let res = search(q, &specs, &skills);
            println!("QUERY: {q}\n{}\n---", res.text);
        }

        let timer = search("timer", &specs, &skills);
        let timer_names: Vec<&str> = timer.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(timer.hits.len() <= MAX_HITS);
        assert!(timer_names.contains(&"set_timer"), "{timer_names:?}");
        assert!(timer_names.contains(&"alarms_timers"), "{timer_names:?}");

        let alarm = search("set an alarm", &specs, &skills);
        let alarm_names: Vec<&str> = alarm.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(alarm.hits.len() <= MAX_HITS);
        assert!(alarm_names.contains(&"set_alarm"), "{alarm_names:?}");

        let flash = search("flashlight", &specs, &skills);
        let flash_names: Vec<&str> = flash.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(flash.hits.len() <= MAX_HITS);
        assert!(flash_names.contains(&"flashlight"), "{flash_names:?}");

        let wa = search("send a whatsapp message", &specs, &skills);
        let wa_names: Vec<&str> = wa.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(wa.hits.len() <= MAX_HITS);
        assert!(wa_names.contains(&"send_whatsapp"), "{wa_names:?}");
        assert!(
            wa_names.contains(&"message") || wa_names.contains(&"whatsapp"),
            "{wa_names:?}"
        );

        let none = search("zzzz", &specs, &skills);
        assert!(none.hits.is_empty());
        assert_eq!(none.text, NO_MATCH);
    }

    #[test]
    fn hit_lines_name_exact_tool_or_skill_read() {
        let specs = all_specs();
        let skills = shipped_skills();
        let res = search("timer", &specs, &skills);
        assert!(res.hits.len() <= MAX_HITS);
        let lines: Vec<&str> = res.text.lines().collect();
        assert_eq!(lines.len(), res.hits.len());
        assert!(
            lines
                .iter()
                .any(|l| l.starts_with("Call set_timer: Start a countdown timer.")),
            "{}",
            res.text
        );
        assert!(
            lines
                .iter()
                .any(|l| l.starts_with("Skill alarms_timers (read with skill_read): ")),
            "{}",
            res.text
        );
    }

    #[test]
    fn weather_query_finds_web_search() {
        let specs = all_specs();
        let skills = shipped_skills();
        let weather = search("weather", &specs, &skills);
        let weather_names: Vec<&str> = weather.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(weather_names.contains(&"web_search"), "{weather_names:?}");

        let news = search("news", &specs, &skills);
        let news_names: Vec<&str> = news.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(news_names.contains(&"web_search"), "{news_names:?}");
    }

    #[test]
    fn open_app_and_skill_steps_queries_find_expected_tools() {
        let specs = all_specs();
        let skills = shipped_skills();
        for q in ["open the camera", "open app"] {
            let res = search(q, &specs, &skills);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(names.contains(&"open_app"), "{q}: {names:?}");
        }
        let skill_res = search("skill steps", &specs, &skills);
        let skill_names: Vec<&str> = skill_res.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(skill_names.contains(&"skill_read"), "{skill_names:?}");
    }

    #[test]
    fn stems_trailing_s_and_ignores_punctuation_and_case() {
        let specs = all_specs();
        let skills = shipped_skills();
        let res = search("TIMERS, alarms!", &specs, &skills);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(names.contains(&"set_timer"), "{names:?}");
        assert!(names.contains(&"set_alarm"), "{names:?}");
    }

    #[test]
    fn ties_keep_registry_order() {
        let specs = vec![
            ToolSpec {
                name: "alpha".into(),
                description: "Widget helper".into(),
                params: vec![],
                direct_reply: false,
                direct_text: false,
            },
            ToolSpec {
                name: "beta".into(),
                description: "Widget helper".into(),
                params: vec![],
                direct_reply: false,
                direct_text: false,
            },
        ];
        let res = search("widget", &specs, &[]);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert_eq!(names, vec!["alpha", "beta"]);
    }
}
