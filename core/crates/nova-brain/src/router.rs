use nova_types::{AppSearchItem, ChatTurn, LlmRequest, Skill};

use crate::app_search;
use crate::prompts;
use crate::skills;
use crate::think_filter::ThinkFilter;
use crate::turn::sanitize_markup;

pub use crate::prompts::ROUTER_MARKER;
pub const MAX_ROUTER_TOKENS: i32 = 16;
const MAX_TARGETS: usize = 2;
const MAX_HISTORY_USER_TURNS: usize = 2;
const APP_PREPOSITIONS: &[&str] = &["on", "in", "using", "with", "open", "launch", "start"];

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

    system.push_str(prompts::ROUTER_SKILLS_LABEL);
    system.push_str(prompts::ROUTER_CHAT_LINE);
    if !skills.is_empty() {
        system.push('\n');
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
        stop: vec!["\n".to_string()],
        temperature: 0.0,
        tools: Vec::new(),
        user_tool: None,
        images: Vec::new(),
        thinking_tokens: 0,
    }
}

/// Parses the router's response by finding the first `route:` anywhere in the text
/// (case-insensitive) and taking what follows on that line.
/// Unknown targets are dropped; installed app labels (exact/prefix tier) map to
/// `Target::App`. If `route:` is present but nothing usable remains, returns `[Chat]`.
/// Returns `None` only when there is no `route:` anywhere.
pub fn parse(text: &str, skills: &[Skill], apps: &[AppSearchItem]) -> Option<Route> {
    let raw = text.trim().to_string();
    if raw.is_empty() {
        return None;
    }

    let mut think = ThinkFilter::new("<think>", "</think>", true);
    let mut cleaned = think.feed(text);
    cleaned.push_str(&think.flush());

    let route_val = cleaned.lines().find_map(|line| {
        let idx = line
            .as_bytes()
            .windows(6)
            .position(|w| w.eq_ignore_ascii_case(b"route:"))?;
        Some(line[idx + 6..].trim())
    })?;

    let mut targets: Vec<Target> = Vec::new();
    for item in route_val
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if let Some(target) = parse_target(item, skills, apps) {
            if !targets.contains(&target) {
                targets.push(target);
                if targets.len() == MAX_TARGETS {
                    break;
                }
            }
        }
    }

    if targets.is_empty() {
        targets.push(Target::Chat);
    }

    Some(Route { targets, raw })
}

/// If the user names an installed app (with no skill of the same name) directly
/// after a preposition/launch verb, drop Skill targets named after other apps
/// and ensure `Target::App(label)` is included first (capped at `MAX_TARGETS`).
pub fn apply_named_app(
    mut route: Route,
    input: &str,
    skills: &[Skill],
    apps: &[AppSearchItem],
) -> Route {
    let Some(named) = find_named_app(input, apps) else {
        return route;
    };
    if skills
        .iter()
        .any(|s| s.name.eq_ignore_ascii_case(&named.label))
    {
        return route;
    }

    route.targets.retain(|target| {
        let Target::Skill(id) = target else {
            return true;
        };
        let Some(skill) = skills.iter().find(|s| s.id == *id) else {
            return true;
        };
        !apps.iter().any(|app| {
            !app.label.eq_ignore_ascii_case(&named.label)
                && app.label.eq_ignore_ascii_case(&skill.name)
        })
    });

    if !route
        .targets
        .iter()
        .any(|t| matches!(t, Target::App(name) if name.eq_ignore_ascii_case(&named.label)))
    {
        route.targets.insert(0, Target::App(named.label.clone()));
        route.targets.truncate(MAX_TARGETS);
    }
    route
}

fn find_named_app<'a>(input: &str, apps: &'a [AppSearchItem]) -> Option<&'a AppSearchItem> {
    let words_str = app_search::normalize(input);
    let words: Vec<&str> = words_str.split_whitespace().collect();
    let app_words: Vec<(&AppSearchItem, Vec<String>)> = apps
        .iter()
        .filter_map(|app| {
            let norm = app_search::normalize(&app.label);
            let toks: Vec<String> = norm.split_whitespace().map(str::to_string).collect();
            (!toks.is_empty()).then_some((app, toks))
        })
        .collect();

    for (i, word) in words.iter().enumerate() {
        if !APP_PREPOSITIONS.contains(word) {
            continue;
        }
        let rest = &words[i + 1..];
        let best = app_words
            .iter()
            .filter(|(_, toks)| {
                rest.len() >= toks.len()
                    && rest.iter().zip(toks.iter()).all(|(w, t)| *w == t.as_str())
            })
            .max_by_key(|(app, toks)| (toks.len(), !app.is_work));
        if let Some((app, _)) = best {
            return Some(app);
        }
    }
    None
}

