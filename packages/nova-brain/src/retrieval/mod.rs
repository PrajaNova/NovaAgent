use nova_ports::Embedder;
use nova_types::{LlmError, Skill, ToolSpec};

use crate::{merged_tools, search_tools};

/// Kind of entry in the retrieval catalog.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EntryKind {
    Skill,
    ToolGroup,
    Tool,
    None,
}

impl EntryKind {
    pub fn is_skill(self) -> bool {
        self == Self::Skill
    }

    pub fn is_none(self) -> bool {
        self == Self::None
    }
}

/// Stable ID for the chit-chat anchor entry.
pub const NONE_ENTRY_ID: &str = "__none__";

/// One searchable tool, merged tool group, skill, or chit-chat anchor in the retrieval catalog.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CatalogEntry {
    pub id: String,
    pub kind: EntryKind,
    pub text: String,
    pub examples: Vec<String>,
    pub tools: Vec<String>,
}

/// Scoring weights and selection cutoffs for hybrid embedding + BM25 retrieval.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RetrievalConfig {
    pub t_hi: f32,
    pub r: f32,
    pub d: f32,
    pub t_lo: f32,
    pub w_emb: f32,
    pub w_bm25: f32,
    pub m_none: f32,
}

impl Default for RetrievalConfig {
    fn default() -> Self {
        Self {
            t_hi: 0.6,
            r: 1.3,
            d: 0.1,
            t_lo: 0.35,
            w_emb: 0.7,
            w_bm25: 0.3,
            m_none: 0.02,
        }
    }
}

/// A catalog entry scored for one query.
#[derive(Debug, Clone, PartialEq)]
pub struct ScoredEntry<'a> {
    pub entry: &'a CatalogEntry,
    pub score: f32,
    pub cosine: f32,
    pub bm25: f32,
}

/// Pre-embedded catalog built once from model-facing tool specs and parsed skills.
pub struct CatalogIndex {
    entries: Vec<CatalogEntry>,
    specs: Vec<ToolSpec>,
    skills: Vec<Skill>,
    /// Flat embedding storage; `ranges[i]` indexes the vectors for `entries[i]`
    /// (first is `text`, followed by each entry in `examples`).
    vectors: Vec<Vec<f32>>,
    ranges: Vec<(usize, usize)>,
}

/// Short chit-chat requests anchored to `EntryKind::None` (greetings, thanks, general knowledge,
/// writing help, opinions).
const NONE_EXAMPLES: &[&str] = &[
    // Greetings & small talk
    "hey there buddy",
    "good afternoon how are things",
    "nice to chat with you",
    "thanks a ton for the help",
    "appreciate you helping out",
    "cheers talk to you later",
    "sorry my bad never mind",
    "that sounds pretty cool",
    // General knowledge
    "why does bread rise when baking",
    "how do rainbows actually form",
    "what makes thunder happen after lightning",
    "explain how magnets work simply",
    "who discovered penicillin by accident",
    "difference between crocodiles and alligators",
    "how many bones are in a human foot",
    "why do cats purr when happy",
    // Writing help
    "help me rewrite this sentence more politely",
    "proofread my short bio paragraph",
    "draft a funny birthday toast for a coworker",
    "brainstorm five names for a bakery",
    "turn these bullet points into a friendly paragraph",
    "give me a catchy tagline for a podcast",
    // Opinions & casual questions
    "which season do you like best",
    "what makes a movie genuinely scary",
    "is pineapple on pizza actually good",
    "tell me a silly pun about space",
    "give me a fun trivia fact",
    "what should I cook for dinner tonight",
];

