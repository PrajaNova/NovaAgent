use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

uniffi::setup_scaffolding!();

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TurnSource {
    Brain,
    Local,
    Voice,
    Bubble,
    Task,
}

impl From<TurnSource> for nova_types::TurnSource {
    fn from(v: TurnSource) -> Self {
        match v {
            TurnSource::Brain => Self::Brain,
            TurnSource::Local => Self::Local,
            TurnSource::Voice => Self::Voice,
            TurnSource::Bubble => Self::Bubble,
            TurnSource::Task => Self::Task,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TurnContext {
    pub tainted: bool,
    pub holds_attachment: bool,
    pub source: TurnSource,
    pub front_app: Option<String>,
    pub target_app: Option<String>,
}

impl From<TurnContext> for nova_types::TurnContext {
    fn from(v: TurnContext) -> Self {
        Self {
            tainted: v.tainted,
            holds_attachment: v.holds_attachment,
            source: v.source.into(),
            front_app: v.front_app,
            target_app: v.target_app,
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

impl From<LlmRole> for nova_types::LlmRole {
    fn from(v: LlmRole) -> Self {
        match v {
            LlmRole::User => Self::User,
            LlmRole::Model => Self::Model,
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

impl From<LlmTurn> for nova_types::LlmTurn {
    fn from(v: LlmTurn) -> Self {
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
    pub callable_tools: Vec<ToolSpec>,
    pub call_only_callable: bool,
    pub require_callable_tool: bool,
    pub keep_prompt: bool,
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
            callable_tools: v.callable_tools.into_iter().map(Into::into).collect(),
            call_only_callable: v.call_only_callable,
            require_callable_tool: v.require_callable_tool,
            keep_prompt: v.keep_prompt,
            user_tool: v.user_tool,
            images: v.images,
            thinking_tokens: v.thinking_tokens,
        }
    }
}

impl From<LlmRequest> for nova_types::LlmRequest {
    fn from(v: LlmRequest) -> Self {
        Self {
            system: v.system,
            history: v.history.into_iter().map(Into::into).collect(),
            user: v.user,
            max_tokens: v.max_tokens,
            stop: v.stop,
            temperature: v.temperature,
            tools: v.tools.into_iter().map(Into::into).collect(),
            callable_tools: v.callable_tools.into_iter().map(Into::into).collect(),
            call_only_callable: v.call_only_callable,
            require_callable_tool: v.require_callable_tool,
            keep_prompt: v.keep_prompt,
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
    #[uniffi(default)]
    pub examples: Vec<String>,
    #[uniffi(default)]
    pub search: Vec<String>,
}

impl From<Skill> for nova_types::Skill {
    fn from(v: Skill) -> Self {
        Self {
            id: v.id,
            name: v.name,
            description: v.description,
            tools: v.tools,
            examples: v.examples,
            search: v.search,
            body: v.body,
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
            examples: v.examples,
            search: v.search,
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NoticeItem {
    pub id: u32,
    pub app: String,
    pub title: String,
    pub text: String,
    pub posted_ms: i64,
    pub can_reply: bool,
}

impl From<NoticeItem> for nova_types::NoticeItem {
    fn from(v: NoticeItem) -> Self {
        Self {
            id: v.id,
            app: v.app,
            title: v.title,
            text: v.text,
            posted_ms: v.posted_ms,
            can_reply: v.can_reply,
        }
    }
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

    pub fn policy_key(&self, tool: String, action: Option<String>) -> String {
        nova_policy::policy_key(&tool, action.as_deref())
    }

    pub fn decide(&self, tool: String, ctx: TurnContext) -> Decision {
        nova_policy::decide(&tool, ctx.into()).into()
    }

    pub fn decide_rule_step(&self, tool_key: String, saved_action_key: Option<String>) -> Decision {
        nova_policy::decide_rule_step(&tool_key, saved_action_key.as_deref()).into()
    }

    pub fn decide_task_rule_step(&self, tool_key: String) -> Decision {
        nova_policy::decide_task_rule_step(&tool_key).into()
    }

    pub fn decide_ask_me_tap(&self, tool_key: String, saved_action_key: String) -> Decision {
        nova_policy::decide_ask_me_tap(&tool_key, &saved_action_key).into()
    }

    /// Checks the `schedule_task` tool's arguments; `error` is one short question for the user.
    pub fn rule_from_args(&self, args: HashMap<String, String>) -> RuleCheck {
        match nova_brain::rules::rule_from_args(&args.into_iter().collect()) {
            Ok(d) => RuleCheck {
                record: Some(draft_to_record(d)),
                error: None,
            },
            Err(e) => RuleCheck {
                record: None,
                error: Some(e),
            },
        }
    }

    pub fn describe_rule(&self, record: TaskRecord) -> String {
        nova_brain::rules::describe_rule(&record_to_draft(&record))
    }

    pub fn rule_in_window(&self, from: String, to: String, hhmm: String) -> bool {
        nova_brain::rules::in_window(&from, &to, &hhmm)
    }

    pub fn rule_action_key(&self, record: TaskRecord) -> Option<String> {
        nova_brain::rules::saved_action_key(&record_to_draft(&record))
    }

    pub fn find_rule(&self, records: Vec<TaskRecord>, query: String) -> RuleMatchResult {
        let entries: Vec<nova_brain::rules::RuleEntry> = records
            .iter()
            .map(|r| nova_brain::rules::RuleEntry {
                name: r.name.clone(),
                draft: record_to_draft(r),
            })
            .collect();
        match nova_brain::rules::find_rule(&entries, &query) {
            Ok(idx) => RuleMatchResult {
                record: Some(records[idx].clone()),
                error: None,
            },
            Err(e) => RuleMatchResult {
                record: None,
                error: Some(e),
            },
        }
    }

    pub fn change_rule(
        &self,
        existing: TaskRecord,
        args: HashMap<String, String>,
    ) -> RuleChangeResult {
        match nova_brain::rules::change_rule(
            &existing.name,
            &record_to_draft(&existing),
            existing.enabled,
            &args.into_iter().collect(),
        ) {
            Ok(c) => {
                let mut record = draft_to_record(c.draft);
                record.id = existing.id;
                record.name = existing.name;
                record.enabled = c.enabled;
                record.last_run_ms = existing.last_run_ms;
                record.last_result = existing.last_result;
                RuleChangeResult {
                    record: Some(record),
                    description: Some(c.description),
                    error: None,
                }
            }
            Err(e) => RuleChangeResult {
                record: None,
                description: None,
                error: Some(e),
            },
        }
    }

    pub fn rule_label(&self, record: TaskRecord) -> String {
        nova_brain::rules::rule_label(&record.name, &record_to_draft(&record))
    }

    pub fn format_rule_line(&self, record: TaskRecord, next_run: String) -> String {
        nova_brain::rules::format_rule_line(
            &record.name,
            &record_to_draft(&record),
            record.enabled,
            &next_run,
        )
    }

    pub fn delete_rule_desc(&self, record: TaskRecord) -> String {
        nova_brain::rules::delete_rule_desc(&record.name, &record_to_draft(&record))
    }

    /// True when ✓✓ "always allow" may be offered for this (pending card's) tool call.
    pub fn can_always_allow(&self, call: ToolCall) -> bool {
        nova_policy::can_always_allow(&call.into())
    }

    /// The entry ✓✓ would save for this call (key, tool, target, label), or `None` if it can't be saved.
    pub fn allow_entry(&self, call: ToolCall) -> Option<AllowEntry> {
        nova_policy::allow_entry(&call.into()).map(Into::into)
    }

    /// `decide` for a whole call, with the saved ✓✓ keys: a saved call runs only in an untainted turn.
    /// For host-side cards the turn loop doesn't decide, such as `screen_confirm`.
    pub fn decide_call(
        &self,
        call: ToolCall,
        ctx: TurnContext,
        allow_list: Vec<String>,
    ) -> Decision {
        nova_policy::decide_call(&call.into(), ctx.into(), &allow_list).into()
    }

    /// The Undo button for a finished call: its label and the inverse call, or `None` (nova-policy decides).
    pub fn undo_for(&self, call: ToolCall) -> Option<UndoAction> {
        nova_policy::undo_for(&call.into()).map(|u| UndoAction {
            label: u.label,
            call: u.call.into(),
        })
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

    pub fn notices_summary(&self, items: Vec<NoticeItem>) -> String {
        let items: Vec<nova_types::NoticeItem> = items.into_iter().map(Into::into).collect();
        nova_brain::notices::summary(&items)
    }

    pub fn notices_suggest_context(
        &self,
        items: Vec<NoticeItem>,
        target_id: u32,
    ) -> Option<String> {
        let items: Vec<nova_types::NoticeItem> = items.into_iter().map(Into::into).collect();
        nova_brain::notices::suggest_context(&items, target_id)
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
        active: Vec<Skill>,
        facts: String,
        summary: String,
    ) -> String {
        let t: Vec<nova_types::ToolSpec> = tools.into_iter().map(Into::into).collect();
        let s: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        let a: Vec<nova_types::Skill> = active.into_iter().map(Into::into).collect();
        nova_brain::prompts::system(&now_iso, &t, &s, &a, &facts, &summary, false)
    }

    pub fn prompts_summary(&self) -> String {
        nova_brain::prompts::SUMMARY_PROMPT.to_string()
    }

    pub fn prompts_attachment_default_ask(&self) -> String {
        nova_brain::prompts::ATTACHMENT_DEFAULT_ASK.to_string()
    }

    pub fn prompts_attachment_system(&self) -> String {
        nova_brain::prompts::ATTACHMENT_SYSTEM.to_string()
    }

    pub fn prompts_attachment_picture_summary(&self) -> String {
        nova_brain::prompts::ATTACHMENT_PICTURE_SUMMARY.to_string()
    }

    pub fn prompts_attachment_document_summary(&self) -> String {
        nova_brain::prompts::ATTACHMENT_DOCUMENT_SUMMARY.to_string()
    }

    pub fn prompts_attachment_part(&self) -> String {
        nova_brain::prompts::ATTACHMENT_PART.to_string()
    }

    pub fn prompts_attachment_transcribe(&self) -> String {
        nova_brain::prompts::ATTACHMENT_TRANSCRIBE.to_string()
    }

    pub fn prompts_screen_task_system(&self) -> String {
        nova_brain::prompts::SCREEN_TASK_SYSTEM.to_string()
    }

    pub fn prompts_screen_task_user(
        &self,
        app: String,
        task: String,
        already_done: String,
        note: String,
        outline: String,
        more: String,
    ) -> String {
        nova_brain::prompts::screen_task_user(&app, &task, &already_done, &note, &outline, &more)
    }

    pub fn prompts_rule_reply(&self, note: String, messages: Vec<String>) -> String {
        nova_brain::prompts::rule_reply(&note, &messages)
    }

    pub fn prompts_task_input_plain(&self, request: String) -> String {
        nova_brain::prompts::task_input_plain(&request)
    }

    pub fn prompts_task_input_with_reads(&self, request: String, reads: String) -> String {
        nova_brain::prompts::task_input_with_reads(&request, &reads)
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

    pub fn skills_index(&self, skills: Vec<Skill>) -> String {
        let sk: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        nova_brain::skills::index(&sk)
    }

    pub fn search_tools(
        &self,
        query: String,
        specs: Vec<ToolSpec>,
        skills: Vec<Skill>,
    ) -> Vec<String> {
        let host: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        let sp = nova_brain::merged_tools::model_specs(&host);
        let sk: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        nova_brain::search_tools::search(&query, &sp, &sk, &[])
            .hits
            .into_iter()
            .map(|h| h.name)
            .collect()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChatTurn {
    pub from_user: bool,
    pub text: String,
    pub tainted: bool,
    pub from_file: bool,
}

impl From<ChatTurn> for nova_types::ChatTurn {
    fn from(v: ChatTurn) -> Self {
        Self {
            from_user: v.from_user,
            text: v.text,
            tainted: v.tainted,
            from_file: v.from_file,
        }
    }
}

impl From<nova_types::ChatTurn> for ChatTurn {
    fn from(v: nova_types::ChatTurn) -> Self {
        Self {
            from_user: v.from_user,
            text: v.text,
            tainted: v.tainted,
            from_file: v.from_file,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct LlmOptions {
    pub context_tokens: i32,
    pub temperature: f64,
    pub thinking_tokens: i32,
    /// The app's "Run on GPU or CPU" setting; it was dropped here before 2026-12-23.
    #[uniffi(default = false)]
    pub cpu_only: bool,
}

impl From<LlmOptions> for nova_types::LlmOptions {
    fn from(v: LlmOptions) -> Self {
        Self {
            context_tokens: v.context_tokens,
            temperature: v.temperature,
            thinking_tokens: v.thinking_tokens,
            cpu_only: v.cpu_only,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiLlmError {
    NotDownloaded,
    LoadFailed {
        detail: String,
    },
    NotEnoughMemory {
        detail: Option<String>,
    },
    OutOfMemory,
    ContextOverflow,
    NoVision,
    ToolCallParse {
        raw: String,
    },
    GenerationFailed {
        evicted_switch: bool,
        evicted_delete: bool,
        detail: String,
    },
}

impl From<nova_types::LlmError> for FfiLlmError {
    fn from(v: nova_types::LlmError) -> Self {
        match v {
            nova_types::LlmError::NotDownloaded => Self::NotDownloaded,
            nova_types::LlmError::LoadFailed { message } => Self::LoadFailed { detail: message },
            nova_types::LlmError::NotEnoughMemory { message } => {
                Self::NotEnoughMemory { detail: message }
            }
            nova_types::LlmError::OutOfMemory => Self::OutOfMemory,
            nova_types::LlmError::ContextOverflow => Self::ContextOverflow,
            nova_types::LlmError::NoVision => Self::NoVision,
            nova_types::LlmError::ToolCallParse { raw } => Self::ToolCallParse { raw },
            nova_types::LlmError::GenerationFailed {
                evicted_switch,
                evicted_delete,
                message,
            } => Self::GenerationFailed {
                evicted_switch,
                evicted_delete,
                detail: message,
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum SlotState {
    Unloaded,
    Loading,
    Ready { backend: String },
    Failed { error: FfiLlmError },
}

impl From<nova_types::SlotState> for SlotState {
    fn from(v: nova_types::SlotState) -> Self {
        match v {
            nova_types::SlotState::Unloaded => Self::Unloaded,
            nova_types::SlotState::Loading => Self::Loading,
            nova_types::SlotState::Ready { backend } => Self::Ready { backend },
            nova_types::SlotState::Failed { error } => Self::Failed {
                error: error.into(),
            },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum EvictReason {
    Switch,
    Delete,
}

impl From<EvictReason> for nova_types::EvictReason {
    fn from(v: EvictReason) -> Self {
        match v {
            EvictReason::Switch => Self::Switch,
            EvictReason::Delete => Self::Delete,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ModelMemorySpec {
    pub name: String,
    pub memory_bytes: Option<i64>,
    pub measured_peak_bytes: Option<i64>,
    pub measured_vision_peak_bytes: Option<i64>,
    pub min_total_ram_gb: Option<i32>,
}

impl From<ModelMemorySpec> for nova_types::ModelMemorySpec {
    fn from(v: ModelMemorySpec) -> Self {
        Self {
            name: v.name,
            memory_bytes: v.memory_bytes,
            measured_peak_bytes: v.measured_peak_bytes,
            measured_vision_peak_bytes: v.measured_vision_peak_bytes,
            min_total_ram_gb: v.min_total_ram_gb,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MemoryRefusal {
    pub model_name: String,
    pub need_bytes: i64,
    pub free_bytes: i64,
    pub message: String,
}

impl From<nova_types::MemoryRefusal> for MemoryRefusal {
    fn from(v: nova_types::MemoryRefusal) -> Self {
        Self {
            model_name: v.model_name,
            need_bytes: v.need_bytes,
            free_bytes: v.free_bytes,
            message: v.message,
        }
    }
}

#[uniffi::export]
pub fn memory_need(
    model: ModelMemorySpec,
    file_bytes: i64,
    context_tokens: i32,
    vision: bool,
) -> i64 {
    nova_brain::llm::memory_need(&model.into(), file_bytes, context_tokens, vision)
}

#[uniffi::export]
pub fn memory_check(
    model: ModelMemorySpec,
    file_bytes: i64,
    context_tokens: i32,
    vision: bool,
    avail_bytes: i64,
    reserve_bytes: i64,
) -> Option<MemoryRefusal> {
    nova_brain::llm::memory_check(
        &model.into(),
        file_bytes,
        context_tokens,
        vision,
        avail_bytes,
        reserve_bytes,
    )
    .map(Into::into)
}

#[uniffi::export]
pub fn below_min_ram(model: ModelMemorySpec, total_bytes: i64) -> bool {
    nova_brain::llm::below_min_ram(&model.into(), total_bytes)
}

#[uniffi::export]
pub fn likely_too_big(model: ModelMemorySpec, size_bytes: i64, total_bytes: i64) -> bool {
    nova_brain::llm::likely_too_big(&model.into(), size_bytes, total_bytes)
}

#[uniffi::export]
pub fn max_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    nova_brain::llm::max_parameters_for_ram(total_ram_bytes)
}

#[uniffi::export]
pub fn recommended_memory_budget(total_ram_bytes: i64) -> i64 {
    nova_brain::llm::recommended_memory_budget(total_ram_bytes)
}

#[uniffi::export]
pub fn max_recommended_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    nova_brain::llm::max_recommended_parameters_for_ram(total_ram_bytes)
}

#[uniffi::export]
pub fn max_delta_net_parameters_for_ram(total_ram_bytes: i64) -> i64 {
    nova_brain::llm::max_delta_net_parameters_for_ram(total_ram_bytes)
}

#[uniffi::export]
pub fn recommended_file(
    total_ram_bytes: i64,
    delta_net_cpu_only: bool,
    architecture: Option<String>,
    parameter_count: Option<i64>,
    file_names: Vec<String>,
) -> Option<String> {
    nova_brain::llm::recommend_model(
        total_ram_bytes,
        delta_net_cpu_only,
        architecture.as_deref(),
        parameter_count,
        &file_names,
    )
}

impl std::fmt::Display for FfiLlmError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for FfiLlmError {}

impl From<FfiLlmError> for nova_types::LlmError {
    fn from(v: FfiLlmError) -> Self {
        match v {
            FfiLlmError::NotDownloaded => Self::NotDownloaded,
            FfiLlmError::LoadFailed { detail } => Self::LoadFailed { message: detail },
            FfiLlmError::NotEnoughMemory { detail } => Self::NotEnoughMemory { message: detail },
            FfiLlmError::OutOfMemory => Self::OutOfMemory,
            FfiLlmError::ContextOverflow => Self::ContextOverflow,
            FfiLlmError::NoVision => Self::NoVision,
            FfiLlmError::ToolCallParse { raw } => Self::ToolCallParse { raw },
            FfiLlmError::GenerationFailed {
                evicted_switch,
                evicted_delete,
                detail,
            } => Self::GenerationFailed {
                evicted_switch,
                evicted_delete,
                message: detail,
            },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ToolOutcome {
    Completed,
    Declined,
    TimedOut,
    Refused,
}

impl From<ToolOutcome> for nova_types::ToolOutcome {
    fn from(v: ToolOutcome) -> Self {
        match v {
            ToolOutcome::Completed => Self::Completed,
            ToolOutcome::Declined => Self::Declined,
            ToolOutcome::TimedOut => Self::TimedOut,
            ToolOutcome::Refused => Self::Refused,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ToolResult {
    pub text: String,
    pub is_error: bool,
    pub outcome: ToolOutcome,
    pub description: Option<String>,
}

impl From<ToolResult> for nova_types::ToolResult {
    fn from(v: ToolResult) -> Self {
        Self {
            text: v.text,
            is_error: v.is_error,
            outcome: v.outcome.into(),
            description: v.description,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TurnAction {
    OpenPhoneBrainSettings,
    UseDefaultModel,
}

impl From<nova_types::TurnAction> for TurnAction {
    fn from(v: nova_types::TurnAction) -> Self {
        match v {
            nova_types::TurnAction::OpenPhoneBrainSettings => Self::OpenPhoneBrainSettings,
            nova_types::TurnAction::UseDefaultModel => Self::UseDefaultModel,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ReplyStats {
    pub rounds: u32,
    pub prompt_tokens: u32,
    pub reused_tokens: u32,
    pub out_tokens: u32,
    pub prefill_ms: u64,
    pub decode_ms: u64,
}

impl From<nova_types::ReplyStats> for ReplyStats {
    fn from(v: nova_types::ReplyStats) -> Self {
        Self {
            rounds: v.rounds,
            prompt_tokens: v.prompt_tokens,
            reused_tokens: v.reused_tokens,
            out_tokens: v.out_tokens,
            prefill_ms: v.prefill_ms,
            decode_ms: v.decode_ms,
        }
    }
}

impl From<ReplyStats> for nova_types::ReplyStats {
    fn from(v: ReplyStats) -> Self {
        Self {
            rounds: v.rounds,
            prompt_tokens: v.prompt_tokens,
            reused_tokens: v.reused_tokens,
            out_tokens: v.out_tokens,
            prefill_ms: v.prefill_ms,
            decode_ms: v.decode_ms,
        }
    }
}

#[uniffi::export]
pub fn format_reply_stats(stats: ReplyStats) -> String {
    nova_brain::reply_stats::format(&stats.into())
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum TurnEvent {
    Status {
        text: String,
    },
    TextDelta {
        text: String,
    },
    ReplyTainted,
    Stats {
        stats: ReplyStats,
    },
    Done,
    Failed {
        message: String,
        retryable: bool,
        action: Option<TurnAction>,
    },
}

impl From<nova_types::TurnEvent> for TurnEvent {
    fn from(v: nova_types::TurnEvent) -> Self {
        match v {
            nova_types::TurnEvent::Status { text } => Self::Status { text },
            nova_types::TurnEvent::TextDelta { text } => Self::TextDelta { text },
            nova_types::TurnEvent::ReplyTainted => Self::ReplyTainted,
            nova_types::TurnEvent::Stats { stats } => Self::Stats {
                stats: stats.into(),
            },
            nova_types::TurnEvent::Done => Self::Done,
            nova_types::TurnEvent::Failed {
                message,
                retryable,
                action,
            } => Self::Failed {
                message,
                retryable,
                action: action.map(Into::into),
            },
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct KnownContext {
    pub facts: String,
    pub summary: String,
    pub unsummarised: Vec<ChatTurn>,
    pub front_app: String,
}

impl From<KnownContext> for nova_types::KnownContext {
    fn from(v: KnownContext) -> Self {
        Self {
            facts: v.facts,
            summary: v.summary,
            unsummarised: v.unsummarised.into_iter().map(Into::into).collect(),
            front_app: v.front_app,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TurnConfig {
    pub max_tokens: i32,
    pub min_free_tokens: i32,
    pub specs: Vec<ToolSpec>,
    pub skills: Vec<Skill>,
    pub learns: bool,
    pub front_app: Option<String>,
    /// Saved ✓✓ keys, from `AllowListStore::allow_list_keys()`; they skip the confirm card only in
    /// an untainted turn.
    #[uniffi(default)]
    pub allow_list: Vec<String>,
}

impl From<TurnConfig> for nova_brain::turn::TurnConfig {
    fn from(v: TurnConfig) -> Self {
        Self {
            max_tokens: v.max_tokens,
            min_free_tokens: v.min_free_tokens,
            specs: v.specs.into_iter().map(Into::into).collect(),
            skills: v.skills.into_iter().map(Into::into).collect(),
            learns: v.learns,
            initial_tainted: false,
            source: nova_types::TurnSource::Brain,
            front_app: v.front_app,
            allow_list: v.allow_list,
            retriever: None,
        }
    }
}

// UniFFI requires `with_foreign` traits to be declared in this crate with FFI types;
// the adapters below forward them directly to the corresponding `nova_ports` traits.
#[uniffi::export(with_foreign)]
pub trait TokenSink: Send + Sync {
    fn on_chunk(&self, chunk: String);
}

#[uniffi::export(with_foreign)]
pub trait SlotHost: Send + Sync {
    fn model_file(&self) -> Result<Option<String>, FfiLlmError>;
    fn gate(&self, path: String, vision: bool) -> Result<(), FfiLlmError>;
    fn on_loaded(&self, path: String, vision: bool);
    fn after_first_reply(&self, path: String, vision: bool);
    fn on_state_changed(&self, state: SlotState);
    fn on_switching_changed(&self, switching: u32);
    fn schedule_unload(&self, delay_ms: u64, token: u64);
    fn cancel_unload(&self);
    fn set_parked(&self, parked: bool);
}

#[uniffi::export(with_foreign)]
pub trait TurnListener: Send + Sync {
    fn on_event(&self, event: TurnEvent);
}

#[uniffi::export(with_foreign)]
pub trait PhoneHost: Send + Sync {
    fn now_local(&self) -> String;
    fn apps(&self) -> Vec<AppSearchItem>;
    fn options(&self) -> LlmOptions;
    fn model_id(&self) -> String;
    fn known_context(
        &self,
        input: String,
        history: Vec<ChatTurn>,
        max_facts_chars: i32,
    ) -> KnownContext;
    fn run_step(&self, turn_id: i64, call: ToolCall, require_confirm: bool) -> ToolResult;
    fn run_screen_task(&self, turn_id: i64, app: String, goal: String) -> Option<ToolResult>;
    fn after_turn(&self, input: String, history: Vec<ChatTurn>, max_turns: i32);
    fn trace(&self, msg: String);
}

struct FfiSinkAdapter(Arc<dyn TokenSink>);

impl nova_ports::TokenSink for FfiSinkAdapter {
    fn on_chunk(&self, chunk: String) {
        self.0.on_chunk(chunk);
    }
}

struct SlotHostAdapter(Arc<dyn SlotHost>);

impl nova_ports::SlotHost for SlotHostAdapter {
    fn model_file(&self) -> Result<Option<String>, nova_types::LlmError> {
        self.0.model_file().map_err(Into::into)
    }
    fn gate(&self, path: String, vision: bool) -> Result<(), nova_types::LlmError> {
        self.0.gate(path, vision).map_err(Into::into)
    }
    fn on_loaded(&self, path: String, vision: bool) {
        self.0.on_loaded(path, vision);
    }
    fn after_first_reply(&self, path: String, vision: bool) {
        self.0.after_first_reply(path, vision);
    }
    fn on_state_changed(&self, state: nova_types::SlotState) {
        self.0.on_state_changed(state.into());
    }
    fn on_switching_changed(&self, switching: u32) {
        self.0.on_switching_changed(switching);
    }
    fn schedule_unload(&self, delay_ms: u64, token: u64) {
        self.0.schedule_unload(delay_ms, token);
    }
    fn cancel_unload(&self) {
        self.0.cancel_unload();
    }
    fn set_parked(&self, parked: bool) {
        self.0.set_parked(parked);
    }
}

struct HostAdapter(Arc<dyn PhoneHost>);

impl nova_ports::PhoneHost for HostAdapter {
    fn now_local(&self) -> String {
        self.0.now_local()
    }
    fn apps(&self) -> Vec<nova_types::AppSearchItem> {
        self.0.apps().into_iter().map(Into::into).collect()
    }
    fn options(&self) -> nova_types::LlmOptions {
        self.0.options().into()
    }
    fn model_id(&self) -> String {
        self.0.model_id()
    }
    fn known_context(
        &self,
        input: String,
        history: Vec<nova_types::ChatTurn>,
        max_facts_chars: i32,
    ) -> nova_types::KnownContext {
        self.0
            .known_context(
                input,
                history.into_iter().map(Into::into).collect(),
                max_facts_chars,
            )
            .into()
    }
    fn run_step(
        &self,
        turn_id: i64,
        call: nova_types::ToolCall,
        require_confirm: bool,
    ) -> nova_types::ToolResult {
        self.0
            .run_step(turn_id, call.into(), require_confirm)
            .into()
    }
    fn run_screen_task(
        &self,
        turn_id: i64,
        app: String,
        goal: String,
    ) -> Option<nova_types::ToolResult> {
        self.0.run_screen_task(turn_id, app, goal).map(Into::into)
    }
    fn after_turn(&self, input: String, history: Vec<nova_types::ChatTurn>, max_turns: i32) {
        self.0.after_turn(
            input,
            history.into_iter().map(Into::into).collect(),
            max_turns,
        );
    }
    fn trace(&self, msg: String) {
        self.0.trace(msg);
    }
}

struct ListenerAdapter(Arc<dyn TurnListener>);

impl nova_ports::TurnListener for ListenerAdapter {
    fn on_event(&self, event: nova_types::TurnEvent) {
        self.0.on_event(event.into());
    }
}

#[derive(uniffi::Object)]
pub struct CancelToken {
    inner: Arc<AtomicBool>,
}

#[uniffi::export]
impl CancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Arc::new(AtomicBool::new(false)),
        })
    }

    pub fn cancel(&self) {
        self.inner.store(true, Ordering::Release);
    }
}

#[derive(uniffi::Object)]
pub struct ModelSlot {
    inner: Arc<nova_brain::llm::ModelSlot>,
}

#[uniffi::export]
impl ModelSlot {
    #[uniffi::constructor]
    pub fn new(host: Arc<dyn SlotHost>, foreground: bool, background_unload_ms: u64) -> Arc<Self> {
        let inner = nova_brain::llm::ModelSlot::new(
            compose::build_runtime(),
            Arc::new(SlotHostAdapter(host)),
            foreground,
            background_unload_ms,
        );
        Arc::new(Self { inner })
    }

    pub fn state(&self) -> SlotState {
        self.inner.state().into()
    }

    pub fn is_ready(&self) -> bool {
        self.inner.is_ready()
    }

    pub fn request_reload(&self) {
        self.inner.request_reload();
    }

    pub fn on_foreground(&self) {
        self.inner.on_foreground();
    }

    pub fn on_background(&self) {
        self.inner.on_background();
    }

    pub fn set_bubble_on(&self, on: bool) {
        self.inner.set_bubble_on(on);
    }

    pub fn available(&self) -> bool {
        self.inner.available()
    }

    pub fn await_switch(&self) {
        self.inner.await_switch();
    }

    /// The user's model settings (context length, CPU or GPU) for the next load. Call it before
    /// `warm_up` and `generate`: without it the slot loads with the defaults (GPU, 8192).
    pub fn set_load_options(&self, opts: LlmOptions) {
        self.inner
            .set_load_options(nova_brain::llm::load_options(&opts.into()));
    }

    pub fn warm_up(&self) -> Result<(), FfiLlmError> {
        self.inner.warm_up().map_err(Into::into)
    }

    pub fn generate(
        &self,
        req: LlmRequest,
        sink: Arc<dyn TokenSink>,
        cancel: Arc<CancelToken>,
    ) -> Result<(), FfiLlmError> {
        self.inner
            .generate(
                req.into(),
                Arc::new(FfiSinkAdapter(sink)),
                Some(Arc::clone(&cancel.inner)),
            )
            .map_err(Into::into)
    }

    pub fn cancel_token(&self, cancel: Arc<CancelToken>) {
        self.inner.cancel_by_token(&cancel.inner);
    }

    pub fn evict_begin(&self, reason: EvictReason) {
        self.inner.evict_begin(reason.into());
    }

    pub fn evict_end(&self, reason: EvictReason) {
        self.inner.evict_end(reason.into());
    }

    pub fn on_unload_timer(&self, token: u64) {
        self.inner.on_unload_timer(token);
    }
}

#[derive(uniffi::Object)]
pub struct TurnHandle {
    cancel: Arc<AtomicBool>,
    slot: Arc<ModelSlot>,
}

#[uniffi::export]
impl TurnHandle {
    #[uniffi::constructor]
    pub fn new(slot: Arc<ModelSlot>) -> Arc<Self> {
        Arc::new(Self {
            cancel: Arc::new(AtomicBool::new(false)),
            slot,
        })
    }

    pub fn cancel(&self) {
        self.cancel.store(true, Ordering::Release);
        self.slot.inner.cancel_by_token(&self.cancel);
    }
}

#[derive(Default)]
struct EmbedderState {
    generation: u64,
    loading: bool,
    retriever: Option<nova_brain::retrieval::Retriever>,
    pending_traces: Vec<String>,
}

struct EmbedderSlot {
    state: Mutex<EmbedderState>,
    done: std::sync::Condvar,
}

impl EmbedderSlot {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(EmbedderState::default()),
            done: std::sync::Condvar::new(),
        })
    }
}

#[derive(uniffi::Object)]
pub struct TurnBrain {
    inner: nova_brain::turn::TurnBrain,
    embedder: Arc<EmbedderSlot>,
}

#[uniffi::export]
impl TurnBrain {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: nova_brain::turn::TurnBrain::new(),
            embedder: EmbedderSlot::new(),
        })
    }

    /// Loads or unloads the embedding model off the turn thread. Turns before loading finishes
    /// keep using the trained router and keyword `search_tools`. Passing `None` unloads it.
    pub fn set_embedder_model(
        &self,
        path: Option<String>,
        cache_path: Option<String>,
        specs: Vec<ToolSpec>,
        skills: Vec<Skill>,
    ) {
        let mut st = self
            .embedder
            .state
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        st.generation += 1;
        let gen = st.generation;
        st.retriever = None;

        let Some(model_path) = path.filter(|s| !s.trim().is_empty()) else {
            st.loading = false;
            st.pending_traces.push("embedder unloaded".to_string());
            self.embedder.done.notify_all();
            return;
        };

        st.loading = true;
        drop(st);

        let slot = Arc::clone(&self.embedder);
        let host_specs: Vec<nova_types::ToolSpec> = specs.into_iter().map(Into::into).collect();
        let brain_skills: Vec<nova_types::Skill> = skills.into_iter().map(Into::into).collect();
        std::thread::spawn(move || {
            let t_load = std::time::Instant::now();
            let loaded = compose::build_embedder(&model_path);
            let load_ms = t_load.elapsed().as_secs_f64() * 1000.0;
            let embedder = match loaded {
                Ok(e) => e,
                Err(err) => {
                    let mut st = slot.state.lock().unwrap_or_else(|e| e.into_inner());
                    if st.generation == gen {
                        st.loading = false;
                        st.pending_traces.push(format!(
                            "embedder load_failed path={model_path} load_ms={load_ms:.1} err={err:?}"
                        ));
                        slot.done.notify_all();
                    }
                    return;
                }
            };

            let mut cache_err = None;
            let cache = cache_path.and_then(|cp| match nova_store::EmbedCacheStore::open(cp) {
                Ok(store) => Some(store),
                Err(e) => {
                    cache_err = Some(e.to_string());
                    None
                }
            });
            let model_specs = nova_brain::merged_tools::model_specs(&host_specs);
            let t_cat = std::time::Instant::now();
            let built = nova_brain::retrieval::CatalogIndex::build_with_cache(
                embedder.as_ref(),
                &model_specs,
                &brain_skills,
                true,
                |model_id, texts| match &cache {
                    Some(store) => store
                        .get_many(model_id, texts)
                        .unwrap_or_else(|_| vec![None; texts.len()]),
                    None => vec![None; texts.len()],
                },
                |model_id, items| {
                    if let Some(store) = &cache {
                        let _ = store.put_many(model_id, items);
                    }
                },
            );
            let cat_ms = t_cat.elapsed().as_secs_f64() * 1000.0;

            let mut st = slot.state.lock().unwrap_or_else(|e| e.into_inner());
            if st.generation != gen {
                return;
            }
            st.loading = false;
            match built {
                Ok((index, hits, embedded)) => {
                    let mut trace = format!(
                        "embedder loaded model={} load_ms={load_ms:.1} catalog_embed_ms={cat_ms:.1} cache_hits={hits} embedded={embedded} entries={}",
                        embedder.model_id(),
                        index.entries().len()
                    );
                    if let Some(err) = cache_err {
                        trace.push_str(&format!(" cache_err={err}"));
                    }
                    st.retriever = Some(nova_brain::retrieval::Retriever {
                        embedder,
                        index: Arc::new(index),
                        config: nova_brain::retrieval::RetrievalConfig::default(),
                    });
                    st.pending_traces.push(trace);
                }
                Err(err) => {
                    st.pending_traces.push(format!(
                        "embedder catalog_failed model={} load_ms={load_ms:.1} catalog_embed_ms={cat_ms:.1} err={err:?}",
                        embedder.model_id()
                    ));
                }
            }
            slot.done.notify_all();
        });
    }

    pub fn should_skip_summary(&self, turn: ChatTurn) -> bool {
        let turn: nova_types::ChatTurn = turn.into();
        self.inner.should_skip_summary(&turn)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn run_turn(
        &self,
        turn_id: i64,
        input: String,
        history: Vec<ChatTurn>,
        config: TurnConfig,
        host: Arc<dyn PhoneHost>,
        slot: Arc<ModelSlot>,
        hosted: Option<net::FfiHostedConfig>,
        source: TurnSource,
        listener: Arc<dyn TurnListener>,
        handle: Arc<TurnHandle>,
        traces: Option<Arc<TracesStore>>,
    ) {
        use nova_ports::PhoneHost as _;

        let host_adapter = HostAdapter(host);
        let (retriever, pending_traces) = {
            let mut st = self
                .embedder
                .state
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            (st.retriever.clone(), std::mem::take(&mut st.pending_traces))
        };
        for msg in pending_traces {
            host_adapter.trace(msg);
        }
        let listener_adapter: Arc<dyn nova_ports::TurnListener> =
            Arc::new(ListenerAdapter(listener));
        let mut brain_config: nova_brain::turn::TurnConfig = config.into();
        brain_config.source = source.into();
        brain_config.retriever = retriever;
        let hosted_cfg = hosted.filter(|_| nova_policy::may_use_hosted(source.into()));
        let history_turns: Vec<nova_types::ChatTurn> =
            history.into_iter().map(Into::into).collect();

        let Some(store) = traces else {
            if let Some(cfg) = hosted_cfg {
                let llm = HostedLlmEngine::new(cfg.into(), Arc::clone(&handle.cancel));
                self.inner.run_turn(
                    turn_id,
                    input,
                    history_turns,
                    brain_config,
                    &host_adapter,
                    &llm,
                    listener_adapter,
                    Arc::clone(&handle.cancel),
                );
            } else {
                let load_opts = nova_brain::llm::load_options(&host_adapter.options());
                let llm = nova_brain::llm::SlotLlmEngine::new(
                    Arc::clone(&slot.inner),
                    Arc::clone(&handle.cancel),
                )
                .with_load_options(load_opts);
                self.inner.run_turn(
                    turn_id,
                    input,
                    history_turns,
                    brain_config,
                    &host_adapter,
                    &llm,
                    listener_adapter,
                    Arc::clone(&handle.cancel),
                );
            }
            return;
        };

        let model_name = match &hosted_cfg {
            Some(cfg) => cfg.model.clone(),
            None => host_adapter.model_id(),
        };
        let src_name = trace::source_name(source);
        let live = store.live_port.map(live::Live::new);
        let rec = Arc::new(trace::Recorder::start(
            turn_id,
            src_name,
            &model_name,
            &input,
            store.text_cap,
            live,
        ));
        let tracing_host = trace::TracingHost {
            inner: &host_adapter,
            rec: &rec,
        };
        let tracing_listener: Arc<dyn nova_ports::TurnListener> =
            Arc::new(trace::TracingListener {
                inner: listener_adapter,
                rec: Arc::clone(&rec),
            });
        if let Some(cfg) = hosted_cfg {
            let llm = HostedLlmEngine::new(cfg.into(), Arc::clone(&handle.cancel));
            let tracing_llm = trace::TracingLlm {
                inner: &llm,
                rec: Arc::clone(&rec),
            };
            self.inner.run_turn(
                turn_id,
                input.clone(),
                history_turns,
                brain_config,
                &tracing_host,
                &tracing_llm,
                tracing_listener,
                Arc::clone(&handle.cancel),
            );
        } else {
            let load_opts = nova_brain::llm::load_options(&host_adapter.options());
            let llm = nova_brain::llm::SlotLlmEngine::new(
                Arc::clone(&slot.inner),
                Arc::clone(&handle.cancel),
            )
            .with_load_options(load_opts);
            let tracing_llm = trace::TracingLlm {
                inner: &llm,
                rec: Arc::clone(&rec),
            };
            self.inner.run_turn(
                turn_id,
                input.clone(),
                history_turns,
                brain_config,
                &tracing_host,
                &tracing_llm,
                tracing_listener,
                Arc::clone(&handle.cancel),
            );
        }
        let cancelled = handle.cancel.load(Ordering::Acquire);
        let (record, spans) = rec.finish(turn_id, src_name, &model_name, &input, cancelled);
        let trace_id = trace::save_with(&record, &spans, turn_id, &host_adapter, |t, s| {
            store.inner.insert(t, s)
        });
        rec.emit_turn_end(&record, trace_id);
    }
}

#[cfg(test)]
impl TurnBrain {
    pub(crate) fn clear_state(&self) {
        self.inner.clear_state();
    }

    pub(crate) fn wait_for_embedder(&self) -> Vec<String> {
        let mut st = self
            .embedder
            .state
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        while st.loading {
            st = self
                .embedder
                .done
                .wait(st)
                .unwrap_or_else(|e| e.into_inner());
        }
        st.pending_traces.clone()
    }
}

struct HostedLlmEngine {
    cfg: runtime_hosted::hosted_llm::HostedConfig,
    state: Mutex<runtime_hosted::hosted_llm::HostedTurnState>,
    cancel: Arc<AtomicBool>,
}

impl HostedLlmEngine {
    fn new(cfg: runtime_hosted::hosted_llm::HostedConfig, cancel: Arc<AtomicBool>) -> Self {
        Self {
            cfg,
            state: Mutex::new(runtime_hosted::hosted_llm::HostedTurnState::default()),
            cancel,
        }
    }
}

impl nova_ports::LlmEngine for HostedLlmEngine {
    fn await_switch(&self) {}

    fn is_available(&self) -> bool {
        true
    }

    fn is_ready(&self) -> bool {
        true
    }

    fn request_reload(&self) {}

    fn generate(
        &self,
        mut req: nova_types::LlmRequest,
        sink: Arc<dyn nova_ports::TokenSink>,
    ) -> Result<(), nova_types::LlmError> {
        req.system = req.system.map(|s| {
            s.replace(
                nova_brain::prompts::PHONE_LINE,
                nova_brain::prompts::HOSTED_LINE,
            )
        });
        let mut state = match self.state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        runtime_hosted::hosted_llm::stream_chat(
            &self.cfg,
            &req,
            &mut state,
            &|text| sink.on_chunk(text),
            &|call| sink.on_chunk(nova_brain::tool_wire::format_call(&call)),
            &self.cancel,
        )
    }

    fn cancel(&self) {
        self.cancel.store(true, Ordering::Release);
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiStoreError {
    Sqlite { detail: String },
    UnsupportedVersion { expected: i32, actual: i32 },
    SchemaMismatch { expected: String, actual: String },
}

impl std::fmt::Display for FfiStoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Sqlite { detail } => write!(f, "sqlite error: {detail}"),
            Self::UnsupportedVersion { expected, actual } => {
                write!(
                    f,
                    "unsupported database user_version {actual}, expected {expected}"
                )
            }
            Self::SchemaMismatch { expected, actual } => {
                write!(
                    f,
                    "database schema mismatch: expected {expected}, got {actual}"
                )
            }
        }
    }
}

impl From<nova_store::StoreError> for FfiStoreError {
    fn from(v: nova_store::StoreError) -> Self {
        match v {
            nova_store::StoreError::Sqlite(detail) => Self::Sqlite { detail },
            nova_store::StoreError::UnsupportedVersion { expected, actual } => {
                Self::UnsupportedVersion { expected, actual }
            }
            nova_store::StoreError::SchemaMismatch { expected, actual } => {
                Self::SchemaMismatch { expected, actual }
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NoteRecord {
    pub id: i64,
    pub text: String,
    pub created_at: i64,
}

impl From<nova_store::NoteRecord> for NoteRecord {
    fn from(v: nova_store::NoteRecord) -> Self {
        Self {
            id: v.id,
            text: v.text,
            created_at: v.created_at,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MemoryRecord {
    pub key: String,
    pub text: String,
    pub updated_at: i64,
}

impl From<nova_store::MemoryRecord> for MemoryRecord {
    fn from(v: nova_store::MemoryRecord) -> Self {
        Self {
            key: v.key,
            text: v.text,
            updated_at: v.updated_at,
        }
    }
}

#[derive(uniffi::Object)]
pub struct NotesStore {
    inner: nova_store::NotesStore,
}

#[uniffi::export]
impl NotesStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::NotesStore::open(path)?,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::NotesStore::open_in_memory()?,
        }))
    }

    pub fn insert(&self, text: String, created_at: i64) -> Result<i64, FfiStoreError> {
        self.inner.insert(&text, created_at).map_err(Into::into)
    }

    pub fn all(&self) -> Result<Vec<NoteRecord>, FfiStoreError> {
        Ok(self.inner.all()?.into_iter().map(Into::into).collect())
    }

    pub fn delete(&self, id: i64) -> Result<u64, FfiStoreError> {
        self.inner.delete(id).map_err(Into::into)
    }
}

/// An Undo button: its words and the call that undoes the action.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct UndoAction {
    pub label: String,
    pub call: ToolCall,
}

/// One ✓✓ "always allow" entry.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AllowEntry {
    pub key: String,
    pub tool: String,
    pub target: String,
    pub label: String,
}

impl From<nova_policy::AllowEntry> for AllowEntry {
    fn from(v: nova_policy::AllowEntry) -> Self {
        Self {
            key: v.key,
            tool: v.tool,
            target: v.target,
            label: v.label,
        }
    }
}

impl From<nova_store::AllowRecord> for AllowEntry {
    fn from(v: nova_store::AllowRecord) -> Self {
        Self {
            key: v.key,
            tool: v.tool,
            target: v.target,
            label: v.label,
        }
    }
}

/// The saved ✓✓ list. What may be saved is decided by `nova_policy::allow_entry`.
#[derive(uniffi::Object)]
pub struct AllowListStore {
    inner: nova_store::AllowListStore,
}

#[uniffi::export]
impl AllowListStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::AllowListStore::open(path)?,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::AllowListStore::open_in_memory()?,
        }))
    }

    /// All saved entries, newest first.
    pub fn allow_list_list(&self) -> Result<Vec<AllowEntry>, FfiStoreError> {
        Ok(self.inner.all()?.into_iter().map(Into::into).collect())
    }

    /// Just the keys, for `TurnConfig.allow_list`.
    pub fn allow_list_keys(&self) -> Result<Vec<String>, FfiStoreError> {
        self.inner.keys().map_err(Into::into)
    }

    /// Saves ✓✓ for the pending confirm card's tool call (the call `PhoneHost.run_step` got).
    /// Returns the saved entry, or `None` (nothing saved) when the call can't be always-allowed.
    pub fn allow_list_add(
        &self,
        call: ToolCall,
        created_at: i64,
    ) -> Result<Option<AllowEntry>, FfiStoreError> {
        let Some(entry) = nova_policy::allow_entry(&call.into()) else {
            return Ok(None);
        };
        self.inner.add(&nova_store::AllowRecord {
            key: entry.key.clone(),
            tool: entry.tool.clone(),
            target: entry.target.clone(),
            label: entry.label.clone(),
            created_at,
        })?;
        Ok(Some(entry.into()))
    }

    /// Removes a saved entry by key; returns how many rows went (0 or 1).
    pub fn allow_list_remove(&self, key: String) -> Result<u64, FfiStoreError> {
        self.inner.remove(&key).map_err(Into::into)
    }
}

#[derive(uniffi::Object)]
pub struct MemoryStore {
    inner: nova_store::MemoryStore,
}

#[uniffi::export]
impl MemoryStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::MemoryStore::open(path)?,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::MemoryStore::open_in_memory()?,
        }))
    }

    pub fn save(&self, key: String, text: String, updated_at: i64) -> Result<(), FfiStoreError> {
        self.inner.save(&key, &text, updated_at).map_err(Into::into)
    }

    pub fn all(&self) -> Result<Vec<MemoryRecord>, FfiStoreError> {
        Ok(self.inner.all()?.into_iter().map(Into::into).collect())
    }

    pub fn delete(&self, key: String) -> Result<u64, FfiStoreError> {
        self.inner.delete(&key).map_err(Into::into)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TaskRecord {
    pub id: i64,
    pub request: String,
    pub time: String,
    pub days: String,
    pub enabled: bool,
    pub trigger: String,
    pub contact: String,
    pub app: String,
    pub window_from: String,
    pub window_to: String,
    pub action: String,
    pub text: String,
    pub note: String,
    pub deliver: String,
    pub mode: String,
    pub last_run_ms: i64,
    pub last_result: String,
    /// The rule's own name; empty when the user gave none.
    pub name: String,
}

macro_rules! task_record_conv {
    ($from:ty => $to:ty) => {
        impl From<$from> for $to {
            fn from(v: $from) -> Self {
                Self {
                    id: v.id,
                    request: v.request,
                    time: v.time,
                    days: v.days,
                    enabled: v.enabled,
                    trigger: v.trigger,
                    contact: v.contact,
                    app: v.app,
                    window_from: v.window_from,
                    window_to: v.window_to,
                    action: v.action,
                    text: v.text,
                    note: v.note,
                    deliver: v.deliver,
                    mode: v.mode,
                    last_run_ms: v.last_run_ms,
                    last_result: v.last_result,
                    name: v.name,
                }
            }
        }
    };
}
task_record_conv!(nova_store::TaskRecord => TaskRecord);
task_record_conv!(TaskRecord => nova_store::TaskRecord);

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RunRecord {
    pub id: i64,
    pub task_id: i64,
    pub at_ms: i64,
    pub result: String,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuleCheck {
    pub record: Option<TaskRecord>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuleMatchResult {
    pub record: Option<TaskRecord>,
    pub error: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuleChangeResult {
    pub record: Option<TaskRecord>,
    pub description: Option<String>,
    pub error: Option<String>,
}

fn draft_to_record(d: nova_brain::rules::RuleDraft) -> TaskRecord {
    TaskRecord {
        id: 0,
        enabled: true,
        request: d.request,
        time: d.time,
        days: d.days,
        trigger: d.trigger,
        contact: d.contact,
        app: d.app,
        window_from: d.window_from,
        window_to: d.window_to,
        action: d.action,
        text: d.text,
        note: d.note,
        deliver: d.deliver,
        mode: d.mode,
        last_run_ms: 0,
        last_result: String::new(),
        name: String::new(),
    }
}

fn record_to_draft(r: &TaskRecord) -> nova_brain::rules::RuleDraft {
    nova_brain::rules::RuleDraft {
        request: r.request.clone(),
        time: r.time.clone(),
        days: r.days.clone(),
        trigger: r.trigger.clone(),
        contact: r.contact.clone(),
        app: r.app.clone(),
        window_from: r.window_from.clone(),
        window_to: r.window_to.clone(),
        action: r.action.clone(),
        text: r.text.clone(),
        note: r.note.clone(),
        deliver: r.deliver.clone(),
        mode: r.mode.clone(),
    }
}

#[derive(uniffi::Object)]
pub struct TasksStore {
    inner: nova_store::TasksStore,
}

#[uniffi::export]
impl TasksStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::TasksStore::open(path)?,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::TasksStore::open_in_memory()?,
        }))
    }

    pub fn insert(&self, record: TaskRecord) -> Result<i64, FfiStoreError> {
        self.inner.insert(&record.into()).map_err(Into::into)
    }

    pub fn update(&self, record: TaskRecord) -> Result<(), FfiStoreError> {
        self.inner.update(&record.into()).map_err(Into::into)
    }

    pub fn record_run(
        &self,
        id: i64,
        at_ms: i64,
        result: String,
        text: String,
    ) -> Result<(), FfiStoreError> {
        self.inner
            .record_run(id, at_ms, &result, &text)
            .map_err(Into::into)
    }

    /// The rule's past runs, oldest first (the last 30).
    pub fn runs(&self, task_id: i64) -> Result<Vec<RunRecord>, FfiStoreError> {
        Ok(self
            .inner
            .runs(task_id)?
            .into_iter()
            .map(|r| RunRecord {
                id: r.id,
                task_id: r.task_id,
                at_ms: r.at_ms,
                result: r.result,
                text: r.text,
            })
            .collect())
    }

    pub fn all(&self) -> Result<Vec<TaskRecord>, FfiStoreError> {
        Ok(self.inner.all()?.into_iter().map(Into::into).collect())
    }

    pub fn get(&self, id: i64) -> Result<Option<TaskRecord>, FfiStoreError> {
        Ok(self.inner.get(id)?.map(Into::into))
    }

    pub fn delete(&self, id: i64) -> Result<u64, FfiStoreError> {
        self.inner.delete(id).map_err(Into::into)
    }

    pub fn set_enabled(&self, id: i64, enabled: bool) -> Result<(), FfiStoreError> {
        self.inner.set_enabled(id, enabled).map_err(Into::into)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChatRecord {
    pub id: String,
    pub title: String,
    pub updated_at: i64,
    pub brain: String,
}

/// A chat that matches a search, with its newest matching message.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChatHit {
    pub chat: ChatRecord,
    pub snippet: Option<String>,
}

impl From<nova_store::ChatHit> for ChatHit {
    fn from(v: nova_store::ChatHit) -> Self {
        Self {
            chat: v.chat.into(),
            snippet: v.snippet,
        }
    }
}

impl From<nova_store::ChatRecord> for ChatRecord {
    fn from(v: nova_store::ChatRecord) -> Self {
        Self {
            id: v.id,
            title: v.title,
            updated_at: v.updated_at,
            brain: v.brain,
        }
    }
}

impl From<&ChatRecord> for nova_store::ChatRecord {
    fn from(v: &ChatRecord) -> Self {
        Self {
            id: v.id.clone(),
            title: v.title.clone(),
            updated_at: v.updated_at,
            brain: v.brain.clone(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MessageRecord {
    pub chat_id: String,
    pub position: i32,
    pub from_user: bool,
    pub text: String,
    pub attachment: Option<String>,
    pub from_file: bool,
    pub tainted: bool,
    pub thinking: Option<String>,
    pub stats: Option<ReplyStats>,
}

impl From<nova_store::MessageRecord> for MessageRecord {
    fn from(v: nova_store::MessageRecord) -> Self {
        Self {
            chat_id: v.chat_id,
            position: v.position,
            from_user: v.from_user,
            text: v.text,
            attachment: v.attachment,
            from_file: v.from_file,
            tainted: v.tainted,
            thinking: v.thinking,
            stats: v.stats.map(Into::into),
        }
    }
}

impl From<&MessageRecord> for nova_store::MessageRecord {
    fn from(v: &MessageRecord) -> Self {
        Self {
            chat_id: v.chat_id.clone(),
            position: v.position,
            from_user: v.from_user,
            text: v.text.clone(),
            attachment: v.attachment.clone(),
            from_file: v.from_file,
            tainted: v.tainted,
            thinking: v.thinking.clone(),
            stats: v.stats.map(Into::into),
        }
    }
}

#[derive(uniffi::Object)]
pub struct ChatsStore {
    inner: nova_store::ChatsStore,
}

#[uniffi::export]
impl ChatsStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::ChatsStore::open(path)?,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory() -> Result<Arc<Self>, FfiStoreError> {
        Ok(Arc::new(Self {
            inner: nova_store::ChatsStore::open_in_memory()?,
        }))
    }

    pub fn all_chats(&self) -> Result<Vec<ChatRecord>, FfiStoreError> {
        Ok(self
            .inner
            .all_chats()?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    pub fn messages(&self, chat_id: String) -> Result<Vec<MessageRecord>, FfiStoreError> {
        Ok(self
            .inner
            .messages(&chat_id)?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    pub fn save_chat(
        &self,
        chat: ChatRecord,
        messages: Vec<MessageRecord>,
    ) -> Result<(), FfiStoreError> {
        let chat_rec: nova_store::ChatRecord = (&chat).into();
        let msg_recs: Vec<nova_store::MessageRecord> = messages.iter().map(Into::into).collect();
        self.inner
            .save_chat(&chat_rec, &msg_recs)
            .map_err(Into::into)
    }

    pub fn delete_chat(&self, id: String) -> Result<u64, FfiStoreError> {
        self.inner.delete_chat(&id).map_err(Into::into)
    }

    pub fn set_chat_brain(&self, id: String, brain: String) -> Result<(), FfiStoreError> {
        self.inner.set_chat_brain(&id, &brain).map_err(Into::into)
    }

    pub fn reset_hosted_chats(&self) -> Result<(), FfiStoreError> {
        self.inner.reset_hosted_chats().map_err(Into::into)
    }

    pub fn search(&self, q: String) -> Result<Vec<ChatRecord>, FfiStoreError> {
        Ok(self.inner.search(&q)?.into_iter().map(Into::into).collect())
    }

    pub fn search_hits(&self, q: String) -> Result<Vec<ChatHit>, FfiStoreError> {
        Ok(self
            .inner
            .search_hits(&q)?
            .into_iter()
            .map(Into::into)
            .collect())
    }

    /// Renames the chat for good (later saves keep the title). False if there is no such chat.
    pub fn rename_chat(&self, id: String, title: String) -> Result<bool, FfiStoreError> {
        self.inner.rename_chat(&id, &title).map_err(Into::into)
    }
}

#[derive(uniffi::Object)]
pub struct TracesStore {
    inner: nova_store::TracesStore,
    text_cap: usize,
    live_port: Option<u16>,
}

#[uniffi::export]
impl TracesStore {
    #[uniffi::constructor]
    pub fn open(
        path: String,
        text_cap: u32,
        live_port: Option<u16>,
    ) -> Result<Arc<Self>, FfiStoreError> {
        let cap = text_cap as usize;
        Ok(Arc::new(Self {
            inner: nova_store::TracesStore::open(path, cap)?,
            text_cap: cap,
            live_port,
        }))
    }

    #[uniffi::constructor]
    pub fn open_in_memory(
        text_cap: u32,
        live_port: Option<u16>,
    ) -> Result<Arc<Self>, FfiStoreError> {
        let cap = text_cap as usize;
        Ok(Arc::new(Self {
            inner: nova_store::TracesStore::open_in_memory(cap)?,
            text_cap: cap,
            live_port,
        }))
    }

    /// The newest [limit] recorded turns, newest first, each with the steps it took (for the Activity list).
    pub fn recent_turns(&self, limit: u32) -> Result<Vec<TurnSummary>, FfiStoreError> {
        let traces = self.inner.list(i64::from(limit))?;
        let mut out = Vec::with_capacity(traces.len());
        for t in traces {
            let spans = self.inner.spans(t.id)?;
            out.push(TurnSummary {
                turn_id: t.turn_id,
                source: t.source,
                input: t.input,
                status: t.status,
                started_at_ms: t.started_at_ms,
                duration_ms: t.duration_ms,
                steps: turn_steps(&spans),
            });
        }
        Ok(out)
    }
}

/// One recorded turn as the Activity list shows it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TurnSummary {
    pub turn_id: i64,
    /// "brain", "local", "voice", "bubble" or "task".
    pub source: String,
    pub input: String,
    /// "ok", "failed" or "cancelled".
    pub status: String,
    pub started_at_ms: i64,
    pub duration_ms: i64,
    pub steps: Vec<String>,
}

/// What a turn did, in order: each tool's (or screen task's) own words; read-only lookups like `search_tools` and
/// tools that gave no words are left out.
fn turn_steps(spans: &[nova_store::SpanRecord]) -> Vec<String> {
    spans
        .iter()
        .filter(|s| (s.kind == "tool" || s.kind == "screen") && s.name != "search_tools")
        .filter_map(|s| {
            let step = s.step.as_deref()?.trim();
            if step.is_empty() {
                return None;
            }
            Some(if s.is_error {
                format!("{step} (failed)")
            } else {
                step.to_string()
            })
        })
        .collect()
}

pub mod compose;
#[cfg(test)]
mod conversation_eval;
#[cfg(all(test, feature = "runtime-llamacpp"))]
mod embed_eval;
#[cfg(test)]
mod heldout_eval;
mod live;
#[cfg(all(test, feature = "runtime-llamacpp"))]
mod lora_data;
#[cfg(test)]
mod multistep_eval;
mod net;
#[cfg(test)]
mod tool_eval;
mod trace;
pub use net::*;

#[cfg(test)]
mod allow_list_tests {
    use super::*;

    fn call(tool: &str, args: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: args
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect(),
        }
    }

    #[test]
    fn add_saves_only_savable_calls_and_remove_by_key() {
        let store = AllowListStore::open_in_memory().unwrap();
        let saved = store
            .allow_list_add(call("message", &[("who", "Mom"), ("text", "hi")]), 1)
            .unwrap()
            .expect("message is savable");
        assert_eq!(saved.label, "Message to Mom");
        assert_eq!(
            store
                .allow_list_add(call("delete_note", &[("id", "1")]), 2)
                .unwrap(),
            None
        );
        assert_eq!(store.allow_list_list().unwrap(), vec![saved.clone()]);
        let core = Core::new();
        let ctx = TurnContext {
            tainted: false,
            holds_attachment: false,
            source: TurnSource::Brain,
            front_app: None,
            target_app: None,
        };
        let keys = store.allow_list_keys().unwrap();
        let mom = call("message", &[("who", "mom"), ("text", "bye")]);
        assert_eq!(
            core.decide_call(mom.clone(), ctx.clone(), keys.clone()),
            Decision::Run
        );
        assert_eq!(
            core.decide_call(
                mom,
                TurnContext {
                    tainted: true,
                    ..ctx
                },
                keys
            ),
            Decision::AskFirst
        );
        assert_eq!(store.allow_list_remove(saved.key).unwrap(), 1);
        assert!(store.allow_list_list().unwrap().is_empty());
    }
}

#[cfg(test)]
mod turn_summary_tests {
    use super::*;

    fn span(
        seq: i64,
        kind: &str,
        name: &str,
        step: Option<&str>,
        is_error: bool,
    ) -> nova_store::SpanRecord {
        nova_store::SpanRecord {
            seq,
            kind: kind.to_string(),
            name: name.to_string(),
            offset_ms: 0,
            duration_ms: 0,
            input: String::new(),
            output: String::new(),
            is_error,
            step: step.map(str::to_string),
        }
    }

    #[test]
    fn recent_turns_list_tool_steps_newest_first() {
        let store = TracesStore::open_in_memory(1000, None).expect("open");
        let trace = |turn_id: i64, at: i64, source: &str| nova_store::TraceRecord {
            id: 0,
            turn_id,
            source: source.to_string(),
            model: "m".to_string(),
            input: format!("in {turn_id}"),
            output: String::new(),
            status: "ok".to_string(),
            error: None,
            tainted: false,
            started_at_ms: at,
            duration_ms: 5,
        };
        store
            .inner
            .insert(
                &trace(1, 100, "brain"),
                &[
                    span(0, "llm", "gen", None, false),
                    span(1, "tool", "search_tools", Some("Looked up tools"), false),
                    span(2, "tool", "flashlight", Some("Torch on"), false),
                    span(3, "tool", "alarm", Some("Alarm 7:00"), true),
                    span(4, "screen", "Maps", Some("In Maps: find cafes"), false),
                    span(5, "tool", "get_time", None, false),
                ],
            )
            .expect("insert");
        store
            .inner
            .insert(&trace(2, 200, "bubble"), &[])
            .expect("insert");
        let turns = store.recent_turns(10).expect("recent");
        assert_eq!(turns.len(), 2);
        assert_eq!(turns[0].turn_id, 2);
        assert_eq!(turns[0].source, "bubble");
        assert!(turns[0].steps.is_empty());
        assert_eq!(
            turns[1].steps,
            vec!["Torch on", "Alarm 7:00 (failed)", "In Maps: find cafes"]
        );
    }
}
