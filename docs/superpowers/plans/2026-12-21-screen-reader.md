# ScreenReader Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the noisy screen outline with a short typed list (`[n] (KIND) label`) for every app, plus YouTube and WhatsApp modules with their own search/play and read/send jobs.

**Architecture:** `ScreenOutline` is renamed `ScreenReader` and rebuilt: collapse tappable nodes into one item, filter tiny/unlabeled items, sort by position, tag INPUT/CARD/BTN. Per-app `AppScreen` modules clean that list for one package and are looked up by package name. Four new tools (`search_youtube`, `play_youtube`, `read_whatsapp_chat`, `send_whatsapp`) drive the apps through the existing `ScreenControl`; their policy lives in `nova-policy`.

**Tech Stack:** Kotlin (Android accessibility, JUnit), Rust (`nova-policy`, `nova-brain`), skill Markdown in `core/skills/`.

**Spec:** `docs/superpowers/specs/2026-12-21-screen-reader-design.md`

## Global Constraints

- No new dependencies (AGENTS.md; only `docs/migration/rust-core.md` §8).
- Every allow/ask/refuse rule lives in `core/crates/nova-policy/src/lib.rs`, nowhere else.
- Rust: `cargo fmt`, `cargo clippy -- -D warnings`, `cargo test` pass before review (run in `core/`).
- Kotlin tests: `cd android && ./gradlew :app:testDebugUnitTest`.
- Size thresholds are in dp, converted with the device density: min item 24 × 18 dp, row tolerance 10 dp, CARD when taller than 64 dp or holding 2+ merged texts.
- Model sees labels cut to 60 chars (`MAX_SHOWN`), at most 40 items (`MAX_LINES`); full label kept for the risk check (`tapText`).
- Denied packages and password fields keep today's behaviour.
- App name in all user text is "NovaAgent". Replies in English.
- Phone (Galaxy S22 Ultra): tell the owner before and after; check NovaAgent/target app is in front before each tap; automated runs tap ✗/Cancel only, never ✓, Allow or Send.
- Never commit real screen dumps (they hold chats and names). Test fixtures are synthetic, shaped like the dumps.
- User-facing strings go in `ToolTexts`, like the existing tools.

## Review Focus

1. **Two WhatsApp chats share a name** (a person "Rahul" and a group "Rahul's birthday", or two "Rahul"s): exact match wins; several exact or several partial matches → list and ask, never guess. Test: `WhatsAppScreenTest.severalMatchesAsk`.
2. **The YouTube screen changed between search and "two"** (user scrolled, opened another video, left the app): `play_youtube` reopens the search and finds the card by title, not by its old number. Test: `YouTubeToolsTest.playFindsCardByTitleNotPosition`.
3. **`play_youtube` with no list or a wrong number** ("play 7" after 5 results; first call in a fresh app run): refused with a plain message, nothing tapped. Test: `YouTubeToolsTest.badIndexOrNoListIsRefused`.
4. **Screen control is off**: every new tool returns the existing "turn on screen control" step, not a crash. Test: `YouTubeToolsTest.needsAccessibility`, `WhatsAppToolsTest.needsAccessibility`.
5. **A bare "play" after pausing** routes to the YouTube skill (Media lost the trigger): it must resume, not search. Checked in Task 8 Step 2.
6. **WhatsApp send not visible afterwards** (slow network, emoji or line breaks in the text): reply says it tapped Send but can't confirm, never "sent". Test: `WhatsAppScreenTest.lastOutgoingMatchesTrimmedText`.

---

### Task 1: ScreenReader, the shared list

**Files:**
- Create: `android/app/src/main/java/com/prajanova/agent/host/phone/ScreenReader.kt` (the `ScreenOutline` object moved here and renamed, new algorithm)
- Modify: `android/app/src/main/java/com/prajanova/agent/host/phone/Screen.kt` (remove the object; extend `ScreenNode`, `OutlineLine`)
- Modify (rename references `ScreenOutline` → `ScreenReader`): `ScreenTools.kt`, `platform/accessibility/ScreenTask.kt`, `platform/accessibility/NovaAccessibilityService.kt`, `ui/bubble/BubbleOverlay.kt`, `test/.../platform/bubble/BubbleControllerTest.kt`, `test/.../platform/accessibility/ScreenTaskTest.kt`
- Test: rename `ScreenOutlineTest.kt` → `ScreenReaderTest.kt`