/// Example requests for each model-facing tool (excluding `search_tools`).
const TOOL_EXAMPLES: &[(&str, &[&str])] = &[
    (
        "open_app",
        &[
            "launch the camera",
            "switch over to calculator",
            "pull up spotify app",
            "start the settings app",
            "open netflix pls",
            "yo fire up instagram",
            "bring up the clock app",
            "launch telegram for me",
            "opn the gallery app",
            "can u open whatsapp",
            "hop into uber app",
            "start up uber eats",
        ],
    ),
    (
        "use_app",
        &[
            "scroll down inside instagram",
            "tap the search bar in amazon",
            "type my order number into the tracking app",
            "hit checkout button inside the food app",
            "press back button in reddit",
            "click the filter icon in zomato",
            "swipe up in tiktok feed",
            "scrol down inside facebook",
            "tap login inside the banking app",
            "paste this code into the promo box",
            "select the first item on the screen",
            "click continue inside the app",
        ],
    ),
    (
        "phone_call",
        &[
            "ring grandma on the phone",
            "dial the dentist office number",
            "place a voice call to rohan",
            "call +1 555 0148",
            "give uncle bob a buzz",
            "phone the plumber right now",
            "hey call meera pls",
            "cal +1 555 0192",
            "dial my brother cell",
            "ring up the front desk",
            "make a phone call to vikram",
            "yo call samuel",
        ],
    ),
    (
        "message",
        &[
            "send an sms to chris saying almost home",
            "shoot a text message to tara",
            "text dad I picked up bread",
            "drop a regular sms to +1 555 0123",
            "sms leo saying stuck in traffic",
            "send a txt to nina",
            "yo text kavya Im outside",
            "messge rahul saying call me later",
            "fire off a quick sms to ben",
            "text my sister dinner is ready",
            "send regular text to +1 555 0166",
            "drop a quick txt to omar",
        ],
    ),
    (
        "send_email",
        &[
            "compose an email to hr about leave",
            "draft a mail to sam@example.com",
            "send a work email with subject invoice",
            "write an email asking about delivery",
            "email the landlord about the leak",
            "fire off a mail to manager@example.org",
            "send an emial to billing team",
            "draft a gamil reply to alex",
            "write a quick mail saying thanks",
            "send mail with subject sick day",
            "shoot an email to support desk",
            "compose mail for the client update",
        ],
    ),
    (
        "clock",
        &[
            "buzz me awake at six forty five",
            "countdown ten minutes for pasta",
            "nudge me to take vitamins at noon",
            "set a kitchen timer for four minutes",
            "wake me up at 6 30 am",
            "set alram for 7am tmr",
            "put a 20 min timr on",
            "remidner to water plants at 5",
            "ping me in fifteen minutes",
            "alarm for 8 15 weekday mornings",
            "start a stopwatch countdown for 90 seconds",
            "remind me tmr morning to pack charger",
        ],
    ),
    (
        "calendar",
        &[
            "put physio session on thursday afternoon",
            "check what meetings I have this week",
            "add birthday dinner to saturday evening",
            "show tomorrow agenda",
            "book a dentist slot next tuesday",
            "check my calender schedule for friday",
            "list my events for the weekend",
            "add team sync at 11am friday",
            "any plans scheduled for tmr",
            "put hair cut on saturday noon",
            "check if I am free monday evening",
            "show upcoming apointments this month",
        ],
    ),
    (
        "web",
        &[
            "search latest f1 race standings",
            "read the webpage at https://example.com/news",
            "check live weather forecast for berlin",
            "google current euro to dollar rate",
            "weathr in london right now",
            "look up breaking tech news",
            "find live tennis score online",
            "fetch article text from https://example.org/post",
            "serach bitcoin price today",
            "check if it will rain in seattle",
            "read this url https://example.net/guide",
            "check latest championship game score",
        ],
    ),
    (
        "maps",
        &[
            "find the nearest petrol pump",
            "guide me to the train station by car",
            "compare transit and walking time downtown",
            "show nearby pharmacy on the map",
            "dirctions to central park",
            "how long to drive to the airport",
            "nearest coffee shop around here",
            "navigat me home walking",
            "route options to city mall",
            "where is the closest atm",
            "map out biking path to the beach",
            "eta to downtown by bus",
        ],
    ),
    (
        "open_link",
        &[
            "open https://example.org/docs",
            "load this url in the browser",
            "launch the webpage link I pasted",
            "follow https://example.net/article",
            "open this link for me",
            "visit https://example.com/pricing",
            "pop open this hyperlink in chrome",
            "go to https://example.org/faq",
            "opn the url https://example.net/home",
            "launch link https://example.com/blog",
            "browse to https://example.org/start",
            "open up that web link",
        ],
    ),
    (
        "media",
        &[
            "play the following tune",
            "pause the music playback",
            "restart the earlier song in queue",
            "resume audio playing",
            "yo stop the tune",
            "hit next track pls",
            "paus my spotify music",
            "play the last song again",
            "unpause the podcast audio",
            "skip this track",
            "continue playbak",
            "freeze the music right now",
        ],
    ),
    (
        "open_settings",
        &[
            "open the airplane mode settings page",
            "jump to hotspot settings",
            "show developer options screen",
            "go to display settings page",
            "take me to storage setings",
            "open sound preferences",
            "launch privacy settings menu",
            "pull up wifi config page",
            "show app permissions screen",
            "opn battery settings page",
            "bring up bluetooth settings menu",
            "jump into notification settings",
        ],
    ),
    (
        "flashlight",
        &[
            "switch on the rear torch",
            "kill the flashlight lamp",
            "turn the phone torch off",
            "light up the flashlight",
            "yo turn on flaslight",
            "shut off the back torch",
            "gimme some light with the torch",
            "flick the torch on pls",
            "flashlite off now",
            "turn on the camera flash light",
            "switch off the phone torch",
            "light up the rear flash",
        ],
    ),
    (
        "display_sound",
        &[
            "dim the screen brightness",
            "bump media volume up",
            "mute the phone audio",
            "set alarm volume to seventy percent",
            "crank up the volum pls",
            "brightnes down a little",
            "set screen brightness to 30 percent",
            "lower the alarm sound",
            "make the screen brighter",
            "turn media sound all the way down",
            "set volum to half",
            "darken the display",
        ],
    ),
    (
        "notes",
        &[
            "jot down spare bulb size",
            "show all my saved memos",
            "remove note id three",
            "save a quick note about gift ideas",
            "write down wifi code as a note",
            "lemme see my notes list",
            "delte note number two",
            "take a note buy oat milk",
            "read out my saved ntes",
            "drop memo seven from the list",
            "pin down this thought as a note",
            "save note passport expires in june",
        ],
    ),
    (
        "forget",
        &[
            "forget my old workplace name",
            "erase what you remember about my cat",
            "drop my previous phone number from memory",
            "stop remembering my favorite coffee order",
            "forgt where I used to live",
            "delete that saved fact about my car",
            "wipe my old gym from memory",
            "clear what you know about my allergies",
            "remove my ex boss from memory",
            "stop keeping track of my shoe size",
            "unremember my old email address",
            "erase my previous city from memory",
        ],
    ),
    (
        "schedule_task",
        &[
            "every weekday at eight give me a news digest",
            "whenever mom texts on whatsapp reply driving now",
            "automate a daily ten pm check-in message",
            "set up a repeating friday summary rule",
            "scedule a nightly backup reminder at 11",
            "auto reply busy when boss messages",
            "every sunday morning send me my week plan",
            "create a rule to text dad every friday",
            "make a recurring morning weather routine",
            "every day at 7pm dim the screen",
            "automate replying on whatsapp after nine",
            "set up daily battery check rule at noon",
        ],
    ),
    (
        "list_rules",
        &[
            "show my saved scheduled rules",
            "what automated routines are active",
            "list every repeating rule I set up",
            "show the times my routines fire",
            "show all my automations",
            "what sceduled tasks do I have",
            "check my active rules list",
            "display every auto reply rule",
            "lemme see my recurring rules",
            "which rules are currently turned on",
            "show my saved routine rules",
            "list the rules I created",
        ],
    ),
    (
        "change_rule",
        &[
            "pause my evening text rule",
            "resume the weekday briefing routine",
            "move the morning summary rule to nine",
            "update the wording on my bedtime rule",
            "turn off my friday digest rule for now",
            "shift the daily check-in rule to 8pm",
            "unpause my morning news rule",
            "edit the auto reply text for mom",
            "temporarily disable my night rule",
            "reschedule my weekday rule an hour later",
            "paus the automated weather rule",
            "change the time of my sunday rule",
        ],
    ),
    (
        "delete_rule",
        &[
            "delete my daily weather rule",
            "remove the night check-in automation",
            "cancel the repeating monday summary rule",
            "stop and erase the bedtime reply rule",
            "trash my morning routine rule",
            "get rid of that auto reply rule",
            "delte the weekday briefing rule",
            "scrap my recurring friday text rule",
            "erase the daily news automation",
            "wipe out my 10pm reminder rule",
            "kill the saved morning rule permanently",
            "remove my automated whatsapp rule",
        ],
    ),
    (
        "files",
        &[
            "find my latest screenshot",
            "save this checklist as a pdf file",
            "read the text in my lease document",
            "delete old pdf files from downloads",
            "locate the photo of my concert ticket",
            "open that documnt from yesterday",
            "wheres my last screnshot",
            "create a markdown file with these notes",
            "find the invoice pdf in downloads",
            "read my saved reciept file",
            "remove blurry pictures from gallery",
            "look up audio recordings from monday",
        ],
    ),
    (
        "device_info",
        &[
            "check remaining battery percentage",
            "check remaining disk capacity on device",
            "is the phone running warm",
            "what android version am I on",
            "batery level pls",
            "am I running low on storag",
            "is my phone plugged in and charging",
            "check phone temperature right now",
            "how full is my internal memory",
            "show system software version",
            "gimme quick device stats",
            "whats left on my battery",
        ],
    ),
    (
        "toggle",
        &[
            "switch bluetooth off",
            "enable dark mode",
            "turn on do not disturb",
            "disable auto rotation",
            "turn blutooth on pls",
            "flip wifi off right now",
            "switch phone to vibrate mode",
            "turn mobile data back on",
            "mute ringer put on silent",
            "kill screen rotaton",
            "make the phone use night colors",
            "turn off dnd mode",
        ],
    ),
    (
        "notifications",
        &[
            "give me a summary of unread alerts",
            "read new notifications from mom",
            "suggest replies to the latest notification",
            "send option two to that alert",
            "any new notificaitons today",
            "what pings did I miss",
            "check unread alerts from gmail",
            "draft a quick reply to that notification",
            "read out my newest phone alerts",
            "show notifications from whatsapp",
            "who pinged me just now",
            "reply to the alert from dev",
        ],
    ),
    (
        "read_screen",
        &[
            "inspect what is showing on screen",
            "read the buttons visible right now",
            "describe the current app screen",
            "list text currently on display",
            "whats on my scren right now",
            "inspect the open app window text",
            "tell me what this screen says",
            "check the items visible on display",
            "read out the open screen text",
            "summarize whats showing on my phone",
            "which choices can i tap here",
            "look at the current page for me",
        ],
    ),
    (
        "youtube",
        &[
            "search youtube for rain sounds",
            "list videos currently showing on screen",
            "play the third video result",
            "pause youtube playback",
            "find cooking tutorials on youtub",
            "play the first video clip",
            "what yt videos are listed right now",
            "resume the youtube video",
            "return to the previous youtube page",
            "look up piano covers on youtube",
            "hit pause on the clip",
            "pick video number two on youtube",
        ],
    ),
    (
        "whatsapp",
        &[
            "read my newest whatsapp messages",
            "summarize the whatsapp chat with dev",
            "send a whatsapp message to aunt saying arrived",
            "reply on whatsapp to kiran",
            "check watsapp from priya",
            "sumarize the group chat on whatsapp",
            "drop a whatsapp to mom saying ok",
            "answer sam on watsapp",
            "what did rahul write on whatsapp",
            "send wa msg to leo saying busy",
            "catch me up on whatsapp chats",
            "reply to the last whatsapp message",
        ],
    ),
    (
        "get_time",
        &[
            "tell me the exact local hour",
            "tell me today's local date",
            "check the current day of the week",
            "what's the clock reading",
            "gimme the tim pls",
            "what day is today",
            "whats todays date",
            "check current time locally",
            "is it afternoon already",
            "tell me the time and date",
            "what hour is it now",
            "check the date for me",
        ],
    ),
    (
        "skill_read",
        &[
            "open the playbook for bedtime",
            "read the step by step guide for documents",
            "load instructions for morning briefing",
            "fetch the skill steps for research",
            "show me the guide for summarize content",
            "read the instructions for phone settings",
            "pull up the whatsapp skill guide",
            "open the routine steps for schedule",
            "check the playbook for maps skill",
            "load the how to guide for gmail",
            "read skill instructions for alarms timers",
            "fetch steps for find my file skill",
        ],
    ),
];

