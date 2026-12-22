use nova_types::LlmError;

use crate::backend::ParsedMsg;
use crate::wire::call_to_wire;

const THINK_OPEN: &str = "<think>\n";
const THINK_CLOSE: &str = "\n</think>\n\n";

/// Turns incremental `ParsedMsg` snapshots into the brain's internal wire stream
/// without re-emitting retracted or already-sent prefixes.
#[derive(Default)]
pub(crate) struct ReplyStream {
    content_sent: String,
    reasoning_sent: String,
    think_open: bool,
}

impl ReplyStream {
    pub(crate) fn update(&mut self, msg: &ParsedMsg) -> String {
        let mut out = String::new();
        if let Some(delta) = msg.reasoning.strip_prefix(&self.reasoning_sent) {
            if !delta.is_empty() {
                if !self.think_open {
                    out.push_str(THINK_OPEN);
                    self.think_open = true;
                }
                out.push_str(delta);
                self.reasoning_sent.push_str(delta);
            }
        }
        if let Some(delta) = msg.content.strip_prefix(&self.content_sent) {
            if !delta.is_empty() {
                if self.think_open {
                    out.push_str(THINK_CLOSE);
                    self.think_open = false;
                }
                out.push_str(delta);
                self.content_sent.push_str(delta);
            }
        }
        out
    }

    pub(crate) fn finish(&mut self, msg: &ParsedMsg) -> Result<String, LlmError> {
        let mut out = self.update(msg);
        if self.think_open {
            out.push_str(THINK_CLOSE);
            self.think_open = false;
        }
        for call in &msg.tool_calls {
            let wire = call_to_wire(&call.name, &call.arguments).ok_or_else(|| {
                LlmError::ToolCallParse {
                    raw: call.arguments.clone(),
                }
            })?;
            out.push_str(&wire);
        }
        Ok(out)
    }
}
