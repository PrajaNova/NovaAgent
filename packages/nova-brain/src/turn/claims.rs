use std::sync::OnceLock;

use regex::Regex;

pub(super) const NOT_SENT: &str =
    "I haven't sent anything yet. Tell me who it's for and what to say.";

pub(super) fn claims_sent(reply: &str) -> bool {
    static QUOTED: OnceLock<Regex> = OnceLock::new();
    static CLAIM: OnceLock<Regex> = OnceLock::new();
    let quoted =
        QUOTED.get_or_init(|| Regex::new(r#"["\u{201C}][^"\u{201D}]*["\u{201D}]"#).unwrap());
    let claim = CLAIM.get_or_init(|| {
        Regex::new(
            r"(?i)\b(I\s+sent|I['\u{2019}]ve\s+sent|I\s+have\s+sent|has\s+been\s+sent|was\s+sent|I\s+replied|I['\u{2019}]ve\s+replied|I\s+have\s+replied|I\s+messaged|I['\u{2019}]ve\s+messaged|message\s+is\s+on\s+its\s+way)\b",
        )
        .unwrap()
    });
    let unquoted = quoted.replace_all(reply, " ");
    claim.is_match(&unquoted)
}

pub(super) fn asks_to_send(input: &str) -> bool {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| Regex::new(r"(?i)\b(send|reply|text|tell|forward)\b").unwrap());
    re.is_match(input)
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
}
