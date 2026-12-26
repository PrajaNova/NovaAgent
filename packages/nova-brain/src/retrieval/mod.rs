use nova_ports::Embedder;
use nova_types::{LlmError, Skill, ToolSpec};

use crate::{merged_tools, search_tools};

/// Kind of entry in the retrieval catalog.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EntryKind {
    Skill,
    ToolGroup,
    Tool,
}

impl EntryKind {
    pub fn is_skill(self) -> bool {
        self == Self::Skill
    }
}

/// One searchable tool, merged tool group, or skill in the retrieval catalog.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CatalogEntry {
    pub id: String,
    pub kind: EntryKind,
    pub text: String,
    pub examples: Vec<String>,
    pub tools: Vec<String>,
}

/// Scoring weights and selection cutoffs for hybrid embedding + BM25 retrieval.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RetrievalConfig {
    pub t_hi: f32,
    pub r: f32,
    pub d: f32,
    pub t_lo: f32,
    pub w_emb: f32,
    pub w_bm25: f32,
}

impl Default for RetrievalConfig {
    fn default() -> Self {
        Self {
            t_hi: 0.6,
            r: 1.3,
            d: 0.1,
            t_lo: 0.35,
            w_emb: 0.7,
            w_bm25: 0.3,
        }
    }
}

/// A catalog entry scored for one query.
#[derive(Debug, Clone, PartialEq)]
pub struct ScoredEntry<'a> {
    pub entry: &'a CatalogEntry,
    pub score: f32,
    pub cosine: f32,
    pub bm25: f32,
}

/// Pre-embedded catalog built once from model-facing tool specs and parsed skills.
pub struct CatalogIndex {
    entries: Vec<CatalogEntry>,
    specs: Vec<ToolSpec>,
    skills: Vec<Skill>,
    /// Flat embedding storage; `ranges[i]` indexes the vectors for `entries[i]`
    /// (first is `text`, followed by each entry in `examples`).
    vectors: Vec<Vec<f32>>,
    ranges: Vec<(usize, usize)>,
}