/// Returns the chit-chat anchor catalog entry.
pub fn none_entry() -> CatalogEntry {
    CatalogEntry {
        id: NONE_ENTRY_ID.to_string(),
        kind: EntryKind::None,
        text: "chit-chat, greetings, thanks, general knowledge, writing help, opinions".to_string(),
        examples: NONE_EXAMPLES.iter().map(|s| (*s).to_string()).collect(),
        tools: Vec::new(),
    }
}

/// Splits a multi-part request on `" and "`, `" then "`, `", "` (including `", and "` /
/// `", then "`) and `";"` when both sides have at least 2 words.
/// Stops splitting once a clause-lock marker (`"saying"`, `"that"`, `"tell him"`, `"asking"`,
/// or `":"`) appears in the current clause, so quoted message bodies stay attached.
pub fn split_request(req: &str) -> Vec<&str> {
    const DELIMS: &[&str] = &[", and ", ", then ", " and ", " then ", ", ", ";"];
    const LOCK_WORDS: &[&str] = &["saying", "that", "tell him", "asking"];

    let lower = req.to_ascii_lowercase();
    let mut parts: Vec<&str> = Vec::new();
    let mut clause_start = 0usize;
    let mut cursor = 0usize;

    let contains_lock = |slice: &str| -> bool {
        if slice.contains(':') {
            return true;
        }
        for word in LOCK_WORDS {
            let mut from = 0;
            while let Some(rel) = slice[from..].find(word) {
                let start = from + rel;
                let end = start + word.len();
                let left_ok = start == 0 || !slice.as_bytes()[start - 1].is_ascii_alphanumeric();
                let right_ok = end == slice.len() || !slice.as_bytes()[end].is_ascii_alphanumeric();
                if left_ok && right_ok {
                    return true;
                }
                from = start + 1;
            }
        }
        false
    };

    while cursor < lower.len() {
        let mut best: Option<(usize, usize)> = None;
        for &delim in DELIMS {
            if let Some(rel) = lower[cursor..].find(delim) {
                let pos = cursor + rel;
                let dlen = delim.len();
                match best {
                    None => best = Some((pos, dlen)),
                    Some((bp, bl)) if pos < bp || (pos == bp && dlen > bl) => {
                        best = Some((pos, dlen));
                    }
                    _ => {}
                }
            }
        }
        let Some((pos, dlen)) = best else {
            break;
        };
        if contains_lock(&lower[clause_start..pos]) {
            break;
        }
        let left = req[clause_start..pos].trim();
        let right = req[pos + dlen..].trim();
        if left.split_whitespace().count() >= 2 && right.split_whitespace().count() >= 2 {
            parts.push(left);
            clause_start = pos + dlen;
            cursor = clause_start;
        } else {
            cursor = pos + dlen;
        }
    }

    let tail = req[clause_start..].trim();
    if !tail.is_empty() {
        parts.push(tail);
    }
    if parts.is_empty() {
        let trimmed = req.trim();
        if !trimmed.is_empty() {
            parts.push(trimmed);
        }
    }
    parts
}

