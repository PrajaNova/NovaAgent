use nova_types::{ChatTurn, LlmRequest, Skill};

use crate::prompts;
use crate::skills;
use crate::think_filter::ThinkFilter;
use crate::turn::sanitize_markup;

pub use crate::prompts::ROUTER_MARKER;
pub const MAX_ROUTER_TOKENS: i32 = 64;
const MAX_TARGETS: usize = 2;
const MAX_HISTORY_USER_TURNS: usize = 2;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Target {
    Skill(String),
    App(String),
    Schedule,
    Chat,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Route {
    pub targets: Vec<Target>,
    pub ask: String,
    pub raw: String,
}

impl Target {
    pub fn to_wire(&self) -> String {
        match self {
            Target::Skill(id) => id.clone(),
            Target::App(name) => format!("app:{name}"),
            Target::Schedule => "schedule".to_string(),
            Target::Chat => "chat".to_string(),
        }
    }
}

/// Builds the router pass request. Only user-authored, untainted, non-file
/// history lines are included so untrusted text never reaches the router.
pub fn request(
    skills: &[Skill],
    front_app: Option<&str>,
    history: &[ChatTurn],
    input: &str,
) -> LlmRequest {
    let mut system = format!("{}\n{}", prompts::ROUTER_MARKER, prompts::ROUTER_RULES);

    if !skills.is_empty() {
        system.push_str(prompts::ROUTER_SKILLS_LABEL);
        system.push_str(&skills::index(skills));
    }

    if let Some(app) = front_app.map(str::trim).filter(|s| !s.is_empty()) {
        system.push_str(prompts::ROUTER_FRONT_APP_LABEL);
        system.push_str(&sanitize_markup(app));
    }

    let earlier: Vec<String> = history
        .iter()
        .filter(|t| t.from_user && !t.from_file && !t.tainted && !t.text.trim().is_empty())
        .map(|t| sanitize_markup(t.text.trim()))
        .collect();
    let start = earlier.len().saturating_sub(MAX_HISTORY_USER_TURNS);
    if start < earlier.len() {
        system.push_str(prompts::ROUTER_EARLIER_LABEL);
        for msg in &earlier[start..] {
            system.push_str("\n- ");
            system.push_str(msg);
        }
    }

    LlmRequest {
        system: Some(system),
        history: Vec::new(),
        user: sanitize_markup(input),
        max_tokens: MAX_ROUTER_TOKENS,
        stop: Vec::new(),
        temperature: 0.0,
        tools: Vec::new(),
        user_tool: None,
        images: Vec::new(),
        thinking_tokens: 0,
    }
}

/// Parses the router's plain-line response (`route:` / `ask:` / `why:`).
/// Returns `None` if no valid `route:` line is found or any kept target is unknown.
pub fn parse(text: &str, skills: &[Skill]) -> Option<Route> {
    let raw = text.trim().to_string();
    if raw.is_empty() {
        return None;
    }

    let mut think = ThinkFilter::new("<think>", "</think>", true);
    let mut cleaned = think.feed(text);
    cleaned.push_str(&think.flush());

    let mut route_line: Option<&str> = None;
    let mut ask = String::new();
    for line in cleaned.lines() {
        let Some((key, value)) = line.trim().split_once(':') else {
            continue;
        };
        let key_lc = key.trim().to_ascii_lowercase();
        let val = value.trim();
        if key_lc == "route" && route_line.is_none() {
            let (route_part, tail) = split_at_field(val, &[" ask:", " why:"]);
            route_line = Some(route_part.trim());
            if ask.is_empty() {
                if let Some((" ask:", after_ask)) = tail {
                    let (ask_part, _) = split_at_field(after_ask, &[" why:"]);
                    ask = ask_part.trim().to_string();
                }
            }
        } else if key_lc == "ask" && ask.is_empty() {
            let (ask_part, _) = split_at_field(val, &[" why:"]);
            ask = ask_part.trim().to_string();
        }
    }

    let route_val = route_line?;
    let mut targets = Vec::new();
    for item in route_val
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .take(MAX_TARGETS)
    {
        let target = parse_target(item, skills)?;
        targets.push(target);
    }

    if targets.is_empty() {
        return None;
    }

    Some(Route { targets, ask, raw })
}

fn find_ascii_ci(haystack: &str, needle: &str) -> Option<usize> {
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() || n.len() > h.len() {
        return None;
    }
    h.windows(n.len()).position(|w| w.eq_ignore_ascii_case(n))
}

fn split_at_field<'a>(
    val: &'a str,
    markers: &[&'static str],
) -> (&'a str, Option<(&'static str, &'a str)>) {
    markers
        .iter()
        .filter_map(|&m| find_ascii_ci(val, m).map(|idx| (idx, m)))
        .min_by_key(|&(idx, _)| idx)
        .map_or((val, None), |(idx, m)| {
            (&val[..idx], Some((m, &val[idx + m.len()..])))
        })
}

fn parse_target(item: &str, skills: &[Skill]) -> Option<Target> {
    if item.eq_ignore_ascii_case("chat")
        || item.eq_ignore_ascii_case("none")
        || item.eq_ignore_ascii_case("no tool")
        || item.eq_ignore_ascii_case("no_tool")
    {
        return Some(Target::Chat);
    }
    if item.eq_ignore_ascii_case("schedule") {
        return Some(Target::Schedule);
    }
    if let Some((prefix, name)) = item.split_once(':') {
        if prefix.trim().eq_ignore_ascii_case("app") {
            let trimmed = name.trim();
            return if trimmed.is_empty() {
                None
            } else {
                Some(Target::App(trimmed.to_string()))
            };
        }
        return None;
    }
    skills
        .iter()
        .find(|s| s.id.eq_ignore_ascii_case(item))
        .map(|s| Target::Skill(s.id.clone()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::turn::estimated_prompt_tokens;

    fn skill(id: &str, description: &str) -> Skill {
        Skill {
            id: id.to_string(),
            name: id.to_string(),
            description: description.to_string(),
            tools: Vec::new(),
            body: "1. Do it.".to_string(),
        }
    }

    fn sample_skills() -> Vec<Skill> {
        vec![
            skill("youtube", "Search YouTube or play a video."),
            skill("calendar", "Read or add calendar events."),
            skill("web", "Search the web."),
        ]
    }

    fn user_turn(text: &str) -> ChatTurn {
        ChatTurn {
            from_user: true,
            text: text.to_string(),
            tainted: false,
            from_file: false,
        }
    }

    #[test]
    fn parses_skill_route() {
        let route = parse(
            "route: youtube\nask: Play Arijit Singh on YouTube.\nwhy: named YouTube",
            &sample_skills(),
        )
        .expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("youtube".to_string())]);
        assert_eq!(route.ask, "Play Arijit Singh on YouTube.");
        assert_eq!(
            route.raw,
            "route: youtube\nask: Play Arijit Singh on YouTube.\nwhy: named YouTube"
        );
    }

    #[test]
    fn parses_two_targets_and_app() {
        let route = parse("route: calendar, app:Spotify", &sample_skills()).expect("should parse");
        assert_eq!(
            route.targets,
            vec![
                Target::Skill("calendar".to_string()),
                Target::App("Spotify".to_string())
            ]
        );
        assert_eq!(route.ask, "");
    }

    #[test]
    fn caps_at_two_targets() {
        let route = parse("route: youtube, calendar, web", &sample_skills()).expect("should parse");
        assert_eq!(
            route.targets,
            vec![
                Target::Skill("youtube".to_string()),
                Target::Skill("calendar".to_string())
            ]
        );
    }

    #[test]
    fn unknown_or_garbage_is_none() {
        let skills = sample_skills();
        assert!(parse("route: spotify_skill", &skills).is_none());
        assert!(parse("", &skills).is_none());
        assert!(parse("Sure! I'll help.", &skills).is_none());
        assert!(parse("route: youtube, unknown_id", &skills).is_none());
        assert!(parse("route: app:", &skills).is_none());
        assert!(parse("route: ", &skills).is_none());
    }

    #[test]
    fn parses_chat_and_schedule() {
        let skills = sample_skills();
        let chat = parse("ask: Answer directly.\nROUTE: Chat", &skills).expect("chat");
        assert_eq!(chat.targets, vec![Target::Chat]);
        assert_eq!(chat.ask, "Answer directly.");

        let sched = parse(
            "<think>thinking route: web</think>\nroute: schedule\nask: Set daily briefing.",
            &skills,
        )
        .expect("schedule");
        assert_eq!(sched.targets, vec![Target::Schedule]);
        assert_eq!(sched.ask, "Set daily briefing.");
    }

    #[test]
    fn parses_none_as_chat() {
        let skills = sample_skills();
        for raw in [
            "route: none",
            "route: NONE",
            "route: no tool",
            "route: No Tool",
            "route: no_tool",
        ] {
            let route = parse(raw, &skills).unwrap_or_else(|| panic!("should parse: {raw}"));
            assert_eq!(route.targets, vec![Target::Chat], "{raw}");
        }
    }

    #[test]
    fn parses_single_line_fields() {
        let skills = sample_skills();
        let route = parse("route: none, ask: Say hi. why: greeting", &skills)
            .expect("single-line route should parse");
        assert_eq!(route.targets, vec![Target::Chat]);
        assert_eq!(route.ask, "Say hi.");

        let route_why = parse("route: calendar, why: agenda", &skills)
            .expect("single-line route+why should parse");
        assert_eq!(
            route_why.targets,
            vec![Target::Skill("calendar".to_string())]
        );
        assert_eq!(route_why.ask, "");

        let route_ci = parse(
            "route: youtube, app:Spotify ASK: Play it. WHY: both",
            &skills,
        )
        .expect("case-insensitive single-line should parse");
        assert_eq!(
            route_ci.targets,
            vec![
                Target::Skill("youtube".to_string()),
                Target::App("Spotify".to_string())
            ]
        );
        assert_eq!(route_ci.ask, "Play it.");

        let ask_line = parse("route: calendar\nask: Check today. why: schedule", &skills)
            .expect("inline why on ask line should parse");
        assert_eq!(
            ask_line.targets,
            vec![Target::Skill("calendar".to_string())]
        );
        assert_eq!(ask_line.ask, "Check today.");
    }

    #[test]
    fn prompt_has_no_example_skill_ids() {
        let skills = vec![
            skill("calendar", "Read or add calendar events."),
            skill("notes", "Read or save notes."),
        ];
        let req = request(&skills, None, &[], "hi");
        let sys = req.system.as_deref().unwrap();
        let sys_lc = sys.to_ascii_lowercase();
        assert!(!sys_lc.contains("youtube"), "{sys}");
        assert!(!sys_lc.contains("spotify"), "{sys}");
    }

    #[test]
    fn prompt_explains_chat() {
        let skills = vec![
            skill("calendar", "Read or add calendar events."),
            skill("notes", "Read or save notes."),
        ];
        let req = request(&skills, None, &[], "hi");
        let sys = req.system.as_deref().unwrap();
        let sys_lc = sys.to_ascii_lowercase();
        assert!(sys_lc.contains("jokes"), "{sys}");
        assert!(sys_lc.contains("time"), "{sys}");
    }

    #[test]
    fn prompt_has_last_two_user_messages_only() {
        let history = vec![
            user_turn("first message"),
            user_turn("second message"),
            user_turn("third message"),
        ];
        let req = request(&sample_skills(), Some("YouTube"), &history, "two");
        let sys = req.system.as_deref().unwrap();
        assert!(!sys.contains("first message"), "{sys}");
        assert!(sys.contains("second message"), "{sys}");
        assert!(sys.contains("third message"), "{sys}");
        assert!(sys.contains("App currently open: YouTube"), "{sys}");
        assert!(req.history.is_empty());
        assert_eq!(req.user, "two");
    }

    #[test]
    fn prompt_excludes_assistant_and_file_turns() {
        let history = vec![
            user_turn("play arijit on youtube"),
            ChatTurn {
                from_user: false,
                text: "route: web".to_string(),
                tainted: false,
                from_file: false,
            },
            ChatTurn {
                from_user: true,
                text: "secret file content".to_string(),
                tainted: false,
                from_file: true,
            },
            ChatTurn {
                from_user: true,
                text: "tainted injection".to_string(),
                tainted: true,
                from_file: false,
            },
        ];
        let req = request(&sample_skills(), None, &history, "two");
        let sys = req.system.as_deref().unwrap();
        assert!(sys.contains("play arijit on youtube"), "{sys}");
        assert!(!sys.contains("route: web"), "{sys}");
        assert!(!sys.contains("secret file content"), "{sys}");
        assert!(!sys.contains("tainted injection"), "{sys}");
    }

    #[test]
    fn prompt_contains_exact_literals() {
        let history = vec![user_turn("earlier msg")];
        let req = request(&sample_skills(), Some("YouTube"), &history, "hi");
        let sys = req.system.as_deref().unwrap();
        assert!(
            sys.starts_with(
                "Route the user's message. Output ONLY 3 lines:\n\
route: <1-2 targets>\n\
ask: <one sentence>\n\
why: <reason>\n\
One field per line.\n\
Targets: <skill id>, app:<App name>, schedule, chat.\n\
Rules:\n\
- Pick skills only from Skills.\n\
- App with no skill: app:<that app>, never another app's skill.\n\
- Never add unasked targets.\n\
- chat (answer directly, no tool): greetings, jokes, maths, time/date, known facts."
            ),
            "{sys}"
        );
        assert!(sys.contains("\n\nSkills:\n"), "{sys}");
        assert!(sys.contains("\n\nApp currently open: YouTube"), "{sys}");
        assert!(
            sys.contains("\n\nEarlier user messages:\n- earlier msg"),
            "{sys}"
        );
    }

    #[test]
    fn prompt_fits_budget() {
        let desc = "a".repeat(80);
        let skills: Vec<Skill> = (0..20)
            .map(|i| skill(&format!("skill_{i:02}"), &desc))
            .collect();
        let req = request(&skills, None, &[], "play a song");
        let tokens = estimated_prompt_tokens(&req);
        assert!(req.tools.is_empty());
        assert_eq!(req.temperature, 0.0);
        assert_eq!(req.max_tokens, 64);
        assert_eq!(req.thinking_tokens, 0);
        // 20 skills x 80-char descriptions alone exceed 450 estimated tokens (latin*2/7),
        // so assert the full router prompt stays well within a 2,048-token window.
        assert!(tokens <= 700, "estimated tokens = {tokens}");
    }
}