/// Example requests for each model-facing tool (excluding `search_tools`).
const TOOL_EXAMPLES: &[(&str, &[&str])] = &[
    (
        "open_app",
        &[
            "launch the camera",
            "switch over to calculator",
            "pull up spotify app",
            "start the settings app",
        ],
    ),
    (
        "use_app",
        &[
            "scroll down inside instagram",
            "tap the search bar in amazon",
            "type my order number into the tracking app",
            "hit checkout button inside the food app",
        ],
    ),
    (
        "phone_call",
        &[
            "ring grandma on the phone",
            "dial the dentist office number",
            "place a voice call to rohan",
            "call +1 555 0148",
        ],
    ),
    (
        "message",
        &[
            "send an sms to chris saying almost home",
            "shoot a text message to tara",
            "text dad I picked up bread",
            "drop a regular sms to +1 555 0123",
        ],
    ),
    (
        "send_email",
        &[
            "compose an email to hr about leave",
            "draft a mail to sam@example.com",
            "send a work email with subject invoice",
            "write an email asking about delivery",
        ],
    ),
    (
        "clock",
        &[
            "buzz me awake at six forty five",
            "countdown ten minutes for pasta",
            "nudge me to take vitamins at noon",
            "set a kitchen timer for four minutes",
        ],
    ),
    (
        "calendar",
        &[
            "put physio session on thursday afternoon",
            "check what meetings I have this week",
            "add birthday dinner to saturday evening",
            "show tomorrow agenda",
        ],
    ),
    (
        "web",
        &[
            "search latest f1 race standings",
            "read the webpage at https://example.com/news",
            "check live weather forecast for berlin",
            "google current euro to dollar rate",
        ],
    ),
    (
        "maps",
        &[
            "find the nearest petrol pump",
            "guide me to the train station by car",
            "compare transit and walking time downtown",
            "show nearby pharmacy on the map",
        ],
    ),
    (
        "open_link",
        &[
            "open https://example.org/docs",
            "load this url in the browser",
            "launch the webpage link I pasted",
            "follow https://example.net/article",
        ],
    ),
    (
        "media",
        &[
            "skip ahead to the next song",
            "pause the music playback",
            "go back to the previous track",
            "resume audio playing",
        ],
    ),
    (
        "open_settings",
        &[
            "open the airplane mode settings page",
            "jump to hotspot settings",
            "show developer options screen",
            "go to display settings page",
        ],
    ),
    (
        "flashlight",
        &[
            "switch on the rear torch",
            "kill the flashlight lamp",
            "turn the phone torch off",
            "light up the flashlight",
        ],
    ),
    (
        "display_sound",
        &[
            "dim the screen brightness",
            "bump media volume up",
            "mute the phone audio",
            "set alarm volume to seventy percent",
        ],
    ),
    (
        "notes",
        &[
            "jot down spare bulb size",
            "show all my saved memos",
            "remove note id three",
            "save a quick note about gift ideas",
        ],
    ),
    (
        "forget",
        &[
            "forget my old workplace name",
            "erase what you remember about my cat",
            "drop my previous phone number from memory",
            "stop remembering my favorite coffee order",
        ],
    ),
    (
        "schedule_task",
        &[
            "every weekday at eight give me a news digest",
            "whenever mom texts on whatsapp reply driving now",
            "automate a daily ten pm check-in message",
            "set up a repeating friday summary rule",
        ],
    ),
    (
        "list_rules",
        &[
            "show my saved scheduled rules",
            "what automated routines are active",
            "list every repeating rule I set up",
            "when does my morning rule run next",
        ],
    ),
    (
        "change_rule",
        &[
            "pause my evening text rule",
            "resume the weekday briefing routine",
            "move the morning summary rule to nine",
            "update the wording on my bedtime rule",
        ],
    ),
    (
        "delete_rule",
        &[
            "delete my daily weather rule",
            "remove the night check-in automation",
            "cancel the repeating monday summary rule",
            "stop and erase the bedtime reply rule",
        ],
    ),
    (
        "files",
        &[
            "find my latest screenshot",
            "save this checklist as a pdf file",
            "read the text in my lease document",
            "delete old pdf files from downloads",
        ],
    ),
    (
        "device_info",
        &[
            "check remaining battery percentage",
            "how much free storage is left",
            "is the phone running warm",
            "what android version am I on",
        ],
    ),
    (
        "toggle",
        &[
            "switch bluetooth off",
            "enable dark mode",
            "turn on do not disturb",
            "disable auto rotation",
        ],
    ),
    (
        "notifications",
        &[
            "give me a summary of unread alerts",
            "read new notifications from mom",
            "suggest replies to the latest notification",
            "send option two to that alert",
        ],
    ),
    (
        "read_screen",
        &[
            "inspect what is showing on screen",
            "read the buttons visible right now",
            "describe the current app screen",
            "list text currently on display",
        ],
    ),
    (
        "youtube",
        &[
            "search youtube for rain sounds",
            "list videos currently showing on screen",
            "play the third video result",
            "pause youtube playback",
        ],
    ),
    (
        "whatsapp",
        &[
            "read my newest whatsapp messages",
            "summarize the whatsapp chat with dev",
            "send a whatsapp message to aunt saying arrived",
            "reply on whatsapp to kiran",
        ],
    ),
    (
        "get_time",
        &[
            "what time is it right now",
            "tell me today's local date",
            "check the current day of the week",
            "what's the clock reading",
        ],
    ),
    (
        "skill_read",
        &[
            "open the playbook for bedtime",
            "read the step by step guide for documents",
            "load instructions for morning briefing",
            "fetch the skill steps for research",
        ],
    ),
];

/// Examples registered for `tool_name`, if any.
pub fn tool_examples(tool_name: &str) -> Vec<String> {
    TOOL_EXAMPLES
        .iter()
        .find(|(name, _)| *name == tool_name)
        .map(|(_, list)| list.iter().map(|s| (*s).to_string()).collect())
        .unwrap_or_default()
}