/// Examples registered for `tool_name`, if any.
pub fn tool_examples(tool_name: &str) -> Vec<String> {
    TOOL_EXAMPLES
        .iter()
        .find(|(name, _)| *name == tool_name)
        .map(|(_, list)| list.iter().map(|s| (*s).to_string()).collect())
        .unwrap_or_default()
}

/// Builds the retrieval catalog from model-facing tool specs and parsed skills.
/// Skips `search_tools`, matching `search_tools::rank_entries`.
pub fn build_catalog(specs: &[ToolSpec], skills: &[Skill]) -> Vec<CatalogEntry> {
    let mut entries = Vec::with_capacity(specs.len() + skills.len());
    for spec in specs {
        if spec.name == "search_tools" {
            continue;
        }
        let kind = if merged_tools::MERGED_TOOLS.contains(&spec.name.as_str()) {
            EntryKind::ToolGroup
        } else {
            EntryKind::Tool
        };
        entries.push(CatalogEntry {
            id: spec.name.clone(),
            kind,
            text: format!("{}: {}", spec.name, spec.description),
            examples: tool_examples(&spec.name),
            tools: vec![spec.name.clone()],
        });
    }
    for skill in skills {
        entries.push(CatalogEntry {
            id: skill.id.clone(),
            kind: EntryKind::Skill,
            text: format!("{}: {}", skill.name, skill.description),
            examples: skill.examples.clone(),
            tools: skill.tools.clone(),
        });
    }
    entries
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

impl CatalogIndex {
    /// Embeds every catalog entry's `text` and `examples` once (without the `None` anchor).
    pub fn build(
        embedder: &dyn Embedder,
        specs: &[ToolSpec],
        skills: &[Skill],
    ) -> Result<Self, LlmError> {
        Self::build_with_none(embedder, specs, skills, false)
    }

    /// Embeds every catalog entry's `text` and `examples` once, optionally adding the chit-chat
    /// `None` anchor entry.
    pub fn build_with_none(
        embedder: &dyn Embedder,
        specs: &[ToolSpec],
        skills: &[Skill],
        include_none: bool,
    ) -> Result<Self, LlmError> {
        let mut entries = build_catalog(specs, skills);
        if include_none {
            entries.push(none_entry());
        }
        let mut texts = Vec::new();
        let mut ranges = Vec::with_capacity(entries.len());
        for entry in &entries {
            let start = texts.len();
            texts.push(entry.text.clone());
            texts.extend(entry.examples.iter().cloned());
            ranges.push((start, texts.len()));
        }
        let vectors = if texts.is_empty() {
            Vec::new()
        } else {
            embedder.embed(&texts)?
        };
        if vectors.len() != texts.len() {
            return Err(LlmError::GenerationFailed {
                evicted_switch: false,
                evicted_delete: false,
                message: format!(
                    "embedder returned {} vectors for {} texts",
                    vectors.len(),
                    texts.len()
                ),
            });
        }
        Ok(Self {
            entries,
            specs: specs.to_vec(),
            skills: skills.to_vec(),
            vectors,
            ranges,
        })
    }

    pub fn entries(&self) -> &[CatalogEntry] {
        &self.entries
    }

    /// Ranks the catalog using an already-embedded query vector and the original query text for BM25.
    pub fn score_with_embedding(
        &self,
        query: &str,
        query_vec: &[f32],
        cfg: &RetrievalConfig,
    ) -> Vec<ScoredEntry<'_>> {
        let raw_bm25 = search_tools::bm25_scores(query, &self.specs, &self.skills);
        let max_bm25 = raw_bm25.iter().map(|(_, s)| *s).fold(0.0_f64, f64::max);

        let mut scored: Vec<ScoredEntry<'_>> = self
            .entries
            .iter()
            .zip(&self.ranges)
            .map(|(entry, &(start, end))| {
                let cosine = self.vectors[start..end]
                    .iter()
                    .map(|v| dot(query_vec, v))
                    .fold(f32::NEG_INFINITY, f32::max);
                let cosine = if cosine.is_finite() { cosine } else { 0.0 };
                let bm25 = if max_bm25 > 0.0 {
                    raw_bm25
                        .iter()
                        .find(|(name, _)| name == &entry.id)
                        .map_or(0.0, |(_, s)| (*s / max_bm25) as f32)
                } else {
                    0.0
                };
                let score = cfg.w_emb * cosine + cfg.w_bm25 * bm25;
                ScoredEntry {
                    entry,
                    score,
                    cosine,
                    bm25,
                }
            })
            .collect();
        scored.sort_by(|a, b| b.score.total_cmp(&a.score));
        scored
    }

    /// Scores `whole` and each split `part`, keeping each entry's best score across all of them,
    /// and records each part's top non-`None` entry ID so it stays in the final pick list.
    pub fn score_merged<'a>(
        &'a self,
        whole: (&str, &[f32]),
        parts: &[(&str, &[f32])],
        cfg: &RetrievalConfig,
    ) -> SplitScore<'a> {
        let mut merged = self.score_with_embedding(whole.0, whole.1, cfg);
        let mut by_id: Vec<usize> = vec![0; self.entries.len()];
        for (idx, s) in merged.iter().enumerate() {
            if let Some(ei) = self.entries.iter().position(|e| e.id == s.entry.id) {
                by_id[ei] = idx;
            }
        }
        let mut part_tops: Vec<&'a str> = Vec::new();
        for &(pq, pv) in parts {
            let part_ranked = self.score_with_embedding(pq, pv, cfg);
            if let Some(top) = part_ranked.iter().find(|s| !s.entry.kind.is_none()) {
                if !part_tops.contains(&top.entry.id.as_str()) {
                    part_tops.push(top.entry.id.as_str());
                }
            }
            for ps in part_ranked {
                if let Some(ei) = self.entries.iter().position(|e| e.id == ps.entry.id) {
                    let cur = &mut merged[by_id[ei]];
                    if ps.score > cur.score {
                        *cur = ps;
                    }
                }
            }
        }
        merged.sort_by(|a, b| b.score.total_cmp(&a.score));
        part_tops.sort_by(|a, b| {
            let sa = merged
                .iter()
                .find(|e| e.entry.id == *a)
                .map_or(f32::NEG_INFINITY, |e| e.score);
            let sb = merged
                .iter()
                .find(|e| e.entry.id == *b)
                .map_or(f32::NEG_INFINITY, |e| e.score);
            sb.total_cmp(&sa)
        });
        SplitScore {
            ranked: merged,
            part_tops,
        }
    }

    /// Embeds `query` once and returns all catalog entries ranked by hybrid score.
    pub fn score(
        &self,
        embedder: &dyn Embedder,
        query: &str,
        cfg: &RetrievalConfig,
    ) -> Result<Vec<ScoredEntry<'_>>, LlmError> {
        let mut vecs = embedder.embed(&[query.to_string()])?;
        let Some(query_vec) = vecs.pop() else {
            return Err(LlmError::GenerationFailed {
                evicted_switch: false,
                evicted_delete: false,
                message: "embedder returned no vector for query".to_string(),
            });
        };
        Ok(self.score_with_embedding(query, &query_vec, cfg))
    }
}