**Interfaces:**
- Produces:
  - `ScreenNode(..., bounds: ScreenRect? = null, viewId: String? = null)`: two new trailing params.
  - `enum class ItemKind { INPUT, CARD, BTN, TEXT }`
  - `data class OutlineLine(...)`: now a `data class`, adds `kind: ItemKind = ItemKind.TEXT` and `parts: List<String> = emptyList()` (the merged texts, in tree order, distinct).
  - `object ScreenReader { MAX_LINES=40; MAX_LABEL=160; MAX_SHOWN=60; PASSWORD_MARK; DENIED_PACKAGES; fun denied(pkg): Boolean; fun build(pkg: String, root: ScreenNode, maxLines: Int = MAX_LINES, density: Float = 1f, app: AppScreen? = null): ScreenReading; fun format(lines: List<OutlineLine>): String }`
  - `interface AppScreen { val pkg: String; fun clean(items: List<OutlineLine>): List<OutlineLine> = items }` (in `ScreenReader.kt`; modules arrive in Task 3).

- [ ] **Step 1: Rename the test file and rewrite the format assertions for the new format.** Existing tests keep their intent; their expected strings change, e.g. `listsOnlyUsefulNodesNumberedFromOne` expects `"[1] (INPUT) Search\n[2] (BTN) Fastest\n- 12 min via NH48"`. Add these tests (nodes built with `bounds` in px, `density = 1f`):
  - `collapsesACardIntoOneItem`: clickable node with child texts "Mom", "9:45 AM", "Did you reach?" (bounds 0,100,1000,300) → `"[1] (CARD) Mom | 9:45 AM | Did you reach?"`, one line in `text`, `parts == listOf("Mom","9:45 AM","Did you reach?")`.
  - `childControlsStayTheirOwnItems`: inside a card, a 20 × 20 px clickable "More options" is dropped as tiny, and a 100 × 40 px clickable "Like" stays its own `(BTN) Like` (its text is not merged into the card).
  - `dropsTinyAndUnlabeledItems`: clickable 20 × 15 px "x" dropped; clickable 200 × 100 px with no text/desc/children dropped.
  - `sortsByRowThenLeft`: items at (left,top) (500,100), (0,105), (0,300) → order (0,105), (500,100), (0,300).
  - `densityScalesThresholds`: a 60 × 50 px button is kept at `density = 1f`, dropped at `density = 3.5f`.
  - `dedupesSameLabelInsideEarlierItem`: a BTN "Search" whose bounds sit inside an earlier "Search" item → one line.
  - `tagsInputsAndSwitches`: editable → `(INPUT)`, checkable clickable "Wi-Fi" checked → `"[n] (BTN) Wi-Fi (on)"`.
  - `nodesWithoutBoundsKeepTreeOrder`: no bounds anywhere → no filtering by size, tree order kept.
  - `appModuleCleansBeforeNumbering`: an `AppScreen` that drops lines labelled "Ad" → numbers stay 1..n with no gap.
  - Keep: `passwordFieldsAreMarkedAndTheirTextIsNeverShown`, `paymentAndSecurityAppsAreDeniedWithoutReadingAnything`, `capsLinesAndLabelLength`.

- [ ] **Step 2: Run, expect compile failure / FAIL.** `cd android && ./gradlew :app:testDebugUnitTest --tests '*ScreenReaderTest'`

