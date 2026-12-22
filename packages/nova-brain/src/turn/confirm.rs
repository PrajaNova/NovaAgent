use nova_policy::decide;
use nova_types::{Decision, ToolCall, ToolOutcome, TurnContext, TurnEvent};

use super::{TurnCtx, TurnState};

/// Checks policy permission for `call`. Returns `Some(confirm)` or `None` if refused.
pub(super) fn check_permission(
    ctx: &TurnCtx<'_>,
    state: &mut TurnState,
    call: &ToolCall,
) -> Option<bool> {
    let decision = decide(
        &call.tool,
        TurnContext {
            tainted: state.tainted,
            holds_attachment: ctx.holds_attachment,
            source: ctx.config.source,
            front_app: ctx.config.front_app.clone(),
            target_app: call.args.get("app").cloned(),
        },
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
    let action = description
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(lower_first);
    match outcome {
        ToolOutcome::Declined | ToolOutcome::TimedOut => match action {
            Some(a) => format!("I didn't {a}: you didn't approve it."),
            None => "I didn't do that: you didn't approve it.".to_string(),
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