/// Merged scoring output across a whole request and its split parts.
#[derive(Debug, Clone)]
pub struct SplitScore<'a> {
    pub ranked: Vec<ScoredEntry<'a>>,
    /// Distinct top non-`None` entry IDs from each split part, sorted by descending merged score.
    pub part_tops: Vec<&'a str>,
}

fn none_score(ranked: &[ScoredEntry<'_>]) -> Option<f32> {
    ranked
        .iter()
        .find(|e| e.entry.kind.is_none())
        .map(|e| e.score)
}

/// Picks up to `limit` non-`None` entries from `split`.
/// - When `m_none` is `Some(m)` and a `None` anchor is present: if `None` is top or within `m` of
///   the best non-`None` entry (`best - none_score < m`), returns empty.
/// - Guarantees each entry in `split.part_tops` is kept (up to `limit`), then fills remaining
///   slots with the highest-scoring other entries.
pub fn pick_top<'a>(
    split: &SplitScore<'a>,
    limit: usize,
    m_none: Option<f32>,
) -> Vec<ScoredEntry<'a>> {
    let best = split.ranked.iter().find(|e| !e.entry.kind.is_none());
    let Some(best) = best else {
        return Vec::new();
    };
    if let (Some(m), Some(n)) = (m_none, none_score(&split.ranked)) {
        if best.score - n < m {
            return Vec::new();
        }
    }

    let mut out: Vec<ScoredEntry<'a>> = Vec::with_capacity(limit);
    for id in &split.part_tops {
        if out.len() >= limit {
            break;
        }
        if let Some(entry) = split.ranked.iter().find(|e| e.entry.id == *id) {
            out.push(entry.clone());
        }
    }
    for entry in split.ranked.iter().filter(|e| !e.entry.kind.is_none()) {
        if out.len() >= limit {
            break;
        }
        if !out.iter().any(|o| o.entry.id == entry.entry.id) {
            out.push(entry.clone());
        }
    }
    out
}

