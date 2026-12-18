use std::sync::Arc;

uniffi::setup_scaffolding!();

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TurnSource {
    Brain,
    Local,
    Voice,
    Bubble,
}

impl From<TurnSource> for nova_types::TurnSource {
    fn from(v: TurnSource) -> Self {
        match v {
            TurnSource::Brain => Self::Brain,
            TurnSource::Local => Self::Local,
            TurnSource::Voice => Self::Voice,
            TurnSource::Bubble => Self::Bubble,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct TurnContext {
    pub tainted: bool,
    pub holds_attachment: bool,
    pub source: TurnSource,
}

impl From<TurnContext> for nova_types::TurnContext {
    fn from(v: TurnContext) -> Self {
        Self {
            tainted: v.tainted,
            holds_attachment: v.holds_attachment,
            source: v.source.into(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Decision {
    Run,
    AskFirst,
    Refuse,
}

impl From<nova_types::Decision> for Decision {
    fn from(v: nova_types::Decision) -> Self {
        match v {
            nova_types::Decision::Run => Self::Run,
            nova_types::Decision::AskFirst => Self::AskFirst,
            nova_types::Decision::Refuse => Self::Refuse,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TapRisk {
    Ordinary,
    Risky,
}

impl From<nova_types::TapRisk> for TapRisk {
    fn from(v: nova_types::TapRisk) -> Self {
        match v {
            nova_types::TapRisk::Ordinary => Self::Ordinary,
            nova_types::TapRisk::Risky => Self::Risky,
        }
    }
}

#[derive(uniffi::Object)]
pub struct Core;

#[uniffi::export]
impl Core {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self)
    }

    pub fn decide(&self, tool: String, ctx: TurnContext) -> Decision {
        nova_policy::decide(&tool, ctx.into()).into()
    }

    pub fn taints_turn(&self, tool: String) -> bool {
        nova_policy::taints_turn(&tool)
    }

    pub fn tap_risk(&self, label: String) -> TapRisk {
        nova_policy::tap_risk(&label).into()
    }
}
