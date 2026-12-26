use nova_types::{AppSearchItem, ParamType, Skill, ToolSpec};

use crate::app_search;

pub const MAX_HITS: usize = 5;
/// Chosen by the round-2 harness (feature 45, short round two): 2 scores the same as 5 with shorter prompts.
pub const MAX_TOOL_HITS: usize = 2;
pub const NO_MATCH: &str = "No tool matches. Answer without a tool.";

thread_local! {
    static MAX_TOOL_HITS_OVERRIDE: std::cell::Cell<Option<usize>> =
        const { std::cell::Cell::new(None) };
}

pub(crate) fn max_tool_hits() -> usize {
    MAX_TOOL_HITS_OVERRIDE
        .with(std::cell::Cell::get)
        .unwrap_or(MAX_TOOL_HITS)
}

#[doc(hidden)]
pub fn set_max_tool_hits_for_test(cap: Option<usize>) {
    MAX_TOOL_HITS_OVERRIDE.with(|c| c.set(cap));
}

const KEYWORDS: &[(&str, &[&str])] = &[
    ("open_app", &["launch", "start", "run", "switch"]),
    ("use_app", &["tap", "type", "scroll", "operate", "button"]),
    ("phone_call", &["ring", "dial", "voice", "telephone"]),
    ("message", &["text", "sms", "dm"]),
    ("send_email", &["mail", "compose", "inbox", "gmail"]),
    (
        "clock",
        &[
            "alarm",
            "wake",
            "timer",
            "countdown",
            "stopwatch",
            "minute",
            "cook",
            "remind",
            "reminder",
            "later",
            "nudge",
        ],
    ),
    (
        "calendar",
        &[
            "schedule",
            "agenda",
            "meeting",
            "appointment",
            "event",
            "book",
            "invite",
        ],
    ),
    ("open_link", &["url", "browser", "hyperlink", "link"]),
    ("media", &["music", "song", "audio", "playback"]),
    (
        "notes",
        &["note", "memo", "jot", "saved", "scratchpad", "list"],
    ),
    ("forget", &["erase", "memory", "unremember", "drop"]),
    (
        "schedule_task",
        &[
            "repeat", "routine", "daily", "automate", "every", "whenever",
        ],
    ),
    (
        "list_rules",
        &["rules", "scheduled", "routines", "list", "show", "saved"],
    ),
    (
        "change_rule",
        &["rules", "scheduled", "pause", "resume", "move", "change"],
    ),
    (
        "delete_rule",
        &["rules", "scheduled", "delete", "remove", "cancel", "stop"],
    ),
    (
        "files",
        &[
            "file",
            "locate",
            "gallery",
            "downloads",
            "screenshot",
            "pdf",
            "document",
            "photo",
            "picture",
            "export",
        ],
    ),
    (
        "maps",
        &[
            "directions",
            "navigate",
            "route",
            "nearby",
            "near",
            "commute",
            "traffic",
            "transit",
            "eta",
        ],
    ),
    (
        "web",
        &[
            "google", "search", "lookup", "internet", "online", "weather", "news", "article",
            "webpage",
        ],
    ),
    ("flashlight", &["torch", "light", "lamp"]),
    (
        "display_sound",
        &["brightness", "bright", "dim", "volume", "mute", "louder"],
    ),
    (
        "toggle",
        &[
            "wifi",
            "bluetooth",
            "dark",
            "disturb",
            "mobile",
            "dnd",
            "silent",
            "vibrate",
            "rotation",
        ],
    ),
    (
        "open_settings",
        &[
            "settings",
            "page",
            "airplane",
            "hotspot",
            "nfc",
            "developer",
        ],
    ),
    (
        "device_info",
        &[
            "battery",
            "charging",
            "temperature",
            "storage",
            "android",
            "version",
        ],
    ),
    (
        "notifications",
        &["alerts", "missed", "unread", "inbox", "suggest", "reply"],
    ),
    (
        "read_screen",
        &["screen", "visible", "inspect", "buttons", "showing"],
    ),
    ("youtube", &["youtube", "video", "watch", "pause", "back"]),
    (
        "whatsapp",
        &["whatsapp", "message", "reply", "chat", "summarize"],
    ),
    (
        "skill_read",
        &["guide", "steps", "instructions", "playbook"],
    ),
    ("get_time", &["time", "clock", "date", "day"]),
];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SearchHit {
    pub name: String,
    pub description: String,
    pub tools: Vec<String>,
    pub is_skill: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SearchRule {
    BestMatch,
    NamedTool,
    OpenApp,
    Ranked,
    NoMatch,
}

impl SearchRule {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::BestMatch => "best_match",
            Self::NamedTool => "named_tool",
            Self::OpenApp => "open_app",
            Self::Ranked => "ranked",
            Self::NoMatch => "no_match",
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct SearchWhy {
    pub rule: SearchRule,
    pub recalled: bool,
    pub ranked: Vec<(String, f64)>,
    pub ratio: Option<f64>,
    pub named: Option<String>,
    pub app: Option<String>,
}

impl SearchWhy {
    fn no_match() -> Self {
        Self {
            rule: SearchRule::NoMatch,
            recalled: false,
            ranked: Vec::new(),
            ratio: None,
            named: None,
            app: None,
        }
    }

    pub fn format_trace(&self) -> String {
        let rule = if self.recalled {
            format!("{}+recalled", self.rule.as_str())
        } else {
            self.rule.as_str().to_string()
        };
        let ranked = self
            .ranked
            .iter()
            .map(|(tool, score)| format!("{tool}:{score:.2}"))
            .collect::<Vec<_>>()
            .join(",");
        let ratio = match self.ratio {
            Some(r) if r.is_infinite() => "inf".to_string(),
            Some(r) => format!("{r:.2}"),
            None => "-".to_string(),
        };
        let mut out = format!("rule={rule} ranked={ranked} ratio={ratio}");
        if self.rule == SearchRule::NamedTool {
            if let Some(named) = &self.named {
                out.push_str(&format!(" named={named}"));
            }
        }
        if self.rule == SearchRule::OpenApp {
            if let Some(app) = &self.app {
                out.push_str(&format!(" app={app}"));
            }
        }
        out
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct SearchResult {
    pub hits: Vec<SearchHit>,
    pub text: String,
    pub why: SearchWhy,
}

const STOP_WORDS: &[&str] = &[
    "a", "an", "the", "to", "for", "of", "in", "on", "off", "at", "by", "my", "me", "i", "you",
    "your", "please", "can", "could", "would", "will", "is", "are", "be", "it", "this", "that",
    "with", "and", "or", "from", "up", "down", "about", "some", "any", "what", "how", "do", "does",
];

const NEVER_STEM: &[&str] = &["news", "bus", "this", "morning", "evening", "during"];

fn collapse_double_consonant(base: &str) -> String {
    let mut chars = base.chars();
    if let (Some(last), Some(prev)) = (chars.next_back(), chars.next_back()) {
        if last == prev
            && base.chars().count() > 3
            && last.is_ascii_alphabetic()
            && !matches!(last, 'a' | 'e' | 'i' | 'o' | 'u' | 'l' | 's' | 'z')
        {
            return base[..base.len() - last.len_utf8()].to_string();
        }
    }
    base.to_string()
}

fn stem(word: &str) -> String {
    if NEVER_STEM.contains(&word) {
        return word.to_string();
    }
    if let Some(base) = word.strip_suffix("ies") {
        if base.chars().count() >= 2 {
            return format!("{base}y");
        }
    } else if let Some(base) = word.strip_suffix("ing") {
        if base.chars().count() >= 3 {
            return collapse_double_consonant(base);
        }
    } else if let Some(base) = word.strip_suffix("ed") {
        if base.chars().count() >= 3 {
            return collapse_double_consonant(base);
        }
    } else if let Some(base) = word.strip_suffix("es") {
        if base.chars().count() >= 3
            && (base.ends_with('s')
                || base.ends_with('x')
                || base.ends_with('z')
                || base.ends_with("ch")
                || base.ends_with("sh"))
        {
            return base.to_string();
        }
    }
    if word.ends_with('s') && !word.ends_with("ss") {
        let base = &word[..word.len() - 1];
        if base.chars().count() >= 3 {
            return base.to_string();
        }
    }
    word.to_string()
}

fn push_token(raw: &str, out: &mut Vec<String>) {
    if raw.is_empty() {
        return;
    }
    let lower = raw.to_lowercase();
    if STOP_WORDS.contains(&lower.as_str()) {
        return;
    }
    let stemmed = stem(&lower);
    if !stemmed.is_empty() {
        out.push(stemmed);
    }
}

fn tokenize(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for part in text.split(|c: char| !c.is_alphanumeric() && c != '-') {
        let trimmed = part.trim_matches('-');
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.contains('-') {
            let subs: Vec<&str> = trimmed.split('-').filter(|s| !s.is_empty()).collect();
            for sub in &subs {
                push_token(sub, &mut out);
            }
            if subs.len() > 1 {
                let joined = subs.concat();
                push_token(&joined, &mut out);
            }
        } else {
            push_token(trimmed, &mut out);
        }
    }
    out
}

fn dedupe(tokens: Vec<String>) -> Vec<String> {
    let mut out = Vec::with_capacity(tokens.len());
    for tok in tokens {
        if !out.contains(&tok) {
            out.push(tok);
        }
    }
    out
}

fn unique_tokens(text: &str) -> Vec<String> {
    dedupe(tokenize(text))
}

const BM25_NAME_WEIGHT: f64 = 3.0;
const BM25_DESC_WEIGHT: f64 = 1.0;
const BM25_K1: f64 = 1.2;
const BM25_B_NAME: f64 = 0.0;
const BM25_B_DESC: f64 = 0.75;

struct IndexedEntry {
    name_toks: Vec<String>,
    desc_toks: Vec<String>,
    skip: bool,
    hit: SearchHit,
}

fn score_bm25f(entries: &[IndexedEntry], q_tokens: &[String]) -> Vec<f64> {
    let n = entries.len() as f64;
    if n == 0.0 {
        return Vec::new();
    }
    let tool_n = entries.iter().filter(|e| !e.hit.is_skill).count() as f64;
    let avg_name_len = entries.iter().map(|e| e.name_toks.len()).sum::<usize>() as f64 / n;
    let avg_desc_len = entries.iter().map(|e| e.desc_toks.len()).sum::<usize>() as f64 / n;

    let mut scores = vec![0.0; entries.len()];
    for q in q_tokens {
        let mut n_t = 0usize;
        let mut tool_n_t = 0usize;
        let mut tfs = Vec::with_capacity(entries.len());
        for entry in entries {
            let tf_name = if entry.name_toks.contains(q) {
                1.0
            } else {
                0.0
            };
            let tf_desc = entry.desc_toks.iter().filter(|t| *t == q).count() as f64;
            if tf_name > 0.0 || tf_desc > 0.0 {
                n_t += 1;
                if !entry.hit.is_skill {
                    tool_n_t += 1;
                }
            }
            let norm_name = if avg_name_len > 0.0 {
                1.0 - BM25_B_NAME + BM25_B_NAME * entry.name_toks.len() as f64 / avg_name_len
            } else {
                1.0
            };
            let norm_desc = if avg_desc_len > 0.0 {
                1.0 - BM25_B_DESC + BM25_B_DESC * entry.desc_toks.len() as f64 / avg_desc_len
            } else {
                1.0
            };
            // Each query token counts once per entry (the stronger field wins), so a word in
            // both name/keywords and description does not double-count.
            let tf = (BM25_NAME_WEIGHT * tf_name / norm_name)
                .max(BM25_DESC_WEIGHT * tf_desc / norm_desc);
            tfs.push(tf);
        }
        if n_t == 0 {
            continue;
        }
        // Compute IDF over tool entries when the token appears in any tool, so skill
        // descriptions mentioning a tool word don't lower that tool's specificity relative to
        // another tool (e.g. "notifications" vs "whatsapp").
        let (df_n, df_t) = if tool_n_t > 0 {
            (tool_n, tool_n_t as f64)
        } else {
            (n, n_t as f64)
        };
        let idf = (1.0 + (df_n - df_t + 0.5) / (df_t + 0.5)).ln();
        for (i, tf) in tfs.into_iter().enumerate() {
            if tf == 0.0 {
                continue;
            }
            scores[i] += idf * tf * (BM25_K1 + 1.0) / (tf + BM25_K1);
        }
    }
    scores
}

fn one_line(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Formats tool specs as the lines returned by `search_tools` (prefixing the first line with
/// `"Best match: "` when there are two or more tools).
pub(crate) fn format_tool_lines(specs: &[&ToolSpec], callable_only: bool) -> String {
    let prefix_first = specs.len() >= 2;
    specs
        .iter()
        .enumerate()
        .map(|(i, spec)| {
            let mut line = if callable_only {
                format_tool_line(spec)
            } else {
                format!("Call {}: {}", spec.name, one_line(&spec.description))
            };
            if prefix_first && i == 0 {
                line.insert_str(0, "Best match: ");
            }
            line
        })
        .collect::<Vec<_>>()
        .join("\n")
}

/// Formats a tool result line with its argument signature and descriptions for callable-only mode.
pub(crate) fn format_tool_line(spec: &ToolSpec) -> String {
    let args = spec
        .params
        .iter()
        .map(|p| {
            let typ = match p.param_type {
                ParamType::Int => "integer".to_string(),
                ParamType::Enum if !p.enum_values.is_empty() => {
                    format!("one of {}", p.enum_values.join("|"))
                }
                ParamType::String | ParamType::TimeHhmm | ParamType::Datetime | ParamType::Enum => {
                    "string".to_string()
                }
            };
            let mut part = if p.required {
                format!("{}: {typ}, required", p.name)
            } else {
                format!("{}: {typ}", p.name)
            };
            let desc = one_line(&p.description);
            if !desc.is_empty() {
                part.push_str(" — ");
                part.push_str(&desc);
            }
            part
        })
        .collect::<Vec<_>>()
        .join("; ");
    format!(
        "Call {}({args}): {}",
        spec.name,
        one_line(&spec.description)
    )
}

const MAX_APP_MATCHES: usize = 2;
const APP_STOP_WORDS: &[&str] = &[
    "about", "back", "call", "check", "find", "from", "good", "help", "home", "info", "list",
    "make", "mode", "more", "name", "need", "news", "note", "open", "page", "play", "plus", "read",
    "save", "send", "show", "some", "task", "text", "that", "this", "time", "turn", "view", "what",
    "when", "with", "work", "your", "lite", "mini", "free", "live", "auto", "easy", "fast", "sync",
    "main", "the", "set", "app",
];

fn is_ignored_app_word(word: &str) -> bool {
    let s = stem(word);
    if APP_STOP_WORDS.contains(&word) || APP_STOP_WORDS.contains(&s.as_str()) {
        return true;
    }
    KEYWORDS.iter().any(|(name, words)| {
        tokenize(name).iter().any(|t| t == word || t == &s)
            || words
                .iter()
                .flat_map(|w| tokenize(w))
                .any(|t| t == word || t == s)
    })
}

fn contains_phrase(haystack: &str, needle: &str) -> bool {
    let mut start = 0;
    while let Some(rel) = haystack[start..].find(needle) {
        let idx = start + rel;
        let end = idx + needle.len();
        let before_ok = idx == 0 || haystack.as_bytes()[idx - 1] == b' ';
        let after_ok = end == haystack.len() || haystack.as_bytes()[end] == b' ';
        if before_ok && after_ok {
            return true;
        }
        start = idx + 1;
        while start < haystack.len() && !haystack.is_char_boundary(start) {
            start += 1;
        }
    }
    false
}

fn matching_apps(query: &str, apps: &[AppSearchItem]) -> Vec<String> {
    if apps.is_empty() {
        return Vec::new();
    }
    let q_norm = app_search::normalize(query);
    if q_norm.is_empty() {
        return Vec::new();
    }
    let q_words: Vec<&str> = q_norm.split(' ').collect();
    let q_stems: Vec<String> = q_words.iter().map(|w| stem(w)).collect();
    let mut matched: Vec<String> = Vec::new();
    let mut seen: Vec<String> = Vec::new();

    for app in apps {
        let label_norm = app_search::normalize(&app.label);
        if label_norm.is_empty() || seen.contains(&label_norm) {
            continue;
        }
        let label_words: Vec<&str> = label_norm.split(' ').collect();
        let full_match = contains_phrase(&q_norm, &label_norm)
            && (label_words.len() > 1 || !is_ignored_app_word(label_words[0]));
        let word_match = label_words.iter().any(|w| {
            w.chars().count() >= 4
                && !is_ignored_app_word(w)
                && (q_words.contains(w) || q_stems.contains(&stem(w)))
        });
        if full_match || word_match {
            seen.push(label_norm);
            matched.push(app.label.trim().to_string());
            if matched.len() >= MAX_APP_MATCHES {
                break;
            }
        }
    }
    matched
}

/// When the top tool's BM25F score is at least this multiple of the second tool's,
/// drop all other tool hits. Chosen as the lowest 0.1 above the max keep-both ratio
/// (1.230 for "unread messages").
const BEST_MATCH_RATIO: f64 = 1.3;

/// Everyday words that also happen to be single-token tool names.
/// They never trigger the stand-alone rule on their own, and yield when paired
/// with a non-generic single-token tool (e.g. "whatsapp send message" -> whatsapp).
const GENERIC_TOOL_NAMES: &[&str] = &["message"];

struct RankedHit {
    score: f64,
    hit: SearchHit,
}

fn rank_entries<'a>(
    q_tokens: &[String],
    specs: &'a [ToolSpec],
    skills: &[Skill],
    open_app_spec: Option<&ToolSpec>,
) -> (Vec<RankedHit>, Vec<&'a str>) {
    let mut entries: Vec<IndexedEntry> = Vec::with_capacity(specs.len() + skills.len());
    let mut named_tools: Vec<&'a str> = Vec::new();

    for spec in specs {
        if spec.name == "search_tools" {
            continue;
        }
        let mut name_toks = tokenize(&spec.name);
        if name_toks.len() == 1
            && q_tokens.contains(&name_toks[0])
            && !GENERIC_TOOL_NAMES.contains(&spec.name.as_str())
        {
            named_tools.push(spec.name.as_str());
        }
        if let Some((_, words)) = KEYWORDS.iter().find(|(name, _)| *name == spec.name) {
            for word in *words {
                name_toks.extend(tokenize(word));
            }
        }
        let name_toks = dedupe(name_toks);
        let desc_toks = tokenize(&spec.description);
        entries.push(IndexedEntry {
            name_toks,
            desc_toks,
            skip: open_app_spec.is_some() && spec.name == "open_app",
            hit: SearchHit {
                name: spec.name.clone(),
                description: one_line(&spec.description),
                tools: vec![spec.name.clone()],
                is_skill: false,
            },
        });
    }

    for skill in skills {
        let mut name_toks = tokenize(&skill.id);
        name_toks.extend(tokenize(&skill.name));
        let name_toks = dedupe(name_toks);
        let desc_toks = tokenize(&skill.description);
        entries.push(IndexedEntry {
            name_toks,
            desc_toks,
            skip: false,
            hit: SearchHit {
                name: skill.id.clone(),
                description: one_line(&skill.description),
                tools: skill.tools.clone(),
                is_skill: true,
            },
        });
    }

    let scores = score_bm25f(&entries, q_tokens);
    let mut ranked: Vec<RankedHit> = entries
        .into_iter()
        .zip(scores)
        .filter(|(entry, score)| !entry.skip && *score > 0.0)
        .map(|(entry, score)| RankedHit {
            score,
            hit: entry.hit,
        })
        .collect();

    // Rust's sort_by is stable, so ties keep registry order (tools first, then skills).
    ranked.sort_by(|a, b| b.score.total_cmp(&a.score));
    (ranked, named_tools)
}

/// Raw BM25F scores from `search_tools` for every matching tool spec and skill.
pub(crate) fn bm25_scores(query: &str, specs: &[ToolSpec], skills: &[Skill]) -> Vec<(String, f64)> {
    let q_tokens = unique_tokens(query);
    if q_tokens.is_empty() {
        return Vec::new();
    }
    let (ranked, _) = rank_entries(&q_tokens, specs, skills, None);
    ranked.into_iter().map(|r| (r.hit.name, r.score)).collect()
}

fn format_search_text(
    hits: &[SearchHit],
    specs: &[ToolSpec],
    matched_apps: &[String],
    callable_only: bool,
) -> String {
    if hits.is_empty() {
        return NO_MATCH.to_string();
    }
    let app_suffix = if !matched_apps.is_empty() {
        format!(
            " Installed app matching your search: {}.",
            matched_apps.join(", ")
        )
    } else {
        String::new()
    };
    // After a tool hit skill_read is not offered next round (turn/tools.rs), so the text does
    // not point at skills or skill_read then; the hits stay for callers that list them.
    let tool_hit = hits.iter().any(|h| !h.is_skill && h.name != "skill_read");
    let shown = |h: &&SearchHit| !tool_hit || (!h.is_skill && h.name != "skill_read");
    let shown_hits: Vec<&SearchHit> = hits
        .iter()
        .filter(|h| !h.is_skill)
        .chain(hits.iter().filter(|h| h.is_skill))
        .filter(shown)
        .collect();
    let prefix_first = shown_hits.iter().filter(|h| !h.is_skill).count() >= 2;
    shown_hits
        .into_iter()
        .enumerate()
        .map(|(i, h)| {
            if h.is_skill {
                format!(
                    "Skill {} (read with skill_read, only for tasks with several steps): {}",
                    h.name, h.description
                )
            } else {
                let mut line = if callable_only {
                    match specs.iter().find(|s| s.name == h.name) {
                        Some(spec) => format_tool_line(spec),
                        None => format!("Call {}: {}", h.name, h.description),
                    }
                } else {
                    format!("Call {}: {}", h.name, h.description)
                };
                if h.name == "open_app" && !app_suffix.is_empty() {
                    line.push_str(&app_suffix);
                }
                if prefix_first && i == 0 {
                    line.insert_str(0, "Best match: ");
                }
                line
            }
        })
        .collect::<Vec<_>>()
        .join("\n")
}

/// Converts hybrid retrieval picks into the same `SearchResult` shape and hit text format as `search`.
pub(crate) fn from_retrieval(
    query: &str,
    picked: &[crate::retrieval::ScoredEntry<'_>],
    ranked: &[crate::retrieval::ScoredEntry<'_>],
    specs: &[ToolSpec],
    skills: &[Skill],
    apps: &[AppSearchItem],
) -> SearchResult {
    let matched_apps = matching_apps(query, apps);
    let open_app_spec = if matched_apps.is_empty() {
        None
    } else {
        specs.iter().find(|s| s.name == "open_app")
    };
    let mut hits: Vec<SearchHit> = Vec::with_capacity(MAX_HITS);
    if let Some(spec) = open_app_spec {
        hits.push(SearchHit {
            name: spec.name.clone(),
            description: one_line(&spec.description),
            tools: vec![spec.name.clone()],
            is_skill: false,
        });
    }
    for s in picked {
        if hits.len() >= MAX_HITS {
            break;
        }
        if s.entry.kind.is_none() || (open_app_spec.is_some() && s.entry.id == "open_app") {
            continue;
        }
        let is_skill = s.entry.kind.is_skill();
        let (description, tools) = if is_skill {
            let desc = skills
                .iter()
                .find(|sk| sk.id == s.entry.id)
                .map(|sk| one_line(&sk.description))
                .unwrap_or_else(|| one_line(&s.entry.text));
            let tools = crate::retrieval::skill_tools(s.entry, picked, ranked);
            (desc, tools)
        } else {
            let desc = specs
                .iter()
                .find(|sp| sp.name == s.entry.id)
                .map(|sp| one_line(&sp.description))
                .unwrap_or_else(|| one_line(&s.entry.text));
            (desc, s.entry.tools.clone())
        };
        hits.push(SearchHit {
            name: s.entry.id.clone(),
            description,
            tools,
            is_skill,
        });
    }
    let ranked_tools: Vec<(String, f64)> = picked
        .iter()
        .take(4)
        .map(|s| (s.entry.id.clone(), f64::from(s.score)))
        .collect();
    let ratio = match (ranked_tools.first(), ranked_tools.get(1)) {
        (Some((_, top)), Some((_, second))) if *second > 0.0 => Some(top / second),
        (Some(_), None) => Some(f64::INFINITY),
        _ => None,
    };
    let (rule, app) = if open_app_spec.is_some() {
        (SearchRule::OpenApp, Some(matched_apps.join(",")))
    } else if hits.iter().any(|h| !h.is_skill) {
        (SearchRule::Ranked, None)
    } else {
        (SearchRule::NoMatch, None)
    };
    let text = format_search_text(
        &hits,
        specs,
        if open_app_spec.is_some() {
            &matched_apps
        } else {
            &[]
        },
        crate::turn::tools::found_tools_callable_only(),
    );
    SearchResult {
        hits,
        text,
        why: SearchWhy {
            rule,
            recalled: false,
            ranked: ranked_tools,
            ratio,
            named: None,
            app,
        },
    }
}

/// Deterministic keyword search over tool specs, skills, and installed apps (registry order breaks ties).
pub fn search(
    query: &str,
    specs: &[ToolSpec],
    skills: &[Skill],
    apps: &[AppSearchItem],
) -> SearchResult {
    let q_tokens = unique_tokens(query);
    if q_tokens.is_empty() {
        return SearchResult {
            hits: Vec::new(),
            text: NO_MATCH.to_string(),
            why: SearchWhy::no_match(),
        };
    }

    let matched_apps = matching_apps(query, apps);
    let open_app_spec = if matched_apps.is_empty() {
        None
    } else {
        specs.iter().find(|s| s.name == "open_app")
    };

    let (ranked, named_tools) = rank_entries(&q_tokens, specs, skills, open_app_spec);
    let ranked_tools: Vec<(String, f64)> = ranked
        .iter()
        .filter(|r| !r.hit.is_skill)
        .take(4)
        .map(|r| (r.hit.name.clone(), r.score))
        .collect();
    let ratio = match (ranked_tools.first(), ranked_tools.get(1)) {
        (Some((_, top)), Some((_, second))) if *second > 0.0 => Some(top / second),
        (Some(_), None) => Some(f64::INFINITY),
        _ => None,
    };
    let standalone_tool = if open_app_spec.is_none() && named_tools.len() == 1 {
        Some(named_tools[0])
    } else {
        None
    };
    let best_match_single = if open_app_spec.is_none() && standalone_tool.is_none() {
        let mut tool_hits = ranked.iter().filter(|r| !r.hit.is_skill);
        matches!(
            (tool_hits.next(), tool_hits.next()),
            (Some(top), Some(second)) if top.score >= BEST_MATCH_RATIO * second.score
        )
    } else {
        false
    };
    let tool_cap = if best_match_single {
        1
    } else {
        max_tool_hits()
    };
    let mut tool_count = 0usize;
    let mut hits: Vec<SearchHit> = Vec::new();
    if let Some(spec) = open_app_spec {
        hits.push(SearchHit {
            name: spec.name.clone(),
            description: one_line(&spec.description),
            tools: vec![spec.name.clone()],
            is_skill: false,
        });
        tool_count = 1;
    }
    for r in ranked {
        if hits.len() >= MAX_HITS {
            break;
        }
        if !r.hit.is_skill {
            if standalone_tool.is_some_and(|name| r.hit.name != name) || tool_count >= tool_cap {
                continue;
            }
            tool_count += 1;
        }
        hits.push(r.hit);
    }
    let text = format_search_text(
        &hits,
        specs,
        if open_app_spec.is_some() {
            &matched_apps
        } else {
            &[]
        },
        crate::turn::tools::found_tools_callable_only(),
    );
    let (rule, named, app) = if open_app_spec.is_some() {
        (SearchRule::OpenApp, None, Some(matched_apps.join(",")))
    } else if let Some(name) = standalone_tool {
        (SearchRule::NamedTool, Some(name.to_string()), None)
    } else if best_match_single {
        (SearchRule::BestMatch, None, None)
    } else if hits.iter().any(|h| !h.is_skill) {
        (SearchRule::Ranked, None, None)
    } else {
        (SearchRule::NoMatch, None, None)
    };
    let why = SearchWhy {
        rule,
        recalled: false,
        ranked: ranked_tools,
        ratio,
        named,
        app,
    };
    SearchResult { hits, text, why }
}

#[cfg(test)]
mod tests {
    use std::collections::HashSet;
    use std::fs;
    use std::path::PathBuf;

    use crate::skills::parse_skill;
    use crate::tool_specs::{all_specs, model_specs};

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
        let specs = model_specs();
        let skills = shipped_skills();

        let cases = [
            "timer",
            "set an alarm",
            "flashlight",
            "send a whatsapp message",
            "zzzz",
        ];
        for q in cases {
            let res = search(q, &specs, &skills, &[]);
            println!("QUERY: {q}\n{}\n---", res.text);
        }

        let timer = search("timer", &specs, &skills, &[]);
        let timer_names: Vec<&str> = timer.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(timer.hits.len() <= MAX_HITS);
        assert!(timer_names.contains(&"clock"), "{timer_names:?}");
        assert!(timer_names.contains(&"alarms_timers"), "{timer_names:?}");

        let alarm = search("set an alarm", &specs, &skills, &[]);
        let alarm_names: Vec<&str> = alarm.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(alarm.hits.len() <= MAX_HITS);
        assert!(alarm_names.contains(&"clock"), "{alarm_names:?}");

        let flash = search("flashlight", &specs, &skills, &[]);
        let flash_names: Vec<&str> = flash.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(flash.hits.len() <= MAX_HITS);
        assert!(flash_names.contains(&"flashlight"), "{flash_names:?}");

        let wa = search("send a whatsapp message", &specs, &skills, &[]);
        let wa_names: Vec<&str> = wa.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(wa.hits.len() <= MAX_HITS);
        assert!(wa_names.contains(&"whatsapp"), "{wa_names:?}");
        for kw in ["whatsapp", "message", "reply", "chat", "summarize"] {
            let res = search(kw, &specs, &skills, &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(
                names.contains(&"whatsapp"),
                "query {kw:?} should find whatsapp: {names:?}"
            );
        }
        assert!(
            wa_names.contains(&"message") || wa_names.contains(&"whatsapp"),
            "{wa_names:?}"
        );

        let none = search("zzzz", &specs, &skills, &[]);
        assert!(none.hits.is_empty());
        assert_eq!(none.text, NO_MATCH);
    }

    #[test]
    fn hit_lines_name_exact_tool_or_skill_read() {
        let specs = model_specs();
        let skills = shipped_skills();
        let res = search("timer", &specs, &skills, &[]);
        assert!(res.hits.len() <= MAX_HITS);
        let lines: Vec<&str> = res.text.lines().collect();
        assert!(
            lines
                .iter()
                .any(|l| l.starts_with("Call clock(action: one of alarm|timer|reminder")),
            "{}",
            res.text
        );
        assert!(
            res.hits
                .iter()
                .any(|h| h.is_skill && h.name == "alarms_timers"),
            "the skill is still a hit: {:?}",
            res.hits
        );
    }

    #[test]
    fn skill_lines_only_without_tool_hit() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                crate::turn::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        let specs = model_specs();
        let mut skills = shipped_skills();
        skills.push(Skill {
            id: "zebra_guide".into(),
            name: "Zebra guide".into(),
            description: "Zebra steps.".into(),
            tools: vec!["clock".into()],
            examples: Vec::new(),
            search: Vec::new(),
            body: "1. Do zebra.".into(),
        });
        for mode in [
            crate::turn::tools::FoundToolsMode::Shown,
            crate::turn::tools::FoundToolsMode::CallableLazy,
            crate::turn::tools::FoundToolsMode::CallableRequired,
        ] {
            crate::turn::tools::set_found_tools_call_mode_for_test(Some(mode));
            // A tool hit: nothing points at skills or skill_read.
            let res = search("timer", &specs, &skills, &[]);
            assert!(
                res.hits.iter().any(|h| h.is_skill),
                "{mode:?}: {:?}",
                res.hits
            );
            assert!(
                !res.text.contains("Skill ") && !res.text.contains("skill_read"),
                "{mode:?}: stale skill hint after a tool hit:\n{}",
                res.text
            );
            assert_eq!(
                res.text.lines().count(),
                res.hits.iter().filter(|h| !h.is_skill).count()
            );
            // Only skills: the skill line keeps its skill_read hint.
            let only = search("zebra", &specs, &skills, &[]);
            assert!(
                only.hits.iter().all(|h| h.is_skill),
                "{mode:?}: {:?}",
                only.hits
            );
            assert_eq!(
                only.text,
                "Skill zebra_guide (read with skill_read, only for tasks with several steps): Zebra steps.",
                "{mode:?}"
            );
        }
    }

    #[test]
    fn weather_query_finds_web_search() {
        let specs = model_specs();
        let skills = shipped_skills();
        let weather = search("weather", &specs, &skills, &[]);
        let weather_names: Vec<&str> = weather.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(weather_names.contains(&"web"), "{weather_names:?}");

        let news = search("news", &specs, &skills, &[]);
        let news_names: Vec<&str> = news.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(news_names.contains(&"web"), "{news_names:?}");
    }

    #[test]
    fn open_app_and_skill_steps_queries_find_expected_tools() {
        let specs = model_specs();
        let skills = shipped_skills();
        for q in ["open the camera", "open app"] {
            let res = search(q, &specs, &skills, &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(names.contains(&"open_app"), "{q}: {names:?}");
        }
        let skill_res = search("skill steps", &specs, &skills, &[]);
        let skill_names: Vec<&str> = skill_res.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(skill_names.contains(&"skill_read"), "{skill_names:?}");
    }

    #[test]
    fn stems_trailing_s_and_ignores_punctuation_and_case() {
        let specs = model_specs();
        let skills = shipped_skills();
        let res = search("TIMERS, alarms!", &specs, &skills, &[]);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(names.contains(&"clock"), "{names:?}");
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
        let res = search("widget", &specs, &[], &[]);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert_eq!(names, vec!["alpha", "beta"]);
    }

    #[test]
    fn every_tool_has_keywords() {
        let specs = model_specs();
        let spec_names: HashSet<&str> = specs
            .iter()
            .map(|s| s.name.as_str())
            .filter(|n| *n != "search_tools")
            .collect();
        let kw_names: HashSet<&str> = KEYWORDS.iter().map(|(name, _)| *name).collect();
        assert_eq!(
            kw_names.len(),
            KEYWORDS.len(),
            "duplicate entries in KEYWORDS"
        );
        assert_eq!(
            kw_names, spec_names,
            "KEYWORDS must cover every model tool except search_tools"
        );
        for (name, words) in KEYWORDS {
            // A merged tool stands for several older tools; toggle covers 9 setting names.
            let max = if crate::merged_tools::MERGED_TOOLS.contains(name) {
                16
            } else if *name == "toggle" {
                10
            } else {
                6
            };
            assert!(
                (2..=max).contains(&words.len()),
                "{name} should have 2-{max} keywords, got {}",
                words.len()
            );
            for w in *words {
                assert!(
                    !w.is_empty() && w.chars().all(|c| c.is_ascii_lowercase()),
                    "{name}: keyword {w:?} must be a single lowercase word"
                );
            }
        }
    }

    #[test]
    fn typical_queries_find_merged_tools() {
        let specs = crate::tool_specs::model_specs();
        let skills = shipped_skills();
        let cases = [
            ("set an alarm", "clock"),
            ("timer", "clock"),
            ("wake me up at 7", "clock"),
            ("remind me later", "clock"),
            ("turn on wifi", "toggle"),
            ("bluetooth", "toggle"),
            ("turn on the torch", "flashlight"),
            ("volume", "display_sound"),
            ("brightness", "display_sound"),
            ("battery", "device_info"),
            ("settings", "open_settings"),
            ("find my resume pdf", "files"),
            ("files", "files"),
            ("screenshot", "files"),
            ("best pizza near me", "maps"),
            ("directions", "maps"),
            ("weather", "web"),
            ("news", "web"),
            ("web search", "web"),
            ("calendar", "calendar"),
            ("what's on my schedule today", "calendar"),
            ("save a note", "notes"),
            ("delete note", "notes"),
            ("what's on my screen", "read_screen"),
            ("read this screen", "read_screen"),
            // Best-match rule (T = 1.7): whatsapp (summarize + chat, 8.580) beats read_screen (screen, 2.959) by ~2.9x.
            ("summarize this chat on screen", "whatsapp"),
        ];
        for (q, expected) in cases {
            let res = search(q, &specs, &skills, &[]);
            let tools: Vec<&str> = res
                .hits
                .iter()
                .filter(|h| !h.is_skill)
                .map(|h| h.name.as_str())
                .collect();
            assert!(
                tools.contains(&expected),
                "query {q:?}: expected {expected} in {tools:?}"
            );
            for h in res.hits.iter().filter(|h| !h.is_skill) {
                assert!(
                    specs.iter().any(|s| s.name == h.name),
                    "{q:?}: {} is not a model tool",
                    h.name
                );
            }
        }
    }

    #[test]
    fn time_query_finds_get_time() {
        let specs = model_specs();
        let res = search("time", &specs, &[], &[]);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert!(names.contains(&"get_time"), "{names:?}");
    }

    #[test]
    fn everyday_words_find_tools() {
        let specs = model_specs();
        let cases = [
            ("wake me up at 7", "clock"),
            ("turn on the torch", "flashlight"),
            ("what's on my schedule today", "calendar"),
            ("text my brother", "message"),
            ("ring mom", "phone_call"),
        ];
        for (query, expected) in cases {
            let res = search(query, &specs, &[], &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(
                names.contains(&expected),
                "query {query:?}: expected {expected} in {names:?}"
            );
        }
    }

    #[test]
    fn notification_queries_find_notifications_tool() {
        let specs = model_specs();
        let skills = shipped_skills();
        for q in [
            "missed",
            "notifications",
            "suggest a reply",
            "inbox",
            "unread",
        ] {
            let res = search(q, &specs, &skills, &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(
                names.contains(&"notifications"),
                "query {q:?}: expected notifications in {names:?}"
            );
        }
    }

    #[test]
    fn result_line_lists_arguments() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                crate::turn::tools::set_found_tools_call_mode_for_test(None);
            }
        }
        let _reset = Reset;
        crate::turn::tools::set_found_tools_call_mode_for_test(Some(
            crate::turn::tools::FoundToolsMode::CallableLazy,
        ));
        let specs = model_specs();
        let res = search("timer", &specs, &[], &[]);
        let lines: Vec<&str> = res.text.lines().collect();
        assert!(
            lines.contains(&"Call clock(action: one of alarm|timer|reminder, required — What to do; time: string — Alarm or reminder time, e.g. 7am, tomorrow 9am; seconds: integer — Timer length in seconds, e.g. 120; text: string — Label, or what to remind): Clock: alarm (time of day), timer (countdown), reminder (date and time)."),
            "unexpected lines: {lines:?}"
        );
        let time_res = search("time", &specs, &[], &[]);
        let time_lines: Vec<&str> = time_res.text.lines().collect();
        assert!(
            time_lines.iter().any(|l| l
                .strip_prefix("Best match: ")
                .unwrap_or(l)
                .starts_with("Call get_time(): ")),
            "unexpected time lines: {time_lines:?}"
        );
    }

    #[test]
    fn result_line_lists_enum_values() {
        let specs = all_specs();
        let flash = specs.iter().find(|s| s.name == "flashlight").unwrap();
        assert_eq!(
            format_tool_line(flash),
            "Call flashlight(state: one of on|off, required — Flashlight state): Turn the flashlight on or off."
        );
        let ds = specs.iter().find(|s| s.name == "display_sound").unwrap();
        assert_eq!(
            format_tool_line(ds),
            "Call display_sound(action: one of brightness_up|brightness_down|brightness_set|volume_up|volume_down|volume_set|mute, required — Action to perform; level: integer — Percentage 0-100 for brightness_set or volume_set; stream: one of media|alarm — Audio stream (default media)): Adjust screen brightness or media/alarm volume."
        );
    }

    #[test]
    fn tool_hit_hides_skill_lines_but_keeps_hits() {
        let specs = vec![ToolSpec {
            name: "alpha".into(),
            description: "Widget helper".into(),
            params: vec![],
            direct_reply: false,
            direct_text: false,
        }];
        let skills = vec![Skill {
            id: "widget_guide".into(),
            name: "Widget guide".into(),
            description: "Widget guide description.".into(),
            tools: vec!["alpha".into()],
            examples: Vec::new(),
            search: Vec::new(),
            body: "1. Do widget.".into(),
        }];
        // Skill scores higher (matches id + name + description), tool only matches description.
        let res = search("widget guide", &specs, &skills, &[]);
        let lines: Vec<&str> = res.text.lines().collect();
        assert_eq!(lines, vec!["Call alpha(): Widget helper"]);
        let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
        assert_eq!(names, vec!["widget_guide", "alpha"]);
    }

    #[test]
    fn tool_hits_capped() {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                set_max_tool_hits_for_test(None);
            }
        }
        let _reset = Reset;
        let specs = model_specs();
        let skills = shipped_skills();

        // With a cap of 5 (no skills filling MAX_HITS), a broad query has more than 2 tool hits.
        set_max_tool_hits_for_test(Some(5));
        let uncapped = search("open", &specs, &[], &[]);
        let uncapped_calls = uncapped
            .text
            .lines()
            .filter(|l| l.starts_with("Call "))
            .count();
        assert!(
            uncapped_calls > 2,
            "expected > 2 Call lines at cap 5 for 'open', got:\n{}",
            uncapped.text
        );

        set_max_tool_hits_for_test(Some(2));
        let capped = search("open", &specs, &[], &[]);
        let capped_calls = capped
            .text
            .lines()
            .filter(|l| l.starts_with("Call "))
            .count();
        assert!(
            capped_calls <= 2,
            "query 'open' (no skills) exceeded cap of 2 Call lines ({capped_calls}):\n{}",
            capped.text
        );
        for q in ["flashlight", "open", "note"] {
            let res = search(q, &specs, &skills, &[]);
            let call_lines = res.text.lines().filter(|l| l.starts_with("Call ")).count();
            assert!(
                call_lines <= 2,
                "query {q:?} exceeded cap of 2 Call lines ({call_lines}):\n{}",
                res.text
            );
            assert!(
                res.hits.len() <= MAX_HITS,
                "query {q:?} exceeded MAX_HITS ({}): {:?}",
                res.hits.len(),
                res.hits
            );
        }
    }

    fn test_app(label: &str, is_work: bool) -> AppSearchItem {
        AppSearchItem {
            id: format!("pkg.{label}/Main#{}", if is_work { 10 } else { 0 }),
            label: label.into(),
            search_key: crate::app_search::normalize(label),
            is_work,
        }
    }

    #[test]
    fn app_name_finds_open_app() {
        let specs = model_specs();
        let skills = shipped_skills();
        let apps = vec![test_app("Calculator", false), test_app("Spotify", false)];

        let calc = search("calculator", &specs, &skills, &apps);
        assert_eq!(
            calc.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "calculator should put open_app first: {:?}",
            calc.hits
        );
        let first_line = calc.text.lines().next().unwrap_or("");
        assert!(
            first_line.ends_with(" Installed app matching your search: Calculator."),
            "unexpected calculator line: {first_line:?}"
        );

        let spot = search("spotify", &specs, &skills, &apps);
        assert_eq!(
            spot.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "spotify should put open_app first: {:?}",
            spot.hits
        );
        let first_line = spot.text.lines().next().unwrap_or("");
        assert!(
            first_line.ends_with(" Installed app matching your search: Spotify."),
            "unexpected spotify line: {first_line:?}"
        );

        // Work apps match like any other.
        let work_apps = vec![test_app("Slack", true)];
        let slack = search("slack", &specs, &skills, &work_apps);
        assert_eq!(
            slack.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "work app should match: {:?}",
            slack.hits
        );
        assert!(slack
            .text
            .lines()
            .next()
            .unwrap_or("")
            .ends_with(" Installed app matching your search: Slack."));

        // Duplicate labels (personal + work) are listed once; at most 2 labels total.
        let many = vec![
            test_app("Calculator", false),
            test_app("Calculator", true),
            test_app("Spotify", false),
            test_app("Notion", false),
        ];
        let multi = search("calculator spotify notion", &specs, &skills, &many);
        let first_line = multi.text.lines().next().unwrap_or("");
        assert!(
            first_line.ends_with(" Installed app matching your search: Calculator, Spotify."),
            "expected at most 2 deduplicated labels: {first_line:?}"
        );
    }

    #[test]
    fn app_match_ignores_common_words() {
        let specs = model_specs();
        let skills = shipped_skills();
        let apps = vec![
            test_app("Notes", false),
            test_app("Call Recorder", false),
            test_app("Set Reminder", false),
            test_app("The Weather", false),
            test_app("YouTube", false),
        ];

        let note = search("save a note", &specs, &skills, &apps);
        assert_ne!(
            note.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "Notes app must not hijack 'save a note':\n{}",
            note.text
        );
        assert!(!note.text.contains("Installed app matching your search:"));

        let show_notes = search("show my notes", &specs, &skills, &apps);
        assert_ne!(
            show_notes.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "Notes app must not hijack 'show my notes':\n{}",
            show_notes.text
        );

        let call = search("call mom", &specs, &skills, &apps);
        assert_ne!(
            call.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "Call Recorder must not hijack 'call mom':\n{}",
            call.text
        );
        assert_eq!(
            call.hits
                .iter()
                .find(|h| !h.is_skill)
                .map(|h| h.name.as_str()),
            Some("phone_call"),
            "Call Recorder must not hijack 'call mom':\n{}",
            call.text
        );
        assert!(!call.text.contains("Installed app matching your search:"));

        let set_q = search("set the alarm", &specs, &skills, &apps);
        assert!(!set_q.text.contains("Installed app matching your search:"));

        let yt = search("youtube", &specs, &skills, &apps);
        assert_ne!(
            yt.hits.first().map(|h| h.name.as_str()),
            Some("open_app"),
            "YouTube app must not hijack youtube tool query:\n{}",
            yt.text
        );
    }

    #[test]
    fn no_apps_no_change() {
        let specs = model_specs();
        let skills = shipped_skills();
        let calc = search("calculator", &specs, &skills, &[]);
        assert!(calc.hits.is_empty());
        assert_eq!(calc.text, NO_MATCH);
    }

    #[test]
    fn stem_rules_and_exceptions() {
        // 1. ies -> y (never < 3 letters; short words fall through to rule 5)
        assert_eq!(stem("batteries"), "battery");
        assert_eq!(stem("flies"), "fly");
        assert_eq!(stem("ties"), "tie");
        // 2. ing -> "" (+ 6. doubled consonant, keeping l/s/z)
        assert_eq!(stem("calling"), "call");
        assert_eq!(stem("playing"), "play");
        assert_eq!(stem("stopping"), "stop");
        assert_eq!(stem("running"), "run");
        assert_eq!(stem("scrolling"), "scroll");
        assert_eq!(stem("bring"), "bring");
        // 3. ed -> "" (+ 6. doubled consonant, keeping l/s/z)
        assert_eq!(stem("reminded"), "remind");
        assert_eq!(stem("stopped"), "stop");
        assert_eq!(stem("missed"), "miss");
        assert_eq!(stem("added"), "add");
        assert_eq!(stem("used"), "used");
        // 4. es -> "" only after s, x, z, ch, sh
        assert_eq!(stem("boxes"), "box");
        assert_eq!(stem("buses"), "bus");
        assert_eq!(stem("buzzes"), "buzz");
        assert_eq!(stem("watches"), "watch");
        assert_eq!(stem("pushes"), "push");
        assert_eq!(stem("notes"), "note");
        // 5. s -> "" not after ss
        assert_eq!(stem("timers"), "timer");
        assert_eq!(stem("address"), "address");
        assert_eq!(stem("sms"), "sms");
        // Never stemmed
        for word in ["news", "bus", "this", "morning", "evening", "during"] {
            assert_eq!(stem(word), word, "never stem {word}");
        }
        // Hyphenated words indexed both split and joined
        assert_eq!(tokenize("wi-fi"), vec!["wi", "fi", "wifi"]);
    }

    #[test]
    fn stopwords_filtered_and_set_an_alarm_skips_open_app() {
        for kept in [
            "call", "time", "back", "play", "open", "send", "set", "turn",
        ] {
            assert!(!STOP_WORDS.contains(&kept), "{kept} must not be a stopword");
        }
        let specs = model_specs();
        let skills = shipped_skills();
        let only_stops = search("what is the", &specs, &skills, &[]);
        assert!(only_stops.hits.is_empty());
        assert_eq!(only_stops.text, NO_MATCH);

        let alarm = search("set an alarm", &specs, &skills, &[]);
        let tools: Vec<&str> = alarm
            .hits
            .iter()
            .filter(|h| !h.is_skill)
            .map(|h| h.name.as_str())
            .collect();
        assert!(tools.contains(&"clock"), "{tools:?}");
        assert!(
            !tools.contains(&"open_app"),
            "set an alarm must not return open_app: {tools:?}"
        );
    }

    const SEARCH_QUALITY_CASES: &[(&str, &str)] = &[
        ("timer", "clock"),
        ("set a timer for 5 minutes", "clock"),
        ("set an alarm", "clock"),
        ("wake me up at 7", "clock"),
        ("remind me to call mom later", "clock"),
        ("turn on the torch", "flashlight"),
        ("flashlight", "flashlight"),
        ("make the screen brighter", "display_sound"),
        ("turn the volume up", "display_sound"),
        ("turn off bluetooth", "toggle"),
        ("how much battery is left", "device_info"),
        ("do not disturb", "toggle"),
        ("turn on dnd", "toggle"),
        ("dark mode", "toggle"),
        ("turn off mobile data", "toggle"),
        ("turn on silent mode", "toggle"),
        ("how much storage is free", "device_info"),
        ("what time is it", "get_time"),
        ("what is the date today", "get_time"),
        ("what day is it", "get_time"),
        ("save a note", "notes"),
        ("add milk to my shopping list", "notes"),
        ("show my notes", "notes"),
        ("what's on my calendar", "calendar"),
        ("book a meeting tomorrow", "calendar"),
        ("any appointments today", "calendar"),
        ("call mom", "phone_call"),
        ("dial 911", "phone_call"),
        ("calling dad", "phone_call"),
        ("text john", "message"),
        ("send an sms to sara", "message"),
        ("send a whatsapp message to mom", "whatsapp"),
        ("summarize my whatsapp chat", "whatsapp"),
        ("send an email to my boss", "send_email"),
        ("compose a mail", "send_email"),
        ("what did I miss", "notifications"),
        ("read my unread notifications", "notifications"),
        ("any missed alerts", "notifications"),
        ("play some music", "media"),
        ("pause the song", "media"),
        ("play a youtube video", "youtube"),
        ("watch cat videos", "youtube"),
        ("directions to the airport", "maps"),
        ("navigate home", "maps"),
        ("restaurants nearby", "maps"),
        ("how is the traffic", "maps"),
        ("weather today", "web"),
        ("search the web for rust", "web"),
        ("latest news", "web"),
        ("open this link", "open_link"),
        ("open the browser url", "open_link"),
        ("find my pdf", "files"),
        ("show my downloads", "files"),
        ("find the screenshot from yesterday", "files"),
        ("what's on my screen", "read_screen"),
        ("tap the send button", "use_app"),
        ("scroll down", "use_app"),
        ("launch the camera", "open_app"),
        ("forget my address", "forget"),
        ("run my morning routine every day", "schedule_task"),
    ];

    const MODEL_STYLE_CASES: &[(&str, &str)] = &[
        ("screen brightness", "display_sound"),
        ("brightness", "display_sound"),
        ("torch", "flashlight"),
        ("save note", "notes"),
        ("downloads", "files"),
        ("calendar", "calendar"),
        ("calendar today", "calendar"),
        ("volume", "display_sound"),
        ("screen", "read_screen"),
        ("send message", "message"),
        ("whatsapp message", "whatsapp"),
        ("call", "phone_call"),
        ("timer", "clock"),
        ("alarm", "clock"),
        ("weather", "web"),
        ("note", "notes"),
        ("open app", "open_app"),
        ("missed notifications", "notifications"),
        ("play music", "media"),
        ("directions", "maps"),
        ("brightness_up", "display_sound"),
        ("flashlight on", "flashlight"),
        ("read screen", "read_screen"),
        ("youtube video", "youtube"),
        ("reply", "notifications"),
        ("whatsapp notifications", "notifications"),
        ("suggest reply", "notifications"),
        ("unread messages", "notifications"),
        ("reply whatsapp", "whatsapp"),
        ("send whatsapp", "whatsapp"),
        ("summarize chat", "whatsapp"),
        ("text mom", "message"),
        ("message mom", "message"),
    ];

    #[test]
    fn search_quality_table() {
        let specs = model_specs();
        let skills = shipped_skills();

        let mut passed = 0usize;
        let mut misses = Vec::new();
        for &(query, expected) in SEARCH_QUALITY_CASES {
            let res = search(query, &specs, &skills, &[]);
            let got = res
                .hits
                .iter()
                .find(|h| !h.is_skill)
                .map(|h| h.name.clone());
            if got.as_deref() == Some(expected) {
                passed += 1;
            } else {
                misses.push((query, expected, got));
            }
        }
        let baseline_misses = [
            "make the screen brighter",
            "what time is it",
            "what is the date today",
            "what day is it",
            "what's on my calendar",
            "calling dad",
            "how is the traffic",
            "tap the send button",
        ];
        println!("top-1: {passed}/{}", SEARCH_QUALITY_CASES.len());
        for (query, expected, got) in &misses {
            println!("  MISS: {query:?} -> expected {expected}, got {got:?}");
        }
        let regressions: Vec<_> = misses
            .iter()
            .filter(|(query, _, _)| !baseline_misses.contains(query))
            .collect();
        assert!(
            regressions.is_empty(),
            "queries that passed in baseline now miss: {regressions:?}"
        );
        assert!(
            passed >= 53,
            "expected top-1 >= 53/{}, got {passed}/{}",
            SEARCH_QUALITY_CASES.len(),
            SEARCH_QUALITY_CASES.len()
        );
    }

    #[test]
    fn model_style_queries() {
        let specs = model_specs();
        let skills = shipped_skills();

        let mut passed = 0usize;
        let mut misses = Vec::new();
        for &(query, expected) in MODEL_STYLE_CASES {
            let res = search(query, &specs, &skills, &[]);
            let got = res
                .hits
                .iter()
                .find(|h| !h.is_skill)
                .map(|h| h.name.clone());
            if got.as_deref() == Some(expected) {
                passed += 1;
            } else {
                misses.push((query, expected, got));
            }
        }
        println!("model-style top-1: {passed}/{}", MODEL_STYLE_CASES.len());
        for (query, expected, got) in &misses {
            println!("  MISS: {query:?} -> expected {expected}, got {got:?}");
        }
        assert!(
            misses.is_empty(),
            "model-style query misses ({passed}/{}): {misses:?}",
            MODEL_STYLE_CASES.len()
        );
    }

    #[test]
    fn print_score_ratios() {
        let specs = model_specs();
        let skills = shipped_skills();
        println!(
            "| table | query | top | top_score | second | second_score | ratio | named_rule |"
        );
        println!("|---|---|---|---|---|---|---|---|");
        for (table, cases) in [
            ("search_quality", SEARCH_QUALITY_CASES),
            ("model_style", MODEL_STYLE_CASES),
        ] {
            for &(query, _) in cases {
                let q_tokens = unique_tokens(query);
                let (ranked, named_tools) = rank_entries(&q_tokens, &specs, &skills, None);
                let named_rule = if named_tools.len() == 1 {
                    named_tools[0]
                } else {
                    "-"
                };
                let tools: Vec<&RankedHit> = ranked.iter().filter(|r| !r.hit.is_skill).collect();
                let (top_name, top_score) = tools
                    .first()
                    .map(|r| (r.hit.name.as_str(), r.score))
                    .unwrap_or(("-", 0.0));
                let (sec_name, sec_score) = tools
                    .get(1)
                    .map(|r| (r.hit.name.as_str(), r.score))
                    .unwrap_or(("-", 0.0));
                let ratio = if tools.len() >= 2 && sec_score > 0.0 {
                    format!("{:.3}", top_score / sec_score)
                } else if tools.len() == 1 {
                    "inf".to_string()
                } else {
                    "-".to_string()
                };
                println!(
                    "| {table} | {query} | {top_name} | {top_score:.3} | {sec_name} | {sec_score:.3} | {ratio} | {named_rule} |"
                );
            }
        }
        println!("\nKeep-both set (exact):");
        for query in [
            "unread messages",
            "send message",
            "open app",
            "whatsapp notifications",
            "reply",
            "latest messages",
            "pause the song",
        ] {
            let q_tokens = unique_tokens(query);
            let (ranked, named_tools) = rank_entries(&q_tokens, &specs, &skills, None);
            let tools: Vec<&RankedHit> = ranked.iter().filter(|r| !r.hit.is_skill).collect();
            let top = &tools[0];
            let sec = tools.get(1);
            let ratio = sec.map(|s| top.score / s.score).unwrap_or(f64::INFINITY);
            println!(
                "  {query:?}: top={} ({:.6}), second={} ({:.6}), ratio={:.6}, named={:?}",
                top.hit.name,
                top.score,
                sec.map(|s| s.hit.name.as_str()).unwrap_or("-"),
                sec.map(|s| s.score).unwrap_or(0.0),
                ratio,
                named_tools
            );
        }
    }

    #[test]
    fn named_single_token_tool_stands_alone() {
        let specs = model_specs();
        let skills = shipped_skills();
        let tool_names = |q: &str, apps: &[AppSearchItem]| -> Vec<String> {
            search(q, &specs, &skills, apps)
                .hits
                .into_iter()
                .filter(|h| !h.is_skill)
                .map(|h| h.name)
                .collect()
        };

        assert_eq!(tool_names("WhatsApp send message", &[]), vec!["whatsapp"]);
        assert_eq!(tool_names("whatsapp messages", &[]), vec!["whatsapp"]);
        assert_eq!(tool_names("youtube video", &[]), vec!["youtube"]);

        // Generic single-token tool names never trigger the stand-alone rule on their own.
        let send_msg = tool_names("send message", &[]);
        assert_eq!(send_msg.first().map(String::as_str), Some("message"));
        assert!(send_msg.len() > 1, "expected normal ranking: {send_msg:?}");

        // Two non-generic single-token tool names keep normal ranking.
        let wa_notif = tool_names("whatsapp notifications", &[]);
        assert_eq!(wa_notif, vec!["notifications", "whatsapp"]);

        // No single-token tool name in query leaves ranking unchanged.
        let play_music = tool_names("play music", &[]);
        assert_eq!(play_music.first().map(String::as_str), Some("media"));

        // Installed-app open_app rule takes priority over stand-alone filtering.
        let apps = vec![test_app("Slack", false)];
        let slack_cal = tool_names("slack calendar", &apps);
        assert_eq!(slack_cal, vec!["open_app", "calendar"]);

        // Skills stay in hits when a named tool stands alone.
        let mut with_skill = skills.clone();
        with_skill.push(Skill {
            id: "whatsapp_guide".into(),
            name: "WhatsApp guide".into(),
            description: "Guide for whatsapp steps.".into(),
            tools: vec!["whatsapp".into()],
            examples: Vec::new(),
            search: Vec::new(),
            body: "1. Use whatsapp.".into(),
        });
        let res = search("WhatsApp send message", &specs, &with_skill, &[]);
        let tools: Vec<&str> = res
            .hits
            .iter()
            .filter(|h| !h.is_skill)
            .map(|h| h.name.as_str())
            .collect();
        assert_eq!(tools, vec!["whatsapp"]);
        assert!(res
            .hits
            .iter()
            .any(|h| h.is_skill && h.name == "whatsapp_guide"));
    }

    #[test]
    fn best_match_threshold_and_prefix() {
        let specs = model_specs();
        let skills = shipped_skills();
        let tool_names = |q: &str| -> Vec<String> {
            search(q, &specs, &skills, &[])
                .hits
                .into_iter()
                .filter(|h| !h.is_skill)
                .map(|h| h.name)
                .collect()
        };

        // Single clear winners return one tool with no "Best match: " prefix.
        for (q, expected) in [
            ("read unread notifications", "notifications"),
            ("torch", "flashlight"),
            ("screen brightness", "display_sound"),
            ("text mom", "message"),
            ("play music", "media"),
        ] {
            let res = search(q, &specs, &skills, &[]);
            let tools: Vec<&str> = res
                .hits
                .iter()
                .filter(|h| !h.is_skill)
                .map(|h| h.name.as_str())
                .collect();
            assert_eq!(tools, vec![expected], "{q:?}: {tools:?}");
            assert!(
                !res.text.starts_with("Best match: "),
                "{q:?} should not have Best match prefix:\n{}",
                res.text
            );
        }

        // Ambiguous keep-both queries return 2 tools, prefixing only the first line.
        for q in [
            "reply",
            "whatsapp notifications",
            "open app",
            "send message",
            "unread messages",
            "latest messages",
            "pause the song",
        ] {
            let res = search(q, &specs, &skills, &[]);
            let tools = tool_names(q);
            assert_eq!(tools.len(), 2, "{q:?}: expected 2 tools, got {tools:?}");
            let lines: Vec<&str> = res.text.lines().collect();
            assert_eq!(lines.len(), 2, "{q:?}: expected 2 lines:\n{}", res.text);
            assert!(
                lines[0].starts_with("Best match: Call "),
                "{q:?}: first line missing Best match prefix:\n{}",
                res.text
            );
            assert!(
                !lines[1].starts_with("Best match: "),
                "{q:?}: second line must not have Best match prefix:\n{}",
                res.text
            );
        }
    }

    #[test]
    fn why_reports_rule_ranked_ratio_and_extras() {
        let specs = model_specs();
        let skills = shipped_skills();

        let bright = search("screen brightness", &specs, &skills, &[]);
        assert_eq!(bright.why.rule, SearchRule::BestMatch);
        assert!(!bright.why.recalled);
        assert!(bright.why.named.is_none());
        assert!(bright.why.app.is_none());
        assert!(bright.why.ranked.len() <= 4);
        assert_eq!(bright.why.ranked[0].0, "display_sound");
        assert_eq!(bright.why.ranked[1].0, "read_screen");
        let bright_trace = bright.why.format_trace();
        assert!(
            bright_trace.starts_with("rule=best_match ranked=display_sound:"),
            "{bright_trace}"
        );
        assert!(bright_trace.contains(" ratio="), "{bright_trace}");
        assert!(!bright_trace.contains("named="), "{bright_trace}");
        assert!(!bright_trace.contains("app="), "{bright_trace}");

        let wa = search("WhatsApp send message", &specs, &skills, &[]);
        assert_eq!(wa.why.rule, SearchRule::NamedTool);
        assert_eq!(wa.why.named.as_deref(), Some("whatsapp"));
        assert!(wa.why.app.is_none());
        assert!(wa.why.ranked.len() >= 2 && wa.why.ranked.len() <= 4);
        let wa_trace = wa.why.format_trace();
        assert!(
            wa_trace.starts_with("rule=named_tool ranked="),
            "{wa_trace}"
        );
        assert!(wa_trace.ends_with(" named=whatsapp"), "{wa_trace}");

        let reply = search("reply", &specs, &skills, &[]);
        assert_eq!(reply.why.rule, SearchRule::Ranked);
        assert!(reply.why.named.is_none());
        assert!(reply.why.app.is_none());
        let reply_trace = reply.why.format_trace();
        assert!(
            reply_trace.starts_with("rule=ranked ranked="),
            "{reply_trace}"
        );
        assert!(reply_trace.ends_with(" ratio=1.00"), "{reply_trace}");

        let none = search("zzzz", &specs, &skills, &[]);
        assert_eq!(none.why.rule, SearchRule::NoMatch);
        assert!(none.why.ranked.is_empty());
        assert_eq!(none.why.ratio, None);
        assert_eq!(none.why.format_trace(), "rule=no_match ranked= ratio=-");

        let apps = vec![test_app("Calculator", false)];
        let calc = search("calculator", &specs, &skills, &apps);
        assert_eq!(calc.why.rule, SearchRule::OpenApp);
        assert_eq!(calc.why.app.as_deref(), Some("Calculator"));
        assert!(calc.why.named.is_none());
        assert_eq!(
            calc.why.format_trace(),
            "rule=open_app ranked= ratio=- app=Calculator"
        );
    }
    #[test]
    fn scheduling_requests_offer_schedule() {
        let specs = model_specs();
        let skills = shipped_skills();
        for q in [
            "every night at 10 send mom goodnight on whatsapp",
            "whenever mom messages me reply that i'm asleep",
            "every morning give me work news",
            "remind me every night to send mom goodnight",
        ] {
            let res = search(q, &specs, &skills, &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(
                names.contains(&"schedule_task") || names.contains(&"schedule"),
                "{q:?}: {names:?}"
            );
        }
    }

    #[test]
    fn rule_management_requests_find_new_tools() {
        let specs = model_specs();
        let skills = shipped_skills();
        for (q, want) in [
            ("what rules do I have", "list_rules"),
            ("pause the news digest rule", "change_rule"),
            ("move my scheduled rule to 6:30", "change_rule"),
            ("delete the scheduled price watch rule", "delete_rule"),
        ] {
            let res = search(q, &specs, &skills, &[]);
            let names: Vec<&str> = res.hits.iter().map(|h| h.name.as_str()).collect();
            assert!(names.contains(&want), "{q:?}: want {want}, got {names:?}");
        }
    }
}
