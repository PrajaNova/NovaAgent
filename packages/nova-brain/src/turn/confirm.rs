use nova_policy::decide_call;
use nova_types::{Decision, ToolCall, ToolOutcome, TurnContext, TurnEvent};

use super::{TurnCtx, TurnState};

/// Checks policy permission for `call`. Returns `Some(confirm)` or `None` if refused.
pub(super) fn check_permission(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    call: &ToolCall,
) -> Option<bool> {
    // A saved ✓✓ entry skips the card only in an untainted turn (`nova_policy::decide_call`).
    let decision = decide_call(
        call,
        TurnContext {
            tainted: state.tainted,
            holds_attachment: ctx.holds_attachment,
            source: ctx.config.source,
            front_app: ctx.config.front_app.clone(),
            target_app: call.args.get("app").cloned(),
        },
        &ctx.config.allow_list,
    );
    if decision == Decision::Refuse {
        let reply = cancelled_tool_reply(ToolOutcome::Refused, None, Some(&call.tool));
        state.say(ctx, &reply);
        state.final_event = Some(TurnEvent::Done);
        return None;
    }
    Some(decision != Decision::Run)
}

fn lower_first(s: &str) -> String {
    let mut chars = s.chars();
    match chars.next() {
        Some(c) if c.is_ascii_uppercase() => {
            format!("{}{}", c.to_ascii_lowercase(), chars.as_str())
        }
        _ => s.to_string(),
    }
}

pub(super) fn cancelled_tool_reply(
    outcome: ToolOutcome,
    description: Option<&str>,
    tool: Option<&str>,
) -> String {
    let action = match tool.map(str::trim) {
        Some("change_rule") => Some("change the rule".to_string()),
        Some("delete_rule") => Some("delete the rule".to_string()),
        _ => description
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(lower_first),
    };
    match outcome {
        ToolOutcome::Declined => match action {
            Some(a) => format!("I didn't {a}: you didn't approve it."),
            None => "I didn't do that: you didn't approve it.".to_string(),
        },
        ToolOutcome::TimedOut => match action {
            Some(a) => format!("I didn't {a}: you didn't answer in time."),
            None => "I didn't do that: you didn't answer in time.".to_string(),
        },
        ToolOutcome::Refused => match action {
            Some(a) => format!("I didn't {a}: it's not allowed."),
            None => match tool.map(str::trim).filter(|s| !s.is_empty()) {
                Some(t) => format!("I didn't run {t}: it's not allowed."),
                None => "I didn't do that: it's not allowed.".to_string(),
            },
        },
        ToolOutcome::Completed => String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timed_out_says_no_answer() {
        assert_eq!(
            cancelled_tool_reply(ToolOutcome::TimedOut, Some("Turn Wi-Fi off"), None),
            "I didn't turn Wi-Fi off: you didn't answer in time."
        );
        assert_eq!(
            cancelled_tool_reply(ToolOutcome::TimedOut, None, None),
            "I didn't do that: you didn't answer in time."
        );
    }

    #[test]
    fn declined_says_not_approved() {
        assert_eq!(
            cancelled_tool_reply(ToolOutcome::Declined, Some("Turn Wi-Fi off"), None),
            "I didn't turn Wi-Fi off: you didn't approve it."
        );
        assert_eq!(
            cancelled_tool_reply(ToolOutcome::Declined, None, None),
            "I didn't do that: you didn't approve it."
        );
    }

    #[test]
    fn rule_tools_use_plain_verb_phrase() {
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::Declined,
                Some("Umbrella check · Time 08:00 -> 06:30. Nothing else changes."),
                Some("change_rule"),
            ),
            "I didn't change the rule: you didn't approve it."
        );
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::TimedOut,
                Some("Umbrella check · Time 08:00 -> 06:30. Nothing else changes."),
                Some("change_rule"),
            ),
            "I didn't change the rule: you didn't answer in time."
        );
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::Refused,
                Some("Umbrella check · Time 08:00 -> 06:30. Nothing else changes."),
                Some("change_rule"),
            ),
            "I didn't change the rule: it's not allowed."
        );
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::Declined,
                Some("Delete Umbrella check? Its history goes too."),
                Some("delete_rule"),
            ),
            "I didn't delete the rule: you didn't approve it."
        );
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::TimedOut,
                Some("Delete Umbrella check? Its history goes too."),
                Some("delete_rule"),
            ),
            "I didn't delete the rule: you didn't answer in time."
        );
        assert_eq!(
            cancelled_tool_reply(
                ToolOutcome::Refused,
                Some("Delete Umbrella check? Its history goes too."),
                Some("delete_rule"),
            ),
            "I didn't delete the rule: it's not allowed."
        );
    }
}