fn apply_cutoffs<'a>(
    ranked: &[ScoredEntry<'a>],
    cfg: &RetrievalConfig,
    floor: f32,
) -> Vec<ScoredEntry<'a>> {
    let Some(best) = ranked.first() else {
        return Vec::new();
    };
    if best.score < floor {
        return Vec::new();
    }

    let clear_winner = best.score >= cfg.t_hi
        && ranked
            .get(1)
            .is_none_or(|second| best.score >= cfg.r * second.score);

    let mut picked: Vec<ScoredEntry<'a>> = if clear_winner {
        vec![best.clone()]
    } else {
        ranked
            .iter()
            .filter(|e| e.score >= best.score - cfg.d)
            .take(3)
            .cloned()
            .collect()
    };

    let top_skill = ranked
        .iter()
        .find(|e| e.entry.kind.is_skill() && e.score >= floor);
    let top_tool = ranked
        .iter()
        .find(|e| !e.entry.kind.is_skill() && e.score >= floor);

    if let (Some(sk), Some(tl)) = (top_skill, top_tool) {
        if !picked.iter().any(|p| p.entry.id == sk.entry.id) {
            if picked.len() >= 3 {
                picked.pop();
            }
            picked.push(sk.clone());
        }
        if !picked.iter().any(|p| p.entry.id == tl.entry.id) {
            if picked.len() >= 3 {
                if let Some(pos) = picked.iter().rposition(|p| p.entry.id != sk.entry.id) {
                    picked.remove(pos);
                }
            }
            picked.push(tl.clone());
        }
        picked.sort_by(|a, b| {
            b.entry
                .kind
                .is_skill()
                .cmp(&a.entry.kind.is_skill())
                .then_with(|| b.score.total_cmp(&a.score))
        });
    }

    picked
}

/// Applies the cutoff rules to entries already sorted by descending `score`:
/// - `best < t_lo` -> none.
/// - Clear winner (`best >= t_hi` and `best >= r * second`) -> 1 entry.
/// - Otherwise every entry within `d` of `best`, up to 3.
/// - If both a skill and a tool (or tool group) are above `t_lo`, include both, skill first.
pub fn select_results<'a>(
    ranked: &[ScoredEntry<'a>],
    cfg: &RetrievalConfig,
) -> Vec<ScoredEntry<'a>> {
    let items: Vec<ScoredEntry<'a>> = ranked
        .iter()
        .filter(|e| !e.entry.kind.is_none())
        .cloned()
        .collect();
    apply_cutoffs(&items, cfg, cfg.t_lo)
}

