use std::collections::HashMap;
use std::sync::{Arc, Mutex};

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

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ParamType {
    String,
    Int,
    TimeHhmm,
    Datetime,
    Enum,
}

impl From<ParamType> for nova_types::ParamType {
    fn from(v: ParamType) -> Self {
        match v {
            ParamType::String => Self::String,
            ParamType::Int => Self::Int,
            ParamType::TimeHhmm => Self::TimeHhmm,
            ParamType::Datetime => Self::Datetime,
            ParamType::Enum => Self::Enum,
        }
    }
}

impl From<nova_types::ParamType> for ParamType {
    fn from(v: nova_types::ParamType) -> Self {
        match v {
            nova_types::ParamType::String => Self::String,
            nova_types::ParamType::Int => Self::Int,
            nova_types::ParamType::TimeHhmm => Self::TimeHhmm,
            nova_types::ParamType::Datetime => Self::Datetime,
            nova_types::ParamType::Enum => Self::Enum,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ParamSpec {
    pub name: String,
    pub param_type: ParamType,
    pub description: String,
    pub required: bool,
    pub enum_values: Vec<String>,
}

impl From<ParamSpec> for nova_types::ParamSpec {
    fn from(v: ParamSpec) -> Self {
        Self {
            name: v.name,
            param_type: v.param_type.into(),
            description: v.description,
            required: v.required,
            enum_values: v.enum_values,
        }
    }
}

impl From<nova_types::ParamSpec> for ParamSpec {
    fn from(v: nova_types::ParamSpec) -> Self {
        Self {
            name: v.name,
            param_type: v.param_type.into(),
            description: v.description,
            required: v.required,
            enum_values: v.enum_values,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ToolSpec {
    pub name: String,
    pub description: String,
    pub params: Vec<ParamSpec>,
    pub direct_reply: bool,
    pub direct_text: bool,
}

impl From<ToolSpec> for nova_types::ToolSpec {
    fn from(v: ToolSpec) -> Self {
        Self {
            name: v.name,
            description: v.description,
            params: v.params.into_iter().map(Into::into).collect(),
            direct_reply: v.direct_reply,
            direct_text: v.direct_text,
        }
    }
}

impl From<nova_types::ToolSpec> for ToolSpec {
    fn from(v: nova_types::ToolSpec) -> Self {
        Self {
            name: v.name,
            description: v.description,
            params: v.params.into_iter().map(Into::into).collect(),
            direct_reply: v.direct_reply,
            direct_text: v.direct_text,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ToolCall {
    pub tool: String,
    pub args: HashMap<String, String>,
}

impl From<ToolCall> for nova_types::ToolCall {
    fn from(v: ToolCall) -> Self {
        Self {
            tool: v.tool,
            args: v.args,
        }
    }
}

impl From<nova_types::ToolCall> for ToolCall {
    fn from(v: nova_types::ToolCall) -> Self {
        Self {
            tool: v.tool,
            args: v.args,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum LlmRole {
    User,
    Model,
}

impl From<nova_types::LlmRole> for LlmRole {
    fn from(v: nova_types::LlmRole) -> Self {
        match v {
            nova_types::LlmRole::User => Self::User,
            nova_types::LlmRole::Model => Self::Model,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct LlmTurn {
    pub role: LlmRole,
    pub text: String,
    pub tool: Option<String>,
}

impl From<nova_types::LlmTurn> for LlmTurn {
    fn from(v: nova_types::LlmTurn) -> Self {
        Self {
            role: v.role.into(),
            text: v.text,
            tool: v.tool,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct LlmRequest {
    pub system: Option<String>,
    pub history: Vec<LlmTurn>,
    pub user: String,
    pub max_tokens: i32,
    pub stop: Vec<String>,
    pub temperature: f64,
    pub tools: Vec<ToolSpec>,
    pub user_tool: Option<String>,
    pub images: Vec<String>,
    pub thinking_tokens: i32,
}

impl From<nova_types::LlmRequest> for LlmRequest {
    fn from(v: nova_types::LlmRequest) -> Self {
        Self {
            system: v.system,
            history: v.history.into_iter().map(Into::into).collect(),
            user: v.user,
            max_tokens: v.max_tokens,
            stop: v.stop,
            temperature: v.temperature,
            tools: v.tools.into_iter().map(Into::into).collect(),
            user_tool: v.user_tool,
            images: v.images,
            thinking_tokens: v.thinking_tokens,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Skill {
    pub id: String,
    pub name: String,
    pub description: String,
    pub tools: Vec<String>,
    pub body: String,
    pub apps: Vec<String>,
}

impl From<Skill> for nova_types::Skill {
    fn from(v: Skill) -> Self {
        Self {
            id: v.id,
            name: v.name,
            description: v.description,
            tools: v.tools,
            body: v.body,
            apps: v.apps,
        }
    }
}

impl From<nova_types::Skill> for Skill {
    fn from(v: nova_types::Skill) -> Self {
        Self {
            id: v.id,
            name: v.name,
            description: v.description,
            tools: v.tools,
            body: v.body,
            apps: v.apps,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AppSearchItem {
    pub id: String,
    pub label: String,
    pub search_key: String,
    pub is_work: bool,
}

impl From<AppSearchItem> for nova_types::AppSearchItem {
    fn from(v: AppSearchItem) -> Self {
        Self {
            id: v.id,
            label: v.label,
            search_key: v.search_key,
            is_work: v.is_work,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AppSearchHit {
    pub id: String,
    pub label: String,
    pub tier: i32,
}

impl From<nova_types::AppSearchHit> for AppSearchHit {
    fn from(v: nova_types::AppSearchHit) -> Self {
        Self {
            id: v.id,
            label: v.label,
            tier: v.tier,
        }
    }
}

#[derive(uniffi::Object)]
pub struct ThinkFilter {
    inner: Mutex<nova_brain::think_filter::ThinkFilter>,
}

#[uniffi::export]
impl ThinkFilter {
    #[uniffi::constructor]
    pub fn new(open_tag: String, close_tag: String, release_unclosed: bool) -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(nova_brain::think_filter::ThinkFilter::new(
                open_tag,
                close_tag,
                release_unclosed,
            )),
        })
    }

    #[uniffi::constructor]
    pub fn tool_responses() -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(nova_brain::think_filter::ThinkFilter::tool_responses()),
        })
    }

    pub fn feed(&self, chunk: String) -> String {
        self.inner.lock().expect("think filter lock").feed(&chunk)
    }

    pub fn flush(&self) -> String {
        self.inner.lock().expect("think filter lock").flush()
    }
}

#[derive(uniffi::Object)]
pub struct ToolCallFilter {
    inner: Mutex<nova_brain::tool_call_parser::ToolCallFilter>,
}

#[uniffi::export]
impl ToolCallFilter {
    #[uniffi::constructor]
    pub fn new(open_tag: String, close_tag: String, bare_json: bool) -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(nova_brain::tool_call_parser::ToolCallFilter::new(
                open_tag, close_tag, bare_json,
            )),
        })
    }

    pub fn feed(&self, chunk: String) -> String {
        self.inner
            .lock()
            .expect("tool call filter lock")
            .feed(&chunk)
    }

    pub fn flush(&self) -> String {
        self.inner.lock().expect("tool call filter lock").flush()
    }

    pub fn call(&self) -> Option<String> {
        self.inner
            .lock()
            .expect("tool call filter lock")
            .call()
            .map(str::to_string)
    }

    pub fn saw_call(&self) -> bool {
        self.inner.lock().expect("tool call filter lock").saw_call()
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

    pub fn parse_tool_call(&self, text: String) -> Option<ToolCall> {
        nova_brain::tool_call_parser::parse(&text).map(Into::into)
    }

    pub fn has_duplicate_json_keys(&self, raw: String) -> bool {
        nova_brain::tool_call_parser::has_duplicate_keys(&raw)
    }

    pub fn format_tool_call(&self, call: ToolCall) -> String {
        nova_brain::tool_wire::format_call(&call.into())
    }

    pub fn parse_call_turn(&self, text: String) -> Option<ToolCall> {
        nova_brain::tool_wire::parse_call_turn(&text).map(Into::into)
    }

    pub fn to_open_api_json(&self, spec: ToolSpec) -> String {
        nova_brain::native_tools::to_open_api_json(&spec.into())
    }

    pub fn app_search_normalize(&self, s: String) -> String {
        nova_brain::app_search::normalize(&s)
    }

    pub fn app_search_filter(&self, query: String, apps: Vec<AppSearchItem>) -> Vec<AppSearchHit> {
        let items: Vec<nova_types::AppSearchItem> = apps.into_iter().map(Into::into).collect();
        nova_brain::app_search::filter(&query, &items)
            .into_iter()
            .map(Into::into)
            .collect()
    }

    pub fn fact_worth_asking(&self, message: String) -> bool {
        nova_brain::fact_finder::worth_asking(&message)
    }

    pub fn fact_request(&self, message: String, keys: Vec<String>) -> LlmRequest {
        nova_brain::fact_finder::request(&message, &keys).into()
    }

    pub fn fact_parse(&self, reply: String, message: String) -> HashMap<String, String> {
        nova_brain::fact_finder::parse(&reply, &message)
    }

    pub fn fact_words(&self, text: String) -> Vec<String> {
        nova_brain::fact_finder::words(&text)
    }

    pub fn fact_stems(&self, text: String) -> Vec<String> {
        nova_brain::fact_finder::stems(&text).into_iter().collect()
    }

    pub fn prompts_system(
        &self,
        now_iso: String,
        tools: Vec<ToolSpec>,
        skills: Vec<Skill>,
        active: Option<Skill>,
        facts: String,
        summary: String,
    ) -> String {
        let t: Vec<nova_types::ToolSpec> = tools.into_iter().map(Into::into).collect();
        let s: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        let a: Option<nova_types::Skill> = active.map(Into::into);
        nova_brain::prompts::system(&now_iso, &t, &s, a.as_ref(), &facts, &summary)
    }

    pub fn prompts_tools_for(
        &self,
        specs: Vec<ToolSpec>,
        text: String,
        skills: Vec<Skill>,
    ) -> Vec<ToolSpec> {
        let sp: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        let sk: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        nova_brain::prompts::tools_for(&sp, &text, &sk)
            .into_iter()
            .map(Into::into)
            .collect()
    }

    pub fn local_parser_parse(
        &self,
        input: String,
        now_iso: String,
        apps: Vec<AppSearchItem>,
        specs: Vec<ToolSpec>,
    ) -> Option<Vec<ToolCall>> {
        let a: Vec<nova_types::AppSearchItem> = apps.into_iter().map(Into::into).collect();
        let sp: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        nova_brain::local_parser::parse(&input, &now_iso, &a, &sp)
            .map(|calls| calls.into_iter().map(Into::into).collect())
    }

    pub fn all_tool_specs(&self) -> Vec<ToolSpec> {
        nova_brain::tool_specs::all_specs()
            .into_iter()
            .map(Into::into)
            .collect()
    }

    pub fn tool_registry_validate(&self, specs: Vec<ToolSpec>, call: ToolCall) -> Option<String> {
        let sp: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        nova_brain::tool_registry::validate(&sp, &call.into())
    }

    pub fn tool_registry_normalize(&self, specs: Vec<ToolSpec>, call: ToolCall) -> ToolCall {
        let sp: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        nova_brain::tool_registry::normalize(&sp, &call.into()).into()
    }

    pub fn parse_skill(&self, id: String, text: String, known_tools: Vec<String>) -> Option<Skill> {
        let known: std::collections::HashSet<String> = known_tools.into_iter().collect();
        nova_brain::skills::parse_skill(&id, &text, &known).map(Into::into)
    }

    pub fn skills_for_app(&self, skills: Vec<Skill>, text: String) -> Option<Skill> {
        let sk: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        nova_brain::skills::for_app(&sk, &text)
            .cloned()
            .map(Into::into)
    }

    pub fn skills_index(&self, skills: Vec<Skill>) -> String {
        let sk: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        nova_brain::skills::index(&sk)
    }
}
