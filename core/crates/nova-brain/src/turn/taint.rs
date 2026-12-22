use std::sync::OnceLock;

use nova_types::{ChatTurn, TurnEvent};
use regex::Regex;

use super::{TurnCtx, TurnState};

pub(super) fn is_history_tainted(unsummarised: &[ChatTurn]) -> bool {
    unsummarised
        .iter()
        .any(|t| !t.from_user && (t.tainted || t.from_file))
}

impl TurnState {
    pub(super) fn mark_tainted(&mut self, ctx: &TurnCtx<'_>) {
        self.tainted = true;
        if !self.tainted_sent {
            self.tainted_sent = true;
            ctx.listener.on_event(TurnEvent::ReplyTainted);
        }
    }
}

pub fn sanitize_markup(text: &str) -> String {
    static RE: OnceLock<Regex> = OnceLock::new();
    let re = RE.get_or_init(|| {
        Regex::new(r"<(\||/?tool_call|/?tool_response|/?untrusted|(?:turn|channel|tool)\|)")
            .expect("valid markup regex")
    });
    re.replace_all(text, |caps: &regex::Captures| format!("‹{}", &caps[0][1..]))
        .into_owned()
}
