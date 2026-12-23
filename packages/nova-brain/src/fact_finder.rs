use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use nova_types::LlmRequest;
use regex::Regex;

use crate::prompts;

pub const MAX_FACT_CHARS: usize = 160;
const MAX_MESSAGE_CHARS: usize = 600;
const MAX_KEYS: usize = 40;

static ABOUT_ME: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)\b(i|i['’]?m|i['’]ve|i['’]d|me|my|mine|we|our|remember)\b")
        .expect("valid ABOUT_ME")
});

static QUESTION: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(what|when|where|which|who|whose|why|how|is|are|am|do|does|did|can|could|will|would|should|have|has|tell|show|suggest)\b[^.!]*\??$")
        .expect("valid QUESTION")
});

static SECRET: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)\b(password|passcode|passwd|pin|otp|cvv|cvc)\b|(?:\d[ -]?){12,}")
        .expect("valid SECRET")
});

static FORGET: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(?:please\s+)?(forget|delete|remove)\b").expect("valid FORGET")
});

static EXPLICIT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)^(?:please\s+)?remember\s+(that\s+)?(.+)$").expect("valid EXPLICIT")
});

static LINE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^[-*\s]*([A-Za-z][A-Za-z0-9_ ]{1,40}?)\s*[:=]\s*(.+)$").expect("valid LINE")
});

static NEGATION: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)\b(not|never|no)\b|n['’]t\b").expect("valid NEGATION"));

static DONT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)n['’]t\b|\bnever\b").expect("valid DONT"));

static WORD: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[\p{L}\p{N}]+").expect("valid WORD"));

static WS: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("valid WS"));

static FRAME: LazyLock<HashSet<String>> = LazyLock::new(|| {
    stems("user users s is are was has have had the a an their they them name named called want who doesn don to of in at on and for it be")
});

/// Cheap check, so most turns never pay for a model call. Passwords, PINs and card numbers are never stored.
pub fn worth_asking(message: &str) -> bool {
    let m = message.trim();
    ABOUT_ME.is_match(m) && !QUESTION.is_match(m) && !FORGET.is_match(m) && !SECRET.is_match(m)
}

pub fn request(message: &str, keys: &[String]) -> LlmRequest {
    let known = if keys.is_empty() {
        "none".to_string()
    } else {
        keys.iter()
            .take(MAX_KEYS)
            .cloned()
            .collect::<Vec<_>>()
            .join(", ")
    };
    let clipped: String = message.chars().take(MAX_MESSAGE_CHARS).collect();
    LlmRequest {
        system: Some(prompts::FACT_FINDER_SYSTEM.to_string()),
        history: Vec::new(),
        user: format!("Known keys: {known}\nMessage: {clipped}"),
        max_tokens: 96,
        stop: Vec::new(),
        temperature: 0.0,
        tools: Vec::new(),
        callable_tools: Vec::new(),
        call_only_callable: false,
        require_callable_tool: false,
        keep_prompt: false,
        user_tool: None,
        images: Vec::new(),
        audio: Vec::new(),
        thinking_tokens: 0,
    }
}

/// Key to fact. A fact with words the user didn't say is dropped: a small model makes things up.
pub fn parse(reply: &str, message: &str) -> HashMap<String, String> {
    let said = stems(message);
    let mut facts = HashMap::new();
    for line in reply.lines() {
        let Some(caps) = LINE.captures(line.trim()) else {
            continue;
        };
        let raw_key = &caps[1];
        let raw_fact = &caps[2];
        let fact: String = raw_fact.trim().chars().take(MAX_FACT_CHARS).collect();
        if fact.eq_ignore_ascii_case("none") {
            continue;
        }
        let fact_stems = stems(&fact);
        if fact_stems
            .difference(&FRAME)
            .any(|w| !said.iter().any(|s| same_word(s, w)))
        {
            continue;
        }
        if NEGATION.is_match(&fact) && !NEGATION.is_match(message) {
            continue;
        }
        if DONT.is_match(message) && !NEGATION.is_match(&fact) {
            continue;
        }
        let key = WS
            .replace_all(&raw_key.trim().to_lowercase(), "_")
            .into_owned();
        if !key.trim().is_empty() {
            facts.insert(key, fact);
        }
    }
    if facts.is_empty() {
        let trimmed = message.trim();
        if let Some(caps) = EXPLICIT.captures(trimmed) {
            let rest = &caps[2];
            let chosen = if starts_with_word_to(rest) {
                caps.get(1).map(|m| &trimmed[m.start()..])
            } else {
                Some(rest)
            };
            if let Some(raw) = chosen {
                let fact: String = raw.chars().take(MAX_FACT_CHARS).collect();
                let key = words(&fact)
                    .into_iter()
                    .take(4)
                    .collect::<Vec<_>>()
                    .join("_");
                if !key.trim().is_empty() {
                    facts.insert(key, fact);
                }
            }
        }
    }
    facts
}

