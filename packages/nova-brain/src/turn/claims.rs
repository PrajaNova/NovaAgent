use std::borrow::Cow;
use std::sync::OnceLock;

use regex::Regex;

pub(super) const NOT_SENT: &str =
    "I haven't sent anything yet. Tell me who it's for and what to say.";

fn strip_quotes(reply: &str) -> Cow<'_, str> {
    static QUOTED: OnceLock<Regex> = OnceLock::new();
    let quoted =
        QUOTED.get_or_init(|| Regex::new(r#"["\u{201C}][^"\u{201D}]*["\u{201D}]"#).unwrap());
    quoted.replace_all(reply, " ")
}

pub(super) fn claims_sent(reply: &str) -> bool {
    static CLAIM: OnceLock<Regex> = OnceLock::new();
    let claim = CLAIM.get_or_init(|| {
        Regex::new(
            r"(?i)\b(I\s+sent|I['\u{2019}]ve\s+sent|I\s+have\s+sent|has\s+been\s+sent|was\s+sent|I\s+replied|I['\u{2019}]ve\s+replied|I\s+have\s+replied|I\s+messaged|I['\u{2019}]ve\s+messaged|message\s+is\s+on\s+its\s+way)\b",
        )
        .unwrap()
    });
    let unquoted = strip_quotes(reply);
    claim.is_match(&unquoted)
}

pub(super) const NOT_DONE: &str = "I haven't done that yet. Ask me again and I'll do it.";

/// "I've forgotten / deleted / saved / set / turned on …": a reply that says an action happened.
/// On the S22 (2026-12-24) "forget my favourite colour" got "I've forgotten your favourite colour"
/// with no tool call, and the fact stayed.
pub(super) fn claims_done(reply: &str) -> bool {
    static CLAIM: OnceLock<Regex> = OnceLock::new();
    let claim = CLAIM.get_or_init(|| {
        Regex::new(concat!(
            r"(?i)\b(I['\u{2019}]ve|I\s+have|has\s+been|have\s+been|is\s+now|are\s+now)\s+",
            r"(forgotten|deleted|removed|erased|cleared|saved|set|turned\s+(on|off)|switched\s+(on|off)|opened|added|created|cancelled|canceled|on|off)\b",
        ))
        .unwrap()
    });
    claim.is_match(&strip_quotes(reply))
}

/// Memory saves run outside the tool loop, so "I've saved that" is true for these.
pub(super) fn asks_to_remember(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)\bremember\b").unwrap())
        .is_match(input)
}

pub(super) fn is_refusal(reply: &str) -> bool {
    static REFUSAL: OnceLock<Regex> = OnceLock::new();
    let refusal = REFUSAL.get_or_init(|| {
        Regex::new(
            r"(?i)\b(can['\u{2019}]t|cannot|can\s+not|unable\s+to|don['\u{2019}]t\s+have\s+access|do\s+not\s+have\s+access|not\s+able\s+to)\b",
        )
        .unwrap()
    });
    let unquoted = strip_quotes(reply);
    refusal.is_match(&unquoted)
}

/// A numbered options list ("1. ... 2. ...") such as `notifications suggest` writes.
/// Options like "Can't today" are replies to offer, not refusals.
pub(super) fn is_options_list(text: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?s)^\s*1[.)]\s.*\b2[.)]\s").unwrap())
        .is_match(text)
}

pub(super) fn asks_to_send(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"(?i)\b(send|reply|text|tell|forward)\b").unwrap());
    re.is_match(input)
}