- [ ] **Step 3: Implement `ScreenReader.build`.** Algorithm:
  1. Return `Denied` for denied packages (unchanged).
  2. Walk the tree. A node that is `clickable || editable || password` becomes one item: `parts` = distinct non-blank `text`/`desc` of the node and of every descendant that is not itself clickable/editable/password (newlines → spaces); recurse only into descendant controls, which become their own items. A checkable node (or the first checkable non-control descendant of a clickable) gives `(on)/(off)` as today. A non-control node with a label becomes a `TEXT` item. Scrollable-only nodes produce no item.
  3. Filter (only when `bounds != null`): width < 24·density or height < 18·density → drop; controls with empty `parts` (and not editable/password) → drop.
  4. Sort (only items with bounds; keep tree order otherwise): sort by `top`; start a new row when `top - rowTop > 10·density`; within a row sort by `left`.
  5. Dedupe: drop an item whose label equals the previous item's, or whose bounds lie inside an earlier item with the same label.
  6. Kind: editable/password → INPUT; tappable and (height > 64·density or `parts.size >= 2`) → CARD; tappable → BTN; else TEXT.
  7. `app?.clean(items)`, then number 1..n, cap at `maxLines`.
  8. `label = parts.joinToString(" | ").take(MAX_LABEL)`; `tapText` = all words of the item (as today's `wordsOn`); `name = label`; `tappable` = node or an ancestor clickable.
  
  `format`: numbered items `"[${id}] (${kind}) ${shown}${state}"` where `shown` is the label cut to `MAX_SHOWN` + "…", passwords show `(PASSWORD_MARK)`; TEXT that is not tappable shows `"- $shown"` with no number. `covered` is no longer used: drop the field and its uses.

- [ ] **Step 4: Rename all `ScreenOutline` references to `ScreenReader`** (files listed above). In `ScreenTask.kt` change the error text "Pick a button" → "Pick a BTN or CARD" and check its prompt strings for the old `button`/`input` words. Update `ScreenTaskTest` expected screens to the new format.

- [ ] **Step 5: Run all unit tests, expect PASS.** `cd android && ./gradlew :app:testDebugUnitTest`

- [ ] **Step 6: Commit.** `git commit -m "ScreenReader: typed, collapsed, sorted screen list"`

### Task 2: Bounds, view ids and the gesture tap on the phone

**Files:**
- Modify: `android/app/src/main/java/com/prajanova/agent/platform/accessibility/NovaAccessibilityService.kt` (`Bridge.toNode`, `Bridge.read`, `Bridge.tap`)
- Modify: `android/app/src/main/res/xml/` accessibility service XML (add `android:canPerformGestures="true"`)

**Interfaces:**
- Consumes: Task 1's `ScreenNode(bounds, viewId)` and `ScreenReader.build(..., density, app)`.
- Produces: `Bridge.read()` returns the new list for any app; `Bridge.tap(id)` taps with a gesture when `ACTION_CLICK` fails.

- [ ] **Step 1: `toNode` fills `bounds` (from `getBoundsInScreen`) and `viewId` (`viewIdResourceName`).**
- [ ] **Step 2: `read` passes `density = s.resources.displayMetrics.density` and `app = AppScreens.forPkg(pkg)`** (until Task 3 lands, pass `null`).
- [ ] **Step 3: `tap`:** after the climb, if `performAction(ACTION_CLICK)` returns false, dispatch a 50 ms `GestureDescription` stroke at the item's bounds centre and return whether `dispatchGesture` accepted it.
- [ ] **Step 4: Build and install.** `cd android && ./gradlew :app:installDebug`. Tell the owner the phone is in use. Re-enable NovaAgent's accessibility service if Android drops it after the capability change (memory note: allowed on the test phone via adb).
- [ ] **Step 5: Phone check.** With YouTube's results page open, run `read_screen` from NovaAgent chat ("what's on my screen"). Expected: video rows show as `(CARD) title | channel | …`, no avatar or ⋮ lines, at most 40 items. Do the same on Settings. Save the raw `adb shell uiautomator dump` of YouTube results, a YouTube watch page, the WhatsApp chat list, WhatsApp search results and a WhatsApp chat to the scratchpad (never the repo) for Task 3.
- [ ] **Step 6: Commit.** `git commit -m "Accessibility: bounds, view ids, gesture tap fallback"`

### Task 3: YouTube and WhatsApp screen modules

**Files:**
- Create: `android/app/src/main/java/com/prajanova/agent/host/phone/AppScreens.kt` (`object AppScreens { val ALL: List<AppScreen>; fun forPkg(pkg: String): AppScreen? }`)
- Create: `.../host/phone/YouTubeScreen.kt`, `.../host/phone/WhatsAppScreen.kt`
- Modify: `NovaAccessibilityService.kt` (`read` passes `AppScreens.forPkg(pkg)`)
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/YouTubeScreenTest.kt`, `WhatsAppScreenTest.kt`

**Interfaces:**
- Consumes: Task 1 `AppScreen`, `OutlineLine` (`parts`, `kind`, `node.viewId`).
- Produces:
  - `object YouTubeScreen : AppScreen { PKG = "com.google.android.youtube"; fun videos(r: ScreenReading.Outline): List<OutlineLine>; fun title(line: OutlineLine): String; fun isPlayer(r: ScreenReading.Outline): Boolean }`
  - `object WhatsAppScreen : AppScreen { PKG = "com.whatsapp"; SEARCH_ID; ENTRY_ID = "com.whatsapp:id/entry"; SEND_ID = "com.whatsapp:id/send"; HEADER_ID; fun byId(r, viewId: String): OutlineLine?; fun header(r): String?; fun messages(r): List<String>; fun pickChat(r, name: String): ChatPick; fun lastOutgoing(r): String? }`
  - `sealed interface ChatPick { data class One(val line: OutlineLine) ; data class Several(val names: List<String>) ; object None }`

- [ ] **Step 1: Write failing tests** with synthetic fixtures shaped like the Task 2 dumps (fake names only):
  - `YouTubeScreenTest.keepsVideoCardsAsTitleChannelViews`: a card whose desc is `"Tum Hi Ho - 4 minutes, 22 seconds - Go to channel - T-Series - 500M views - 10 years ago - play video"` → label `"Tum Hi Ho | T-Series | 500M views · 10 years ago"`, `title(line) == "Tum Hi Ho"`.
  - `dropsShortsAdsChipsAndMenus`: lines "Shorts", "Sponsored …", chip BTNs "All", "Music", "Action menu" are gone.
  - `isPlayerTrueOnWatchPage`: true when a line's `node.viewId` is `com.google.android.youtube:id/watch_player` (labelled "Video player"), false on results.
  - `WhatsAppScreenTest.chatListRowsAreNameTimeLastMessage`, `chatMessagesBecomeSenderLines` (bubbles with no sender text: left-side → `"Rahul: See you at 6 | 9:12"`, right-side → `"You: …"`; text and time given as two separate non-tappable nodes become one line), `groupBubblesUseTheNameInside`, `headerReadsChatName`.
  - `severalMatchesAsk`: results "Rahul", "Rahul Sharma" for name "rahul" → `One("Rahul")`; results "Rahul Sharma", "Rahul's birthday" → `Several(...)`; none → `None`.
  - `lastOutgoingMatchesTrimmedText`: last `You:` bubble `"I'll be late 🙏\nsorry"` matches sent text after whitespace normalisation.
- [ ] **Step 2: Run, expect FAIL.** `./gradlew :app:testDebugUnitTest --tests '*YouTubeScreenTest' --tests '*WhatsAppScreenTest'`
- [ ] **Step 3: Implement.** YouTube `clean` (from the S22 dumps, 2026-12-21): a video card is either one description `TITLE – DURATION –  – CHANNEL[, Official Artist Channel] - VIEWS - AGE[ - N products] – play video` (split on the en dash `" – "` first, then the channel part on `" - "`; never split the title on `" - "`) or child texts `title | channel | …`; drop durations, "Official Artist Channel", "N products", "play video", and the items "Go to channel …", "Subscribe to …", "View Channel", "Action menu", "Tap to watch live …", "Minimised player", "Replay video", "Close minimised player", and the bottom tabs Home/Shorts/Create/You; drop lines that are Shorts shelves, ads (Sponsored/Ad), chips and menus; relabel cards `title | channel | views · age`. WhatsApp `clean`: relabel chat rows as in the tests. Bubbles: if the Task 2 dump shows a bubble's text and time as separate non-tappable lines, join lines whose `node.bounds` lie inside the same bubble container into one. Sender by side: screen width = the largest `right` among the lines; a bubble whose centre is right of the middle is `You:`, left is the chat's name (1-to-1) or the sender name shown inside the bubble (groups). View ids for `SEARCH_ID`, `HEADER_ID` and the player come from the dumps. `pickChat`: exact (ignore case) first-part match among CARDs above the "Messages" section wins if exactly one; else a single partial match wins; else several → `Several`, zero → `None`.
- [ ] **Step 4: Wire `AppScreens.forPkg` into `Bridge.read`.** Run all unit tests, expect PASS.
- [ ] **Step 5: Phone check:** `read_screen` on YouTube results and a WhatsApp chat shows the cleaned lines.
- [ ] **Step 6: Commit.** `git commit -m "YouTube and WhatsApp screen modules"`

### Task 4: Tool specs and policy

**Files:**
- Modify: `core/crates/nova-brain/src/tool_specs.rs` (four specs after `screen_confirm`, matching Kotlin `ALL_TOOLS` order)
- Modify: `core/crates/nova-policy/src/lib.rs` (`TOOL_TABLE`, `decide`, tests)

**Interfaces:**
- Produces specs:
  - `search_youtube(query: str, required)`: "Search YouTube and list the top videos as 1. title | channel. Read them to the user and ask which to play, unless they already said."
  - `play_youtube(index: int, required)`: "Play one video by its number from the list search_youtube returned."
  - `read_whatsapp_chat(chat: str, required)`: "Open a WhatsApp chat with a person or group by name and read its last messages."
  - `send_whatsapp(chat: str, required; text: str, required)`: "Send a WhatsApp message to a person or group by name. The user confirms first."
- Table: `search_youtube` ReadsUserData, `play_youtube` Harmless, `read_whatsapp_chat` ReadsUserData, `send_whatsapp` Outward.

- [ ] **Step 1: Failing tests in `nova-policy`:** `play_youtube_runs_even_when_tainted` (`decide("play_youtube", ctx(true,false,Brain)) == Run`, same for Bubble and with `holds_attachment`); `search_and_read_taint` (`taints_turn` true for `search_youtube`, `read_whatsapp_chat`, false for `play_youtube`); `send_whatsapp_always_asks` (AskFirst clean and tainted, Brain and Bubble).
- [ ] **Step 2: Run, expect FAIL.** `cd core && cargo test -p nova-policy`
- [ ] **Step 3: Add the rows, and at the top of `decide` (after the table lookup) return `Run` for `play_youtube`,** with a one-line comment citing the owner decision of 2026-12-21 and that the tool only plays from its own list. Update the `decide` doc comment's exception list.
- [ ] **Step 4: Add the four specs.**
- [ ] **Step 5: Verify.** `cd core && cargo fmt --check && cargo clippy --all-targets -- -D warnings && cargo test`. Expected: all pass. Rebuild the Android bindings the usual way so `CoreHolder.spec` finds the new names.
- [ ] **Step 6: Commit.** `git commit -m "Policy and specs for YouTube and WhatsApp tools"`

### Task 5: YouTube tools

**Files:**
- Create: `android/app/src/main/java/com/prajanova/agent/host/phone/YouTubeTools.kt` (`SearchYouTube`, `PlayYouTube`, `object YouTubeResults`)
- Modify: `Screen.kt` (add `readWhenReady`), `ScreenTools.kt` (make `needAccessibility()` internal), `AllTools.kt` (append `SearchYouTube, PlayYouTube` after `ScreenConfirm`), `ToolTexts`
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/YouTubeToolsTest.kt`, `ScreenReaderTest.kt` (readWhenReady)

**Interfaces:**
- Consumes: Task 3 `YouTubeScreen`, Task 4 specs.
- Produces: `suspend fun ScreenControl.readWhenReady(pkg: String, timeoutMs: Long = 6_000, pollMs: Long = 300, until: ((ScreenReading.Outline) -> Boolean)? = null): ScreenReading.Outline?` (null on timeout). Without `until`: ready when `pkg` matches and two reads in a row have the same `text`. With `until`: ready the first read where `pkg` matches and `until` is true; screens that never stop changing (a playing video) must use `until`. `object YouTubeResults { @Volatile var query: String?; @Volatile var titles: List<String> }`.

- [ ] **Step 1: Failing tests** (fake `ScreenControl`, the pattern in `ScreenTaskTest.FakeApp`; fake `ToolEnv` as in `PhoneToolsExecutorTest`):
  - `readWhenReadyWaitsForTheAppAndAStableScreen`, `readWhenReadyGivesUpAfterTimeout`, `readWhenReadyWithUntilReturnsOnAChangingScreen` (every read has a new timer text; `until` true on the 2nd read → returns it, no timeout).
  - `searchListsTopFive`: screen with 7 video cards → result `"1. A | ch\n…\n5. E | ch"`, `YouTubeResults.titles.size == 5`.
  - `searchScrollsUntilFiveOrThreeScrolls`.
  - `badIndexOrNoListIsRefused`: no list → `Unavailable`; index 0 or 6 with 5 titles → `Unavailable` naming "1 to 5".
  - `playFindsCardByTitleNotPosition`: remembered title "C" now third on a re-read screen in a different order → taps the "C" card's id.
  - `playReopensSearchWhenYouTubeIsNotInFront`: front package NovaAgent → starts the results intent, then taps.
  - `playSaysItFailedWhenNoPlayerOpens`.
  - `needsAccessibility`: `NoScreen` → the accessibility step for both tools.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement.** Search: open `https://www.youtube.com/results?search_query=<encoded>` with `setPackage(YouTubeScreen.PKG)` and `FLAG_ACTIVITY_NEW_TASK`, `readWhenReady`, take `YouTubeScreen.videos`, scroll down up to 3 times while < 5 (only ~2 cards fit on the S22), store titles. Build each list line from `parts` (`title | channel`), never from the 60-char shown label, so long titles keep the channel. Play: validate index; if YouTube is not in front or the card is not on screen, reopen `YouTubeResults.query`; find the card whose `title()` equals the remembered title (scroll once if missing); `tap`; `readWhenReady(PKG, until = YouTubeScreen::isPlayer)` (the watch page's timer changes every second, so never wait for a stable screen there); a result → "Playing <title>", null → "I couldn't start <title>." Both return `Unavailable` when YouTube isn't installed.
- [ ] **Step 4: Run all unit tests, expect PASS.**
- [ ] **Step 5: Commit.** `git commit -m "search_youtube and play_youtube"`

### Task 6: WhatsApp tools

**Files:**
- Create: `android/app/src/main/java/com/prajanova/agent/host/phone/WhatsAppTools.kt` (`ReadWhatsAppChat`, `SendWhatsApp`, `suspend fun openWhatsAppChat(env: ToolEnv, name: String): ChatOpen`)
- Modify: `AllTools.kt` (append `ReadWhatsAppChat, SendWhatsApp`), `ToolTexts`
- Test: `android/app/src/test/java/com/prajanova/agent/host/phone/WhatsAppToolsTest.kt`

**Interfaces:**
- Consumes: Task 3 `WhatsAppScreen`, `ChatPick`; Task 5 `readWhenReady`.
- Produces: `sealed interface ChatOpen { data class Opened(val name: String, val screen: ScreenReading.Outline); data class Several(val names: List<String>); object NotFound; data class Failed(val why: String) }`.

- [ ] **Step 1: Failing tests** (fake screen that moves between chat list → search results → chat on taps/typing):
  - `opensChatThroughWhatsAppSearch`: taps SEARCH_ID, types the name into the INPUT, taps the matching card, checks the header → `Opened`.
  - `alreadyInTheChatSkipsSearch`.
  - `severalChatsAreListedForTheUser`: tool result `"Several WhatsApp chats match: 1. Rahul Sharma, 2. Rahul's birthday. Which one?"`, nothing else tapped.
  - `wrongHeaderStops`: header differs after the tap → `Failed`, no typing.
  - `readReturnsLastTenMessages`: 14 bubbles → `"Chat: Rahul\n"` + last 10 lines.
  - `sendCardShowsChatAndText`: `prepare` returns `Ready` whose description is `WhatsApp Rahul: "I'll be late"`; nothing touched before the run block.
  - `sendTypesIntoEntryAndTapsSendThenChecks`: after run, the entry got the text, SEND_ID was tapped, reply `"Sent to Rahul"`; when `lastOutgoing` doesn't match → `"I tapped Send but can't see the message in the chat yet."`
  - `sendWaitsForSendToReplaceTheMic`: before typing the screen has only the mic; Send appears on the read after typing → Send is tapped; Send never appears → `Failed`, nothing tapped.
  - `backPressesStopAtSearchAndNeverLeaveWhatsApp`: on the chat list already → no back press; a back press that lands on the launcher → one relaunch, then `Failed`.
  - `emptyTextIsRefused`, `whatsAppMissingIsUnavailable`, `needsAccessibility`.
- [ ] **Step 2: Run, expect FAIL.**
- [ ] **Step 3: Implement `openWhatsAppChat`:** `findApp("WhatsApp", …)` → launch → `readWhenReady(PKG)`; if `header` equals the name → `Opened`; if `byId(SEARCH_ID)` is already there, skip the back presses; otherwise press back at most 3 times, re-reading after each, and stop as soon as `SEARCH_ID` shows; if a read shows a package other than `WhatsAppScreen.PKG`, relaunch WhatsApp once and start over, and on a second time return `Failed`; tap it; type the name into the first INPUT; `readWhenReady`; `pickChat`; tap `One`; `readWhenReady`; header must match (ignore case) or `Failed`. Read: open, return `messages` (last 10). Send: `Ready(description)` and, in the run block, open the chat, `type` into `ENTRY_ID`, then `readWhenReady(PKG, timeoutMs = 2_000, until = { byId(it, SEND_ID) != null })` (Send only replaces the mic after text is in the box, and tap ids come from the latest read), `tap` that line, `readWhenReady`, compare `lastOutgoing`. No Send found → `Failed`, nothing tapped.
- [ ] **Step 4: Run all unit tests, expect PASS.**
- [ ] **Step 5: Commit.** `git commit -m "read_whatsapp_chat and send_whatsapp through WhatsApp search"`

### Task 7: Skills

**Files:**
- Modify: `core/skills/youtube/SKILL.md`, `core/skills/whatsapp/SKILL.md`, `core/skills/messaging/SKILL.md`, `core/skills/media/SKILL.md`
- Test: existing skill tests in `core/crates/nova-brain/src/skills.rs` (all shipped skills parse; body ≤ 1,200 chars)

- [ ] **Step 1: YouTube:** tools `search_youtube, play_youtube, media, open_link`; triggers add `play, song, songs, video, videos`. Steps: "play X"/"search X" → `search_youtube` with 2–5 words; if the user already picked ("play the first") → `play_youtube` with that number; otherwise read the list and ask "Which one should I play?"; a number or title in the next message → `play_youtube`; pause/resume/next → `media`; if the user just says "play" with no song or video name, call `media` (play) to resume, not `search_youtube`; a pasted youtube link → `open_link`. Never tap Subscribe, Join, Buy or sign-in.
- [ ] **Step 2: Media:** remove `play`, `song`, `songs`, `track`, `tracks` from triggers (YouTube owns "play X"); keep pause/next/previous/resume.
- [ ] **Step 3: WhatsApp:** tools `read_whatsapp_chat, send_whatsapp, read_notifications, reply_notification, open_app`; no `open_link`, no `wa.me`, no asking for numbers. To send: `read_whatsapp_chat`, write a message in the user's words that fits the chat, then `send_whatsapp`; if several chats match, ask which; groups work by name. Never say sent unless the tool says so. Summarise and suggest (owner, 2026-12-21): "summarise my chat with X" / "what did X say" → `read_whatsapp_chat`, then reply with a 1–3 line summary of what was talked about and one suggested reply in the user's voice, and ask "Send it?"; on yes → `send_whatsapp` with that text (confirm card as usual). Never send a suggestion without that yes and the card.
- [ ] **Step 4: Messaging:** add `read_whatsapp_chat, send_whatsapp` to tools; new step: "If the user did not name an app, ask: WhatsApp or text message?".
- [ ] **Step 5: Verify.** `cd core && cargo test -p nova-brain`. Expected: PASS (skills parse, under the size cap).
- [ ] **Step 6: Commit.** `git commit -m "Skills: YouTube search-and-pick, WhatsApp read-and-send, ask which app"`

### Task 8: End-to-end on the phone

- [ ] **Step 1:** Tell the owner the phone is in use. `cd android && ./gradlew :app:installDebug`.
- [ ] **Step 2: YouTube, chat:** type "play arijit songs" → a numbered list of 5 and "Which one should I play?" → type "two" → video 2 plays, no confirm card.
- [ ] **Step 2b:** pause the video, say/type "play" → it resumes, no new search.
- [ ] **Step 3: YouTube, bubble:** from another app, say "play lofi beats" → list spoken → say "the first one" → it plays.
- [ ] **Step 4: YouTube, changed screen:** after the list, scroll YouTube yourself, then "three" → the right video plays.
- [ ] **Step 5: WhatsApp:** "message Rahul on WhatsApp that I'll be late" (a test contact) → chat opens via search, messages read, confirm card shows the text → tap ✗. Repeat with a group name → card → ✗. Say "message Rahul" with no app → "WhatsApp or text message?".
- [ ] **Step 5b: Summarise:** "summarise my WhatsApp chat with +91 94247 86497" → short summary + suggested reply + "Send it?" → say yes → confirm card (owner allows ✓ for this test number only).
- [ ] **Step 6:** `read_screen` on Settings and one more app: clean list, no regressions in `use_app` (e.g. "in Settings, open Display").
- [ ] **Step 7:** Tell the owner the phone is free. Report results; fix and re-run any failing step before calling it done.