/// Builds the retrieval catalog from model-facing tool specs and parsed skills.
/// Skips `search_tools`, matching `search_tools::rank_entries`.
pub fn build_catalog(specs: &[ToolSpec], skills: &[Skill]) -> Vec<CatalogEntry> {
    let mut entries = Vec::with_capacity(specs.len() + skills.len());
    for spec in specs {
        if spec.name == "search_tools" {
            continue;
        }
        let kind = if merged_tools::MERGED_TOOLS.contains(&spec.name.as_str()) {
            EntryKind::ToolGroup
        } else {
            EntryKind::Tool
        };
        entries.push(CatalogEntry {
            id: spec.name.clone(),
            kind,
            text: format!("{}: {}", spec.name, spec.description),
            examples: tool_examples(&spec.name),
            tools: vec![spec.name.clone()],
        });
    }
    for skill in skills {
        entries.push(CatalogEntry {
            id: skill.id.clone(),
            kind: EntryKind::Skill,
            text: format!("{}: {}", skill.name, skill.description),
            examples: skill.examples.clone(),
            tools: skill.tools.clone(),
        });
    }
    entries
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

impl CatalogIndex {
    /// Embeds every catalog entry's `text` and `examples` once.
    pub fn build(
        embedder: &dyn Embedder,
        specs: &[ToolSpec],
        skills: &[Skill],
    ) -> Result<Self, LlmError> {
        let entries = build_catalog(specs, skills);
        let mut texts = Vec::new();
        let mut ranges = Vec::with_capacity(entries.len());
        for entry in &entries {
            let start = texts.len();
            texts.push(entry.text.clone());
            texts.extend(entry.examples.iter().cloned());
            ranges.push((start, texts.len()));
        }
        let vectors = if texts.is_empty() {
            Vec::new()
        } else {
            embedder.embed(&texts)?
        };
        if vectors.len() != texts.len() {
            return Err(LlmError::GenerationFailed {
                evicted_switch: false,
                evicted_delete: false,
                message: format!(
                    "embedder returned {} vectors for {} texts",
                    vectors.len(),
                    texts.len()
                ),
            });
        }
        Ok(Self {
            entries,
            specs: specs.to_vec(),
            skills: skills.to_vec(),
            vectors,
            ranges,
        })
    }

    pub fn entries(&self) -> &[CatalogEntry] {
        &self.entries
    }

    /// Ranks the catalog using an already-embedded query vector and the original query text for BM25.
    pub fn score_with_embedding(
        &self,
        query: &str,
        query_vec: &[f32],
        cfg: &RetrievalConfig,
    ) -> Vec<ScoredEntry<'_>> {
        let raw_bm25 = search_tools::bm25_scores(query, &self.specs, &self.skills);
        let max_bm25 = raw_bm25.iter().map(|(_, s)| *s).fold(0.0_f64, f64::max);

        let mut scored: Vec<ScoredEntry<'_>> = self
            .entries
            .iter()
            .zip(&self.ranges)
            .map(|(entry, &(start, end))| {
                let cosine = self.vectors[start..end]
                    .iter()
                    .map(|v| dot(query_vec, v))
                    .fold(f32::NEG_INFINITY, f32::max);
                let cosine = if cosine.is_finite() { cosine } else { 0.0 };
                let bm25 = if max_bm25 > 0.0 {
                    raw_bm25
                        .iter()
                        .find(|(name, _)| name == &entry.id)
                        .map_or(0.0, |(_, s)| (*s / max_bm25) as f32)
                } else {
                    0.0
                };
                let score = cfg.w_emb * cosine + cfg.w_bm25 * bm25;
                ScoredEntry {
                    entry,
                    score,
                    cosine,
                    bm25,
                }
            })
            .collect();
        scored.sort_by(|a, b| b.score.total_cmp(&a.score));
        scored
    }

    /// Embeds `query` once and returns all catalog entries ranked by hybrid score.
    pub fn score(
        &self,
        embedder: &dyn Embedder,
        query: &str,
        cfg: &RetrievalConfig,
    ) -> Result<Vec<ScoredEntry<'_>>, LlmError> {
        let mut vecs = embedder.embed(&[query.to_string()])?;
        let Some(query_vec) = vecs.pop() else {
            return Err(LlmError::GenerationFailed {
                evicted_switch: false,
                evicted_delete: false,
                message: "embedder returned no vector for query".to_string(),
            });
        };
        Ok(self.score_with_embedding(query, &query_vec, cfg))
    }
}

