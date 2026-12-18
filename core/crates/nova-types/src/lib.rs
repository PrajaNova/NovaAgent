use serde::{Deserialize, Serialize};

/// Where a tool call or tap request originated.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum TurnSource {
    Brain,
    Local,
    Voice,
    Bubble,
}

/// Turn-level state that affects whether a tool may run without asking.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct TurnContext {
    pub tainted: bool,
    pub holds_attachment: bool,
    pub source: TurnSource,
}

/// Policy decision for a tool call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Decision {
    Run,
    AskFirst,
    Refuse,
}

/// Risk level for a screen-control tap target.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TapRisk {
    Ordinary,
    Risky,
}