pub(super) fn asks_for_action(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        // Verbs that ask the phone to act, plus "my <thing the phone holds>" (S22, 2026-12-24:
        // "what is on my calendar today", "email …", "give me directions …" got a refusal and no retry).
        Regex::new(concat!(
            r"(?i)\b(open|set|start|turn|call|read|show|find|play|check|summarize|summarise|remind|search",
            r"|save|note down|email|e-mail|text|delete|remove|forget|navigate|directions)\b",
            r"|\bmy (calendar|schedule|notes?|files?|battery|notifications|messages|alarms?|timers?|photos|downloads)\b",
        ))
        .unwrap()
    });
    asks_to_send(input) || re.is_match(input)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sent_claims_found() {
        assert!(claims_sent(
            r#"I sent the WhatsApp message to Mahendra Baghel saying "test 2"."#
        ));
        assert!(claims_sent("Your message has been sent."));
        assert!(claims_sent("I've replied to that message."));
        assert!(claims_sent("I messaged Rahul."));
        assert!(claims_sent("The message is on its way."));
    }

    #[test]
    fn quoted_sent_is_not_a_claim() {
        assert!(!claims_sent(r#"He said: "I sent it yesterday""#));
        assert!(!claims_sent("He said: \u{201C}I sent it yesterday\u{201D}"));
    }

    #[test]
    fn plain_text_is_not_a_claim() {
        assert!(!claims_sent("Hello! How can I help?"));
        assert!(!claims_sent("Got it"));
        assert!(!claims_sent("Which chat should I send it to?"));
        assert!(!claims_sent(NOT_SENT));
    }

    #[test]
    fn asks_to_send_words() {
        assert!(asks_to_send("send another one saying test 2"));
        assert!(asks_to_send("reply to that saying got it"));
        assert!(asks_to_send("tell him I'm late"));
        assert!(asks_to_send("text Mom hello"));
        assert!(asks_to_send("forward this to Rahul"));
        assert!(!asks_to_send("summarize that chat"));
        assert!(!asks_to_send("what did he say"));
        assert!(!asks_to_send("hello"));
        assert!(!asks_to_send("summarize my messages"));
    }

    #[test]
    fn options_list_detected() {
        assert!(is_options_list(
            "1. Can't today, sorry 2. Call you later 3. On my way"
        ));
        assert!(is_options_list("1) Sure\n2) Later"));
        assert!(!is_options_list("I can't do that."));
        assert!(!is_options_list("1. Only one"));
    }

    #[test]
    fn is_refusal_words() {
        assert!(is_refusal("I can't send messages directly on your behalf."));
        assert!(is_refusal("I can\u{2019}t send messages directly."));
        assert!(is_refusal("I cannot open that app."));
        assert!(is_refusal("I can not do that right now."));
        assert!(is_refusal("I don't have access to your WhatsApp account."));
        assert!(is_refusal("I don\u{2019}t have access to your messages."));
        assert!(is_refusal("I do not have access to your contacts."));
        assert!(is_refusal("I'm unable to open that."));
        assert!(is_refusal("I am not able to read that chat."));
        assert!(!is_refusal("Hello! How can I help?"));
        assert!(!is_refusal(r#"He said "I can't come"."#));
        assert!(!is_refusal("He said \u{201C}I cannot come\u{201D}."));
    }

    #[test]
    fn asks_for_action_words() {
        assert!(asks_for_action("send a message to Mom"));
        assert!(asks_for_action("open WhatsApp"));
        assert!(asks_for_action("set a timer for 5 minutes"));
        assert!(asks_for_action("read the last message"));
        assert!(asks_for_action("summarize that chat"));
        assert!(asks_for_action("summarise that chat"));
        assert!(asks_for_action("search for coffee"));
        assert!(!asks_for_action("can you fly?"));
        assert!(!asks_for_action("hello"));
    }

    #[test]
    fn done_claims_found() {
        assert!(claims_done(
            "No problem \u{2014} I've forgotten your favourite colour too."
        ));
        assert!(claims_done("Your note has been deleted."));
        assert!(claims_done("Torch is now on."));
        assert!(claims_done("I have set an alarm for 7am."));
        assert!(!claims_done("Your favourite colour is teal."));
        assert!(!claims_done(r#"He said "I've deleted it""#));
        assert!(!claims_done("Which note should I delete?"));
        assert!(asks_to_remember(
            "remember that my favourite colour is teal"
        ));
        assert!(!asks_to_remember("forget my favourite colour"));
    }

    #[test]
    fn asks_for_action_covers_requests_refused_on_the_s22() {
        for input in [
            "what is on my calendar today",
            "save a note that says Example test note buy milk",
            "email test@example.com saying Example test",
            "give me directions to the airport",
            "what is my battery level",
            "forget my favourite colour",
        ] {
            assert!(asks_for_action(input), "{input}");
        }
        assert!(!asks_for_action("what is a calendar"));
        assert!(!asks_for_action("what is 15% of 240"));
    }
}