fn starts_with_word_to(s: &str) -> bool {
    let mut chars = s.chars();
    let Some(c0) = chars.next() else {
        return false;
    };
    let Some(c1) = chars.next() else {
        return false;
    };
    if !c0.eq_ignore_ascii_case(&'t') || !c1.eq_ignore_ascii_case(&'o') {
        return false;
    }
    chars
        .next()
        .is_none_or(|c| !c.is_alphanumeric() && c != '_')
}

fn same_word(a: &str, b: &str) -> bool {
    if a == b {
        return true;
    }
    let mut ca = a.chars();
    let mut cb = b.chars();
    for _ in 0..5 {
        match (ca.next(), cb.next()) {
            (Some(x), Some(y)) if x == y => {}
            _ => return false,
        }
    }
    ca.next().is_some() && cb.next().is_some()
}

pub fn words(text: &str) -> Vec<String> {
    let lower = text.to_lowercase();
    WORD.find_iter(&lower)
        .map(|m| m.as_str().to_string())
        .collect()
}

pub fn stems(text: &str) -> HashSet<String> {
    words(text)
        .into_iter()
        .map(|w| {
            if w.chars().count() <= 3 {
                w
            } else {
                let s = w.strip_suffix("ing").unwrap_or(&w);
                let s = s.strip_suffix("es").unwrap_or(s);
                let s = s.strip_suffix("ed").unwrap_or(s);
                let s = s.strip_suffix('s').unwrap_or(s);
                let s = s.strip_suffix('e').unwrap_or(s);
                s.to_string()
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn request_contains_exact_system_prompt() {
        let req = request("I like tea", &[]);
        assert_eq!(
            req.system.as_deref(),
            Some(
                concat!(
                    "You pick out lasting facts about the user from one message: who they are, family, pets, health, likes, dislikes, habits, plans with dates, where their things are, how they want answers.\n",
                    "Write one line per fact as key: fact. The key is a short topic in snake_case. Write the fact with the user's own words, starting with \"User\".\n",
                    "If a fact is about one of the known keys, use that same key.\n",
                    "Write NONE when the message is a request, a command, a question, small talk, or only true for a moment.\n",
                    "Message: I work night shifts and I hate coriander\n",
                    "job: User works night shifts\n",
                    "food_dislikes: User hates coriander\n",
                    "Message: my exam is on Friday at 9\n",
                    "exam: User's exam is on Friday at 9\n",
                    "Message: set my alarm for 7\n",
                    "NONE\n",
                    "Message: I am bored\n",
                    "NONE",
                )
            )
        );
    }

    #[test]
    fn filters_questions_forgets_and_secrets() {
        assert!(worth_asking("I hate coriander"));
        assert!(!worth_asking("What is my name?"));
        assert!(!worth_asking("Forget my dog"));
        assert!(!worth_asking("My password is 1234"));
    }

    #[test]
    fn drops_hallucinated_and_negated_facts_and_keeps_explicit_remember() {
        assert!(parse(
            "pet: User has a cat called Tom",
            "I have a dog called Biscuit"
        )
        .is_empty());
        assert!(parse("food: User never eats fish", "I like fish").is_empty());
        assert!(parse("food: User likes fish", "I don't like fish").is_empty());
        assert_eq!(
            HashMap::from([("food".to_string(), "User doesn't like fish".to_string())]),
            parse("food: User doesn't like fish", "I don't like fish")
        );
        assert_eq!(
            HashMap::from([("food".to_string(), "User hates fish".to_string())]),
            parse("- food: User hates fish\nNONE", "I hate fish")
        );
        assert_eq!(
            vec!["the router is in the cupboard".to_string()],
            parse("NONE", "Remember that the router is in the cupboard")
                .into_values()
                .collect::<Vec<_>>()
        );
        assert!(parse("NONE", "Remember to buy milk").is_empty());
        assert_eq!(
            vec!["that to do lists help me".to_string()],
            parse("NONE", "remember that to do lists help me")
                .into_values()
                .collect::<Vec<_>>()
        );
    }
}