/// Applies the cutoff rules to entries already sorted by descending `score`:
/// - `best < t_lo` -> none.
/// - Clear winner (`best >= t_hi` and `best >= r * second`) -> 1 entry.
/// - Otherwise every entry within `d` of `best`, up to 3.
/// - If both a skill and a tool (or tool group) are above `t_lo`, include both, skill first.
pub fn select_results<'a>(
    ranked: &[ScoredEntry<'a>],
    cfg: &RetrievalConfig,
) -> Vec<ScoredEntry<'a>> {
    let Some(best) = ranked.first() else {
        return Vec::new();
    };
    if best.score < cfg.t_lo {
        return Vec::new();
    }

    let clear_winner = best.score >= cfg.t_hi
        && ranked
            .get(1)
            .is_none_or(|second| best.score >= cfg.r * second.score);

    let mut picked: Vec<ScoredEntry<'a>> = if clear_winner {
        vec![best.clone()]
    } else {
        ranked
            .iter()
            .filter(|e| e.score >= best.score - cfg.d)
            .take(3)
            .cloned()
            .collect()
    };

    let top_skill = ranked
        .iter()
        .find(|e| e.entry.kind.is_skill() && e.score >= cfg.t_lo);
    let top_tool = ranked
        .iter()
        .find(|e| !e.entry.kind.is_skill() && e.score >= cfg.t_lo);

    if let (Some(sk), Some(tl)) = (top_skill, top_tool) {
        if !picked.iter().any(|p| p.entry.id == sk.entry.id) {
            if picked.len() >= 3 {
                picked.pop();
            }
            picked.push(sk.clone());
        }
        if !picked.iter().any(|p| p.entry.id == tl.entry.id) {
            if picked.len() >= 3 {
                if let Some(pos) = picked.iter().rposition(|p| p.entry.id != sk.entry.id) {
                    picked.remove(pos);
                }
            }
            picked.push(tl.clone());
        }
        picked.sort_by(|a, b| {
            b.entry
                .kind
                .is_skill()
                .cmp(&a.entry.kind.is_skill())
                .then_with(|| b.score.total_cmp(&a.score))
        });
    }

    picked
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::fs;
    use std::path::PathBuf;

    use super::*;

    struct FakeEmbedder {
        map: HashMap<String, Vec<f32>>,
        fallback: Vec<f32>,
    }

    impl FakeEmbedder {
        fn new(pairs: &[(&str, [f32; 3])]) -> Self {
            let mut map = HashMap::new();
            for (text, v) in pairs {
                map.insert((*text).to_string(), normalize(*v));
            }
            Self {
                map,
                fallback: vec![0.0, 0.0, 1.0],
            }
        }
    }

    fn normalize(v: [f32; 3]) -> Vec<f32> {
        let norm = (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt();
        if norm > 0.0 {
            vec![v[0] / norm, v[1] / norm, v[2] / norm]
        } else {
            vec![0.0, 0.0, 0.0]
        }
    }

    impl Embedder for FakeEmbedder {
        fn embed(&self, texts: &[String]) -> Result<Vec<Vec<f32>>, LlmError> {
            Ok(texts
                .iter()
                .map(|t| {
                    self.map
                        .get(t)
                        .cloned()
                        .unwrap_or_else(|| self.fallback.clone())
                })
                .collect())
        }

        fn model_id(&self) -> String {
            "fake".to_string()
        }
    }

    fn test_spec(name: &str, desc: &str) -> ToolSpec {
        ToolSpec {
            name: name.to_string(),
            description: desc.to_string(),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        }
    }

    fn test_skill(id: &str, desc: &str, tools: &[&str], examples: &[&str]) -> Skill {
        Skill {
            id: id.to_string(),
            name: id.to_string(),
            description: desc.to_string(),
            tools: tools.iter().map(|s| (*s).to_string()).collect(),
            examples: examples.iter().map(|s| (*s).to_string()).collect(),
            body: "1. Do it.".to_string(),
        }
    }

    #[test]
    fn every_model_tool_and_shipped_skill_has_3_to_5_examples() {
        let specs = crate::tool_specs::model_specs();
        for spec in &specs {
            if spec.name == "search_tools" {
                continue;
            }
            let ex = tool_examples(&spec.name);
            assert!(
                (3..=5).contains(&ex.len()),
                "tool {} has {} examples (expected 3..=5)",
                spec.name,
                ex.len()
            );
        }

        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
        let known: std::collections::HashSet<String> = crate::tool_specs::all_specs()
            .into_iter()
            .map(|s| s.name)
            .collect();
        for dir in fs::read_dir(&root).expect("skills dir").flatten() {
            if !dir.path().is_dir() {
                continue;
            }
            let id = dir.file_name().to_str().unwrap().to_string();
            let text = fs::read_to_string(dir.path().join("SKILL.md")).unwrap();
            let skill = crate::skills::parse_skill(&id, &text, &known).unwrap();
            assert!(
                (3..=5).contains(&skill.examples.len()),
                "skill {id} has {} examples (expected 3..=5)",
                skill.examples.len()
            );
        }
    }

    #[test]
    fn hybrid_score_uses_max_example_cosine_and_scaled_bm25() {
        let specs = vec![
            test_spec("flashlight", "Turn the torch on or off."),
            test_spec("toggle", "Turn a phone setting on or off."),
            test_spec("search_tools", "Find tools."),
        ];
        let skills = vec![test_skill(
            "phone_settings",
            "Adjust torch and toggles.",
            &["flashlight", "toggle"],
            &["light up the hallway"],
        )];
        let embedder = FakeEmbedder::new(&[
            ("flashlight: Turn the torch on or off.", [0.0, 0.0, 1.0]),
            ("switch on the rear torch", [1.0, 0.0, 0.0]),
            ("light up the hallway", [0.8, 0.6, 0.0]),
            ("my query torch", [1.0, 0.0, 0.0]),
        ]);
        let index = CatalogIndex::build(&embedder, &specs, &skills).unwrap();
        assert_eq!(index.entries().len(), 3); // search_tools skipped
        assert_eq!(index.entries()[0].kind, EntryKind::Tool);
        assert_eq!(index.entries()[2].kind, EntryKind::Skill);

        let cfg = RetrievalConfig::default();
        let ranked = index.score(&embedder, "my query torch", &cfg).unwrap();
        let fl = ranked.iter().find(|e| e.entry.id == "flashlight").unwrap();
        let sk = ranked
            .iter()
            .find(|e| e.entry.id == "phone_settings")
            .unwrap();
        assert!((fl.cosine - 1.0).abs() < 1e-5);
        assert!((sk.cosine - 0.8).abs() < 1e-5);
        assert!((fl.bm25 - 1.0).abs() < 1e-5);
        assert!((fl.score - 1.0).abs() < 1e-5);
        assert_eq!(ranked[0].entry.id, "flashlight");
    }

    #[test]
    fn select_results_applies_cutoffs_and_skill_first() {
        let cfg = RetrievalConfig::default();
        let e_tool_a = CatalogEntry {
            id: "a".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["a".into()],
        };
        let e_tool_b = CatalogEntry {
            id: "b".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["b".into()],
        };
        let e_tool_c = CatalogEntry {
            id: "c".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["c".into()],
        };
        let e_tool_d = CatalogEntry {
            id: "d".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["d".into()],
        };
        let e_skill = CatalogEntry {
            id: "s".into(),
            kind: EntryKind::Skill,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["a".into()],
        };
        let mk = |entry, score| ScoredEntry {
            entry,
            score,
            cosine: score,
            bm25: 0.0,
        };

        // Below T_lo -> none.
        assert!(select_results(&[mk(&e_tool_a, 0.34)], &cfg).is_empty());

        // Clear winner (same kind) -> 1.
        let win = select_results(&[mk(&e_tool_a, 0.70), mk(&e_tool_b, 0.50)], &cfg);
        assert_eq!(win.len(), 1);
        assert_eq!(win[0].entry.id, "a");

        // Within D of best, capped at 3.
        let close = select_results(
            &[
                mk(&e_tool_a, 0.55),
                mk(&e_tool_b, 0.50),
                mk(&e_tool_c, 0.46),
                mk(&e_tool_d, 0.45),
            ],
            &cfg,
        );
        assert_eq!(close.len(), 3);
        assert_eq!(close[0].entry.id, "a");
        assert_eq!(close[2].entry.id, "c");

        // Skill and tool both above T_lo -> both, skill first.
        let both = select_results(&[mk(&e_tool_a, 0.70), mk(&e_skill, 0.40)], &cfg);
        assert_eq!(both.len(), 2);
        assert_eq!(both[0].entry.id, "s");
        assert_eq!(both[1].entry.id, "a");
    }
}