/// Same cutoff rules as `select_results`, but uses the relative floor `none_score + cfg.m_none`
/// instead of the fixed `cfg.t_lo`. Falls back to `cfg.t_lo` when no `None` anchor is present.
pub fn select_results_relative<'a>(
    ranked: &[ScoredEntry<'a>],
    cfg: &RetrievalConfig,
) -> Vec<ScoredEntry<'a>> {
    let floor = none_score(ranked).map_or(cfg.t_lo, |n| n + cfg.m_none);
    let items: Vec<ScoredEntry<'a>> = ranked
        .iter()
        .filter(|e| !e.entry.kind.is_none())
        .cloned()
        .collect();
    apply_cutoffs(&items, cfg, floor)
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::fs;
    use std::path::PathBuf;

    use super::*;

    struct FakeEmbedder {
        map: HashMap<String, Vec<f32>>,
        fallback: Vec<f32>,
    }

    impl FakeEmbedder {
        fn new(pairs: &[(&str, [f32; 3])]) -> Self {
            let mut map = HashMap::new();
            for (text, v) in pairs {
                map.insert((*text).to_string(), normalize(*v));
            }
            Self {
                map,
                fallback: vec![0.0, 0.0, 1.0],
            }
        }
    }

    fn normalize(v: [f32; 3]) -> Vec<f32> {
        let norm = (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt();
        if norm > 0.0 {
            vec![v[0] / norm, v[1] / norm, v[2] / norm]
        } else {
            vec![0.0, 0.0, 0.0]
        }
    }

    impl Embedder for FakeEmbedder {
        fn embed(&self, texts: &[String]) -> Result<Vec<Vec<f32>>, LlmError> {
            Ok(texts
                .iter()
                .map(|t| {
                    self.map
                        .get(t)
                        .cloned()
                        .unwrap_or_else(|| self.fallback.clone())
                })
                .collect())
        }

        fn model_id(&self) -> String {
            "fake".to_string()
        }
    }

    fn test_spec(name: &str, desc: &str) -> ToolSpec {
        ToolSpec {
            name: name.to_string(),
            description: desc.to_string(),
            params: Vec::new(),
            direct_reply: false,
            direct_text: false,
        }
    }

    fn test_skill(id: &str, desc: &str, tools: &[&str], examples: &[&str]) -> Skill {
        Skill {
            id: id.to_string(),
            name: id.to_string(),
            description: desc.to_string(),
            tools: tools.iter().map(|s| (*s).to_string()).collect(),
            examples: examples.iter().map(|s| (*s).to_string()).collect(),
            body: "1. Do it.".to_string(),
        }
    }

    #[test]
    fn every_model_tool_and_shipped_skill_has_10_to_15_short_examples() {
        let specs = crate::tool_specs::model_specs();
        for spec in &specs {
            if spec.name == "search_tools" {
                continue;
            }
            let ex = tool_examples(&spec.name);
            assert!(
                (10..=15).contains(&ex.len()),
                "tool {} has {} examples (expected 10..=15)",
                spec.name,
                ex.len()
            );
            for line in &ex {
                assert!(
                    line.split_whitespace().count() < 12,
                    "tool {} example too long: {line:?}",
                    spec.name
                );
            }
        }

        assert!(
            (20..=30).contains(&NONE_EXAMPLES.len()),
            "NONE_EXAMPLES has {} items (expected 20..=30)",
            NONE_EXAMPLES.len()
        );
        for line in NONE_EXAMPLES {
            assert!(
                line.split_whitespace().count() < 12,
                "NONE_EXAMPLES line too long: {line:?}"
            );
        }

        let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../skills");
        let known: std::collections::HashSet<String> = crate::tool_specs::all_specs()
            .into_iter()
            .map(|s| s.name)
            .collect();
        for dir in fs::read_dir(&root).expect("skills dir").flatten() {
            if !dir.path().is_dir() {
                continue;
            }
            let id = dir.file_name().to_str().unwrap().to_string();
            let text = fs::read_to_string(dir.path().join("SKILL.md")).unwrap();
            let skill = crate::skills::parse_skill(&id, &text, &known).unwrap();
            assert!(
                (10..=15).contains(&skill.examples.len()),
                "skill {id} has {} examples (expected 10..=15)",
                skill.examples.len()
            );
            for line in &skill.examples {
                assert!(
                    line.split_whitespace().count() < 12,
                    "skill {id} example too long: {line:?}"
                );
            }
        }
    }

    #[test]
    fn split_request_handles_delimiters_min_words_and_locks() {
        assert_eq!(
            split_request("turn on bluetooth and set an alarm for 7"),
            vec!["turn on bluetooth", "set an alarm for 7"]
        );
        assert_eq!(
            split_request("open maps, navigate home, then play music"),
            vec!["open maps", "navigate home", "play music"]
        );
        assert_eq!(
            split_request("set a timer for 5 minutes; check battery"),
            vec!["set a timer for 5 minutes", "check battery"]
        );
        // 1-word side must not split.
        assert_eq!(
            split_request("buy milk and eggs"),
            vec!["buy milk and eggs"]
        );
        assert_eq!(
            split_request("turn on wifi and flashlight"),
            vec!["turn on wifi and flashlight"]
        );
        // Clause locks keep message body attached.
        assert_eq!(
            split_request("text bob saying hi, see you soon and bring tea"),
            vec!["text bob saying hi, see you soon and bring tea"]
        );
        assert_eq!(
            split_request("turn on torch and text sam saying hi and bye"),
            vec!["turn on torch", "text sam saying hi and bye"]
        );
        assert_eq!(
            split_request("read notifications and reply to sam: running late, call soon"),
            vec![
                "read notifications",
                "reply to sam: running late, call soon"
            ]
        );
        assert_eq!(
            split_request("email alex that the meeting moved, then check battery"),
            vec!["email alex that the meeting moved, then check battery"]
        );
        assert_eq!(
            split_request("send a note asking if they arrived and need a ride"),
            vec!["send a note asking if they arrived and need a ride"]
        );
        assert_eq!(
            split_request("message mom tell him I left early, call later"),
            vec!["message mom tell him I left early, call later"]
        );
    }

    #[test]
    fn pick_top_keeps_part_tops_and_applies_none_rule() {
        let mk_entry = |id: &str, kind: EntryKind| CatalogEntry {
            id: id.into(),
            kind,
            text: String::new(),
            examples: Vec::new(),
            tools: Vec::new(),
        };
        let a = mk_entry("a", EntryKind::Tool);
        let b = mk_entry("b", EntryKind::Tool);
        let c = mk_entry("c", EntryKind::Tool);
        let d = mk_entry("d", EntryKind::Tool);
        let n = mk_entry(NONE_ENTRY_ID, EntryKind::None);
        let mk = |entry, score| ScoredEntry {
            entry,
            score,
            cosine: score,
            bm25: 0.0,
        };

        let split = SplitScore {
            ranked: vec![
                mk(&a, 0.80),
                mk(&b, 0.78),
                mk(&c, 0.76),
                mk(&d, 0.60),
                mk(&n, 0.75),
            ],
            part_tops: vec!["a", "d"],
        };
        // Without None rule, part_top "d" is kept ahead of "b" and "c".
        let kept = pick_top(&split, 3, None);
        let ids: Vec<&str> = kept.iter().map(|e| e.entry.id.as_str()).collect();
        assert_eq!(ids, vec!["a", "d", "b"]);

        // With m_none = 0.02, best (0.80) - none (0.75) = 0.05 >= 0.02 -> keep.
        assert_eq!(pick_top(&split, 5, Some(0.02)).len(), 4);

        // With m_none = 0.06, best (0.80) - none (0.75) = 0.05 < 0.06 -> suppressed.
        assert!(pick_top(&split, 5, Some(0.06)).is_empty());

        // Relative floor = 0.75 + 0.02 = 0.77. Best (0.80) >= 0.77, so entries within d=0.10
        // (a, b, c) are kept; if best drops below 0.77 (e.g. m_none=0.06), returns empty.
        let cfg = RetrievalConfig {
            t_hi: 0.95,
            d: 0.1,
            m_none: 0.02,
            ..RetrievalConfig::default()
        };
        let rel = select_results_relative(&split.ranked, &cfg);
        let rel_ids: Vec<&str> = rel.iter().map(|e| e.entry.id.as_str()).collect();
        assert_eq!(rel_ids, vec!["a", "b", "c"]);

        let strict_cfg = RetrievalConfig {
            m_none: 0.06,
            ..cfg
        };
        assert!(select_results_relative(&split.ranked, &strict_cfg).is_empty());
    }

    #[test]
    fn hybrid_score_uses_max_example_cosine_and_scaled_bm25() {
        let specs = vec![
            test_spec("flashlight", "Turn the torch on or off."),
            test_spec("toggle", "Turn a phone setting on or off."),
            test_spec("search_tools", "Find tools."),
        ];
        let skills = vec![test_skill(
            "phone_settings",
            "Adjust torch and toggles.",
            &["flashlight", "toggle"],
            &["light up the hallway"],
        )];
        let embedder = FakeEmbedder::new(&[
            ("flashlight: Turn the torch on or off.", [0.0, 0.0, 1.0]),
            ("switch on the rear torch", [1.0, 0.0, 0.0]),
            ("light up the hallway", [0.8, 0.6, 0.0]),
            ("my query torch", [1.0, 0.0, 0.0]),
        ]);
        let index = CatalogIndex::build(&embedder, &specs, &skills).unwrap();
        assert_eq!(index.entries().len(), 3); // search_tools skipped
        assert_eq!(index.entries()[0].kind, EntryKind::Tool);
        assert_eq!(index.entries()[2].kind, EntryKind::Skill);

        let cfg = RetrievalConfig::default();
        let ranked = index.score(&embedder, "my query torch", &cfg).unwrap();
        let fl = ranked.iter().find(|e| e.entry.id == "flashlight").unwrap();
        let sk = ranked
            .iter()
            .find(|e| e.entry.id == "phone_settings")
            .unwrap();
        assert!((fl.cosine - 1.0).abs() < 1e-5);
        assert!((sk.cosine - 0.8).abs() < 1e-5);
        assert!((fl.bm25 - 1.0).abs() < 1e-5);
        assert!((fl.score - 1.0).abs() < 1e-5);
        assert_eq!(ranked[0].entry.id, "flashlight");
    }

    #[test]
    fn select_results_applies_cutoffs_and_skill_first() {
        let cfg = RetrievalConfig::default();
        let e_tool_a = CatalogEntry {
            id: "a".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["a".into()],
        };
        let e_tool_b = CatalogEntry {
            id: "b".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["b".into()],
        };
        let e_tool_c = CatalogEntry {
            id: "c".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["c".into()],
        };
        let e_tool_d = CatalogEntry {
            id: "d".into(),
            kind: EntryKind::Tool,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["d".into()],
        };
        let e_skill = CatalogEntry {
            id: "s".into(),
            kind: EntryKind::Skill,
            text: String::new(),
            examples: Vec::new(),
            tools: vec!["a".into()],
        };
        let mk = |entry, score| ScoredEntry {
            entry,
            score,
            cosine: score,
            bm25: 0.0,
        };

        // Below T_lo -> none.
        assert!(select_results(&[mk(&e_tool_a, 0.34)], &cfg).is_empty());

        // Clear winner (same kind) -> 1.
        let win = select_results(&[mk(&e_tool_a, 0.70), mk(&e_tool_b, 0.50)], &cfg);
        assert_eq!(win.len(), 1);
        assert_eq!(win[0].entry.id, "a");

        // Within D of best, capped at 3.
        let close = select_results(
            &[
                mk(&e_tool_a, 0.55),
                mk(&e_tool_b, 0.50),
                mk(&e_tool_c, 0.46),
                mk(&e_tool_d, 0.45),
            ],
            &cfg,
        );
        assert_eq!(close.len(), 3);
        assert_eq!(close[0].entry.id, "a");
        assert_eq!(close[2].entry.id, "c");

        // Skill and tool both above T_lo -> both, skill first.
        let both = select_results(&[mk(&e_tool_a, 0.70), mk(&e_skill, 0.40)], &cfg);
        assert_eq!(both.len(), 2);
        assert_eq!(both[0].entry.id, "s");
        assert_eq!(both[1].entry.id, "a");
    }
}