fn parse_target(item: &str, skills: &[Skill], apps: &[AppSearchItem]) -> Option<Target> {
    if let Some((prefix, name)) = item.split_once(':') {
        if prefix.trim().eq_ignore_ascii_case("app") {
            let trimmed = name.trim();
            return (!trimmed.is_empty()).then(|| Target::App(trimmed.to_string()));
        }
    }
    if item.eq_ignore_ascii_case("no tool") || item.eq_ignore_ascii_case("no_tool") {
        return Some(Target::Chat);
    }
    let word = item
        .split(|c: char| c == ':' || c.is_whitespace())
        .next()
        .unwrap_or("");
    if word.is_empty() {
        return None;
    }
    if word.eq_ignore_ascii_case("chat") || word.eq_ignore_ascii_case("none") {
        return Some(Target::Chat);
    }
    if word.eq_ignore_ascii_case("schedule") {
        return Some(Target::Schedule);
    }
    if let Some(skill) = skills.iter().find(|s| s.id.eq_ignore_ascii_case(word)) {
        return Some(Target::Skill(skill.id.clone()));
    }
    app_search::filter(item, apps)
        .into_iter()
        .find(|hit| hit.tier == app_search::EXACT || hit.tier == app_search::PREFIX)
        .map(|hit| Target::App(hit.label))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_search;
    use crate::turn::estimated_prompt_tokens;
    use nova_types::AppSearchItem;

    fn skill(id: &str, description: &str) -> Skill {
        Skill {
            id: id.to_string(),
            name: id.to_string(),
            description: description.to_string(),
            tools: Vec::new(),
            body: "1. Do it.".to_string(),
        }
    }

    fn app(label: &str) -> AppSearchItem {
        AppSearchItem {
            id: format!("pkg.{}/Main#0", app_search::normalize(label)),
            label: label.to_string(),
            search_key: app_search::normalize(label),
            is_work: false,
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
        let route = parse("route: youtube", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("youtube".to_string())]);
        assert_eq!(route.raw, "route: youtube");
    }

    #[test]
    fn skill_id_with_colon_suffix() {
        let skills = vec![skill("phone_settings", "Change phone settings.")];
        let route = parse("route: phone_settings: Flashlight", &skills, &[]).expect("should parse");
        assert_eq!(
            route.targets,
            vec![Target::Skill("phone_settings".to_string())]
        );
    }

    #[test]
    fn skill_id_with_words() {
        let route =
            parse("route: web, weather in Delhi", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("web".to_string())]);
    }

    #[test]
    fn schedule_with_words() {
        let route = parse(
            "route: web, schedule for doing something later",
            &sample_skills(),
            &[],
        )
        .expect("should parse");
        assert_eq!(
            route.targets,
            vec![Target::Skill("web".to_string()), Target::Schedule]
        );
    }

    #[test]
    fn bare_colon() {
        let skills = vec![skill("device", "Read device status.")];
        let route = parse("route: device:", &skills, &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("device".to_string())]);
    }

    #[test]
    fn youtube_colon_no_space() {
        let route =
            parse("route: youtube:play arijit singh", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("youtube".to_string())]);
    }

    #[test]
    fn parses_two_targets_and_app() {
        let route =
            parse("route: calendar, app:Spotify", &sample_skills(), &[]).expect("should parse");
        assert_eq!(
            route.targets,
            vec![
                Target::Skill("calendar".to_string()),
                Target::App("Spotify".to_string())
            ]
        );
    }

    #[test]
    fn caps_at_two_targets() {
        let route =
            parse("route: youtube, calendar, web", &sample_skills(), &[]).expect("should parse");
        assert_eq!(
            route.targets,
            vec![
                Target::Skill("youtube".to_string()),
                Target::Skill("calendar".to_string())
            ]
        );
    }

    #[test]
    fn drops_unknown_targets() {
        let route = parse("route: youtube, search", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Skill("youtube".to_string())]);
    }

    #[test]
    fn unknown_only_is_chat() {
        let route = parse("route: maths", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Chat]);

        let empty_app = parse("route: app:", &sample_skills(), &[]).expect("should parse");
        assert_eq!(empty_app.targets, vec![Target::Chat]);

        let empty_val = parse("route: ", &sample_skills(), &[]).expect("should parse");
        assert_eq!(empty_val.targets, vec![Target::Chat]);
    }

    #[test]
    fn installed_app_word_is_app() {
        let apps = vec![app("Spotify")];
        let route =
            parse("route: youtube, spotify", &sample_skills(), &apps).expect("should parse");
        assert_eq!(
            route.targets,
            vec![
                Target::Skill("youtube".to_string()),
                Target::App("Spotify".to_string())
            ]
        );
    }

    #[test]
    fn no_route_line_is_none() {
        let skills = sample_skills();
        assert!(parse("", &skills, &[]).is_none());
        assert!(parse("Sure! I'll help.", &skills, &[]).is_none());
    }

    #[test]
    fn parses_route_after_other_words() {
        let skills = vec![skill("phone_settings", "Change phone settings.")];
        let route =
            parse("Write route: phone_settings, flashlight", &skills, &[]).expect("should parse");
        assert_eq!(
            route.targets,
            vec![Target::Skill("phone_settings".to_string())]
        );
    }

    #[test]
    fn parses_route_mid_line() {
        let route = parse("Sure. route: chat", &sample_skills(), &[]).expect("should parse");
        assert_eq!(route.targets, vec![Target::Chat]);
    }

    #[test]
    fn key_without_route_is_none() {
        assert!(parse("web: Spotify", &sample_skills(), &[app("Spotify")]).is_none());
    }

    #[test]
    fn parses_chat_and_schedule() {
        let skills = sample_skills();
        let chat = parse("ROUTE: Chat", &skills, &[]).expect("chat");
        assert_eq!(chat.targets, vec![Target::Chat]);

        let sched = parse(
            "<think>thinking route: web</think>\nroute: schedule",
            &skills,
            &[],
        )
        .expect("schedule");
        assert_eq!(sched.targets, vec![Target::Schedule]);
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
            let route = parse(raw, &skills, &[]).unwrap_or_else(|| panic!("should parse: {raw}"));
            assert_eq!(route.targets, vec![Target::Chat], "{raw}");
        }
    }

    #[test]
    fn request_stops_at_newline() {
        let req = request(&sample_skills(), None, &[], "hi");
        assert!(req.stop.iter().any(|s| s == "\n"), "stop = {:?}", req.stop);
        assert_eq!(req.max_tokens, 16);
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
    fn prompt_has_no_copyable_words() {
        let skills = vec![
            skill("calendar", "Read or add calendar events."),
            skill("notes", "Read or save notes."),
        ];
        let req = request(&skills, None, &[], "hi");
        let sys = req.system.as_deref().unwrap();
        let sys_lc = sys.to_ascii_lowercase();
        assert!(!sys_lc.contains("search"), "found 'search' in:\n{sys}");
        assert!(!sys_lc.contains("ask:"), "{sys}");
        assert!(!sys_lc.contains("why:"), "{sys}");
    }

    #[test]
    fn chat_line_is_first_in_skills() {
        let req = request(&sample_skills(), None, &[], "hello");
        let sys = req.system.as_deref().unwrap();
        let chat_pos = sys
            .find("Skills:\n- chat:")
            .expect("chat line should start the Skills list");
        let skill_pos = sys
            .find("\n- youtube:")
            .expect("real skill line should follow");
        assert!(chat_pos < skill_pos, "{sys}");
    }

    #[test]
    fn chat_line_present_without_skills() {
        let req = request(&[], None, &[], "hello");
        let sys = req.system.as_deref().unwrap();
        assert!(
            sys.contains(
                "Skills:\n- chat: greetings, small talk, jokes, maths, the time or date, things you already know"
            ),
            "{sys}"
        );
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
    fn prompt_has_no_angle_brackets() {
        let skills = vec![
            skill("calendar", "Read or add calendar events."),
            skill("notes", "Read <or> save notes."),
        ];
        let req = request(&skills, Some("Camera"), &[user_turn("hi")], "hello");
        let sys = req.system.as_deref().unwrap();
        let (before_skills, rest) = sys
            .split_once(prompts::ROUTER_SKILLS_LABEL)
            .expect("skills section");
        let after_skills = rest
            .split_once(prompts::ROUTER_FRONT_APP_LABEL)
            .map(|(_, after)| after)
            .expect("front app section");
        assert!(
            !before_skills.contains('<') && !before_skills.contains('>'),
            "{before_skills}"
        );
        assert!(
            !after_skills.contains('<') && !after_skills.contains('>'),
            "{after_skills}"
        );
    }

    #[test]
    fn prompt_contains_exact_literals() {
        let history = vec![user_turn("earlier msg")];
        let req = request(&sample_skills(), Some("YouTube"), &history, "hi");
        let sys = req.system.as_deref().unwrap();
        assert!(sys.starts_with(prompts::ROUTER_MARKER), "{sys}");
        assert!(
            sys.contains(
                "Answer with one line that starts with route: then one or two targets separated by a comma."
            ),
            "{sys}"
        );
        assert!(
            sys.contains(
                "\n\nSkills:\n- chat: greetings, small talk, jokes, maths, the time or date, things you already know\n- youtube:"
            ),
            "{sys}"
        );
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
        assert_eq!(req.max_tokens, 16);
        assert_eq!(req.thinking_tokens, 0);
        // 20 skills x 80-char descriptions alone exceed 450 estimated tokens (latin*2/7),
        // so assert the full router prompt stays well within a 2,048-token window.
        assert!(tokens <= 700, "estimated tokens = {tokens}");
    }

    fn named_skill(id: &str, name: &str, description: &str) -> Skill {
        Skill {
            id: id.to_string(),
            name: name.to_string(),
            description: description.to_string(),
            tools: Vec::new(),
            body: "1. Do it.".to_string(),
        }
    }

    #[test]
    fn spotify_replaces_youtube() {
        let skills = vec![named_skill(
            "youtube",
            "YouTube",
            "Search YouTube or play a video.",
        )];
        let apps = vec![app("YouTube"), app("Spotify")];
        let route = Route {
            targets: vec![Target::Skill("youtube".to_string())],
            raw: "route: youtube".to_string(),
        };
        let out = apply_named_app(route, "search Arijit Singh on Spotify", &skills, &apps);
        assert_eq!(out.targets, vec![Target::App("Spotify".to_string())]);
    }

    #[test]
    fn app_with_skill_unchanged() {
        let skills = vec![named_skill(
            "youtube",
            "YouTube",
            "Search YouTube or play a video.",
        )];
        let apps = vec![app("YouTube"), app("Spotify")];
        let route = Route {
            targets: vec![Target::Skill("youtube".to_string())],
            raw: "route: youtube".to_string(),
        };
        let out = apply_named_app(route, "search lofi on youtube", &skills, &apps);
        assert_eq!(out.targets, vec![Target::Skill("youtube".to_string())]);
    }

    #[test]
    fn app_word_without_preposition_unchanged() {
        let skills = vec![named_skill("web", "Web", "Quick live facts.")];
        let apps = vec![app("Weather")];
        let route = Route {
            targets: vec![Target::Skill("web".to_string())],
            raw: "route: web".to_string(),
        };
        let out = apply_named_app(route, "tell me the weather", &skills, &apps);
        assert_eq!(out.targets, vec![Target::Skill("web".to_string())]);
    }

    #[test]
    fn open_app_adds_app() {
        let skills = vec![named_skill("device", "Device", "Read only.")];
        let apps = vec![app("Camera")];
        let route = Route {
            targets: vec![Target::Skill("device".to_string())],
            raw: "route: device".to_string(),
        };
        let out = apply_named_app(route, "open camera", &skills, &apps);
        assert_eq!(
            out.targets,
            vec![
                Target::App("Camera".to_string()),
                Target::Skill("device".to_string()),
            ]
        );
    }
}
