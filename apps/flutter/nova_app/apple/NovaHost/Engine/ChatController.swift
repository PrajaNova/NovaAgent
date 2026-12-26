import Foundation

/// The one chat: its thread of turns, the running turn on the Rust turn loop (`TurnBrain.runTurn`) with streamed
/// tokens, its confirm card and taint, and chat history in `ChatsStore`. The Apple counterpart of Android's
/// `ChatViewModel` + `ToolCardQueue`; NovaHost's `chat.*` methods drive it and `chat.state` watches it.
@MainActor
final class ChatController {
    static let maxReplyTokens: Int32 = 256
    static let minFreeTokens: Int32 = 400
    static let hostedContextTokens: Int32 = 32_000
    /// Taps on a card count only this long after it showed (Android `PERMISSION_ARM_MS`).
    static let armMs: Int64 = 600
    static let cancelledText = "Cancelled by user."

    /// A confirm card waiting in a running turn.
    struct ToolCard {
        let seq: Int
        let request: PendingConfirm
        let shownAtMs: Int64
        let alwaysLabel: String?

        var cardId: String { "stream-confirm:\(request.turnId):\(seq)" }
    }

    struct Failure {
        let message: String
        let retryable: Bool
        let action: String?
    }

    struct Turn {
        let id: Int64
        let input: String
        var attachmentName: String?
        var text = ""
        var status: String?
        var running = false
        var tainted = false
        var fromFile = false
        var stats: ReplyStats?
        var skillId: String?
        var failed: Failure?
        var stepLabels: [String] = []
        var toolCard: ToolCard?
    }

    private unowned let engine: NovaEngine
    let specs: [ToolSpec]
    let skills: [Skill]

    private(set) var chatId: String?
    private(set) var chatBrain = "phone"
    private(set) var chatSkillId: String?
    private(set) var query = ""
    private(set) var turns: [Turn] = []
    private(set) var attaching = false
    private(set) var attachError: String?
    private(set) var attachment: Attachment?
    private(set) var attachmentIsNew = false

    /// Bumped on every change of the thread or header; `chat.state` re-encodes on each.
    let changes = HostSubject(0)
    let inputResets = HostSubject(0)
    let chats = HostSubject<[[String: Any]]>([])
    let openModels = HostEvents()

    private var turnCounter: Int64 = 0
    private var cardCounter = 0
    private var activeTurnId: Int64?
    private var activeHandle: TurnHandle?
    private var activeCancelFlag = CancelFlag()
    private var activeAttachmentCancel: CancelToken?
    private var attachTask: Task<Void, Never>?
    private var attachmentTurns: [Int64: Attachment] = [:]
    /// Typed chat turns of this chat; a retry keeps the chat's skill.
    private var typedTurns: Set<Int64> = []

    init(engine: NovaEngine) {
        self.engine = engine
        let macSpecs = MacTools.specs(from: engine.core)
        self.specs = macSpecs
        self.skills = MacTools.loadSkills(core: engine.core, knownTools: Set(macSpecs.map(\.name)))
        refreshChats()
    }

    private func changed() { changes.send(changes.value + 1) }

    var isRunning: Bool { activeTurnId != nil }

    // MARK: Chat list

    func refreshChats() {
        chats.send(((try? engine.chatsStore?.allChats()) ?? []).map(Self.chatEntry))
    }

    func search(_ q: String) -> [[String: Any]] {
        let trimmed = q.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let store = engine.chatsStore else { return [] }
        let found = trimmed.isEmpty ? (try? store.allChats()) : (try? store.search(q: trimmed))
        return (found ?? []).map(Self.chatEntry)
    }

    static func chatEntry(_ c: ChatRecord) -> [String: Any] {
        ["id": c.id, "title": c.title, "updatedAt": c.updatedAt, "brain": c.brain == "hosted" ? "hosted" : "phone"]
    }

    // MARK: Attachments

    func attach(_ item: PickedItem) {
        attachTask?.cancel()
        attaching = true
        attachError = nil
        changed()
        let store = engine.attachments
        attachTask = Task { @MainActor [weak self] in
            let result: AttachResult = await Task.detached {
                switch item {
                case .url(let url, let suggestedName):
                    return store.importFile(url: url, suggestedName: suggestedName)
                case .imageData(let data, let name):
                    return store.importImageData(data, name: name)
                case .cancelled:
                    return .failed("")
                }
            }.value
            guard let self, !Task.isCancelled else {
                if case .ok(let unused) = result { store.delete(unused) }
                return
            }
            switch result {
            case .ok(let file):
                self.dropAttachment()
                self.attachment = file
                self.attachmentIsNew = true
                self.attaching = false
                self.attachError = nil
            case .failed(let message):
                self.attaching = false
                self.attachError = message.nonEmpty
            }
            self.changed()
        }
    }

    func removeAttachment() {
        attachTask?.cancel()
        attachTask = nil
        dropAttachment()
        changed()
    }

    func summariseAttachment() {
        _ = submit("")
    }

    private func dropAttachment() {
        let old = attachment
        attachment = nil
        attachmentIsNew = false
        attaching = false
        attachError = nil
        guard let old else { return }
        if let id = activeTurnId, attachmentTurns[id] == old {
            cancelActive()
        }
        engine.attachments.delete(old)
    }

    // MARK: Methods

    func setQuery(_ text: String) {
        guard text != query else { return }
        query = text
        changed()
    }

    private func resolvePickedSkill(_ id: String?) -> Skill? {
        guard let id else { return nil }
        return skills.first { $0.id == id && $0.pickable }
    }

    var chatSkill: Skill? { resolvePickedSkill(chatSkillId) }

    /// Starts a turn with `text` (or the query). Returns its id, or nil when there's nothing to send or a turn runs.
    func submit(_ text: String?, fromVoice: Bool = false) -> Int64? {
        guard !isRunning else { return nil }
        let raw = (text ?? query).trimmingCharacters(in: .whitespacesAndNewlines)
        let isNew = attachment != nil && attachmentIsNew
        let input = raw.isEmpty ? (isNew ? engine.core.promptsAttachmentDefaultAsk() : "") : raw
        guard !input.isEmpty else { return nil }
        let attached = attachment
        query = ""
        attachmentIsNew = false
        attachError = nil
        inputResets.send(inputResets.value + 1)
        let history = attached != nil ? historyAbout(attached!, before: turns.count) : historyTurns(before: turns.count)
        return startTurn(
            input: input,
            history: history,
            attachment: attached,
            attachmentName: isNew ? attached?.name : nil,
            typed: !fromVoice
        )
    }

    func newChat() {
        cancelActive()
        removeAttachment()
        attachmentTurns.removeAll()
        typedTurns.removeAll()
        chatId = nil
        chatBrain = "phone"
        chatSkillId = nil
        turns = []
        changed()
    }

    func open(_ id: String) {
        guard id != chatId else { return }
        cancelActive()
        removeAttachment()
        attachmentTurns.removeAll()
        typedTurns.removeAll()
        chatId = id
        turns = []
        let records = (try? engine.chatsStore?.messages(chatId: id)) ?? []
        let savedChat = ((try? engine.chatsStore?.allChats()) ?? []).first { $0.id == id }
        chatBrain = savedChat?.brain == "hosted" ? "hosted" : "phone"
        chatSkillId = savedChat?.skill
        var pendingUser: (text: String, attachment: String?)?
        for record in records {
            if record.fromUser {
                if let user = pendingUser { appendLoaded(input: user.text, attachmentName: user.attachment, reply: nil) }
                pendingUser = (record.text, record.attachment)
            } else {
                appendLoaded(input: pendingUser?.text ?? "", attachmentName: pendingUser?.attachment, reply: record)
                pendingUser = nil
            }
        }
        if let user = pendingUser { appendLoaded(input: user.text, attachmentName: user.attachment, reply: nil) }
        changed()
    }

    private func appendLoaded(input: String, attachmentName: String?, reply: MessageRecord?) {
        turnCounter += 1
        var turn = Turn(id: turnCounter, input: input, attachmentName: attachmentName)
        turn.text = reply?.text ?? ""
        turn.tainted = reply?.tainted ?? false
        turn.fromFile = reply?.fromFile ?? false
        turn.stats = reply?.stats
        turn.skillId = reply?.skillId
        turns.append(turn)
    }

    func delete(_ id: String?) {
        let target = id ?? chatId
        if target == nil || target == chatId {
            cancelActive()
            removeAttachment()
            attachmentTurns.removeAll()
            typedTurns.removeAll()
            chatId = nil
            chatSkillId = nil
            turns = []
            changed()
        }
        if let target { _ = try? engine.chatsStore?.deleteChat(id: target) }
        refreshChats()
    }

    func setBrain(_ brain: String) {
        chatBrain = brain == "hosted" ? "hosted" : "phone"
        if let id = chatId { try? engine.chatsStore?.setChatBrain(id: id, brain: chatBrain) }
        changed()
        refreshChats()
    }

    func setSkill(_ id: String?) {
        let trimmed = id?.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalized = (trimmed?.isEmpty == false) ? trimmed : nil
        chatSkillId = normalized
        if let id = chatId { try? engine.chatsStore?.setChatSkill(id: id, skill: normalized) }
        changed()
        refreshChats()
    }

    /// ✗ on a card (declines it; the turn goes on), or Stop on a running turn.
    func cancelCard(turnId: Int64) {
        guard let idx = turns.firstIndex(where: { $0.id == turnId }) else { return }
        if let card = turns[idx].toolCard {
            guard activeTurnId == turnId, permissionClockMs() - card.shownAtMs >= Self.armMs else { return }
            turns[idx].toolCard = nil
            card.request.resolve(.decline)
            changed()
        } else if turns[idx].running {
            cancelActive()
        }
    }

    enum Refusal: String { case NOT_ACTIONABLE, STALE_CARD, WRONG_KIND, NOT_ARMED }

    /// ✓ once or ✓✓ always on the visible confirm card. "always" saves the exact call first when nova-policy allows.
    func confirm(turnId: Int64, cardId: String, choice: String) -> [String: Any] {
        guard activeTurnId == turnId,
              let idx = turns.firstIndex(where: { $0.id == turnId }),
              turns[idx].running
        else { return ["accepted": false, "reason": Refusal.NOT_ACTIONABLE.rawValue] }
        guard let card = turns[idx].toolCard else {
            return ["accepted": false, "reason": Refusal.NOT_ACTIONABLE.rawValue]
        }
        if card.cardId != cardId {
            let kind = cardId.split(separator: ":").first.map(String.init) ?? ""
            let reason: Refusal = kind == "stream-confirm" || kind == "confirm" ? .STALE_CARD : .WRONG_KIND
            return ["accepted": false, "reason": reason.rawValue]
        }
        guard permissionClockMs() - card.shownAtMs >= Self.armMs else {
            return ["accepted": false, "reason": Refusal.NOT_ARMED.rawValue]
        }
        var saved = false
        if choice == "always", let store = engine.allowListStore {
            // nova-policy decides what may be saved (never deletes); a call it refuses just runs once.
            saved = ((try? store.allowListAdd(call: card.request.call, createdAt: nowMs())) ?? nil) != nil
        }
        turns[idx].toolCard = nil
        card.request.resolve(.allow)
        changed()
        return ["accepted": true, "saved": saved]
    }

    func retry(turnId: Int64) {
        guard !isRunning, let idx = turns.firstIndex(where: { $0.id == turnId }), turns[idx].failed != nil else { return }
        let input = turns[idx].input
        let attached = attachmentTurns[turnId]
        let attachmentName = turns[idx].attachmentName
        let history = attached != nil ? historyAbout(attached!, before: idx) : historyTurns(before: idx)
        let isTyped = typedTurns.contains(turnId)
        turns.remove(at: idx)
        _ = startTurn(
            input: input,
            history: history,
            at: idx,
            attachment: attached,
            attachmentName: attachmentName,
            typed: isTyped
        )
    }

    func failureAction(_ action: String) throws {
        switch action {
        case "OPEN_PHONE_BRAIN_SETTINGS": openModels.send([:])
        case "USE_DEFAULT_MODEL": engine.models.use(id: BuiltInModels.default.id)
        default: throw HostError.badArgs("Unknown action")
        }
    }

    // MARK: Turns

    private func historyAbout(_ attachment: Attachment, before index: Int) -> [ChatTurn] {
        var out: [ChatTurn] = []
        for turn in turns.prefix(index) where turn.failed == nil && attachmentTurns[turn.id] == attachment {
            out.append(ChatTurn(fromUser: true, text: turn.input, tainted: false, fromFile: false))
            let reply = turn.text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !reply.isEmpty {
                out.append(ChatTurn(fromUser: false, text: turn.text, tainted: turn.tainted, fromFile: turn.fromFile))
            }
        }
        return out
    }

    private func historyTurns(before index: Int) -> [ChatTurn] {
        var out: [ChatTurn] = []
        for turn in turns.prefix(index) where turn.failed == nil {
            out.append(ChatTurn(fromUser: true, text: turn.input, tainted: false, fromFile: false))
            let reply = turn.text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !reply.isEmpty {
                out.append(ChatTurn(fromUser: false, text: turn.text, tainted: turn.tainted, fromFile: turn.fromFile))
            }
        }
        return out
    }

    private func startTurn(
        input: String,
        history: [ChatTurn],
        at index: Int? = nil,
        attachment attached: Attachment? = nil,
        attachmentName: String? = nil,
        typed: Bool = true
    ) -> Int64 {
        if chatId == nil { chatId = UUID().uuidString }
        turnCounter += 1
        let turnId = turnCounter
        if typed { typedTurns.insert(turnId) }
        let pickedSkill = (typed && attached == nil) ? resolvePickedSkill(chatSkillId)?.id : nil
        var turn = Turn(id: turnId, input: input, attachmentName: attachmentName)
        turn.running = true
        turn.fromFile = attached != nil
        turn.skillId = pickedSkill
        if let attached { attachmentTurns[turnId] = attached }
        if let index { turns.insert(turn, at: min(index, turns.count)) } else { turns.append(turn) }
        activeTurnId = turnId
        changed()

        let cancelFlag = CancelFlag()
        activeCancelFlag = cancelFlag

        if let attached {
            let cancelToken = CancelToken()
            activeAttachmentCancel = cancelToken
            activeHandle = nil
            let models = engine.models
            let llmOptions = models.loadOptions(for: models.activeModel)
            engine.modelSlot.setLoadOptions(opts: llmOptions)
            let isReady: Bool
            if case .ready = models.slotState { isReady = true } else { isReady = false }
            let coreRef = engine.core
            let storeRef = engine.attachments
            let slotRef = engine.modelSlot
            let turnRunner = engine.attachmentTurn
            let window = Int(llmOptions.contextTokens)
            let thread = Thread { [weak self] in
                turnRunner.run(
                    attachment: attached,
                    input: input,
                    history: history,
                    window: window,
                    core: coreRef,
                    store: storeRef,
                    slot: slotRef,
                    isReady: isReady,
                    cancelToken: cancelToken,
                    isCancelled: { cancelFlag.isCancelled },
                    emit: { [weak self] event in
                        Task { @MainActor in self?.handle(event, turnId: turnId, cancelFlag: cancelFlag) }
                    }
                )
                Task { @MainActor [weak self] in self?.finish(turnId, failed: nil, cancelFlag: cancelFlag) }
            }
            thread.name = "nova-attach-\(turnId)"
            thread.stackSize = 8 << 20
            thread.start()
            return turnId
        }

        activeAttachmentCancel = nil
        let handle = TurnHandle(slot: engine.modelSlot)
        activeHandle = handle

        let hosted: FfiHostedConfig?
        if chatBrain == "hosted" {
            guard let config = engine.hostedConfig() else {
                finish(turnId, failed: Failure(
                    message: "Set up a hosted model first.",
                    retryable: false,
                    action: "OPEN_PHONE_BRAIN_SETTINGS"
                ))
                return turnId
            }
            hosted = config
        } else {
            hosted = nil
        }
        let models = engine.models
        let active = models.activeModel
        let llmOptions = hosted != nil
            ? LlmOptions(contextTokens: Self.hostedContextTokens, temperature: 0.7, thinkingTokens: 0, cpuOnly: false)
            : models.loadOptions(for: active)
        let modelId = hosted?.model ?? active.id
        if hosted == nil { engine.modelSlot.setLoadOptions(opts: llmOptions) }

        let engineRef = engine
        let env = MacToolEnv(
            core: engine.core,
            net: engine.net,
            notesStore: engine.notesStore,
            memoryStore: engine.memoryStore,
            tasksStore: engine.tasksStore,
            skills: skills,
            braveToken: { Keychain.get(Keychain.braveTokenKey) ?? "" },
            onDataChanged: { kind in Task { @MainActor in engineRef.dataChanged(kind) } },
            onTaskScheduled: { task in Task { @MainActor in engineRef.armTimer(for: task) } },
            onTaskUpdated: { task, resetBaseline in Task { @MainActor in engineRef.rules.scheduleUpdated(task, resetBaseline: resetBaseline) } },
            onTaskDeleted: { id in Task { @MainActor in engineRef.rules.scheduleDeleted(id) } }
        )

        let host = MacHost(
            env: env,
            options: llmOptions,
            modelId: modelId,
            onConfirmRequest: { [weak self] turnId, request in
                Task { @MainActor in
                    // Stop (or a closed chat) before the card appeared: answer No instead of waiting.
                    guard let self, !cancelFlag.isCancelled else {
                        request.resolve(.decline)
                        return
                    }
                    self.showCard(turnId: turnId, request: request)
                }
            },
            onConfirmFinished: { [weak self] id in
                Task { @MainActor in self?.cardFinished(turnId: turnId, requestId: id) }
            },
            isCancelled: { cancelFlag.isCancelled }
        )

        let listener = ChatTurnListener { [weak self] event in
            Task { @MainActor in self?.handle(event, turnId: turnId, cancelFlag: cancelFlag) }
        }

        let config = TurnConfig(
            maxTokens: Self.maxReplyTokens,
            minFreeTokens: Self.minFreeTokens,
            specs: specs,
            skills: skills,
            learns: true,
            frontApp: nil,
            allowList: (try? engine.allowListStore?.allowListKeys()) ?? [],
            pickedSkill: pickedSkill
        )
        let brainRef = engine.brain
        let slotRef = engine.modelSlot
        let tracesRef = engine.tracesStore

        // A dedicated thread: runTurn blocks while it waits for tools and confirm cards.
        let thread = Thread { [weak self] in
            brainRef.runTurn(
                turnId: turnId,
                input: input,
                history: history,
                config: config,
                host: host,
                slot: slotRef,
                hosted: hosted,
                source: .brain,
                listener: listener,
                handle: handle,
                traces: tracesRef
            )
            Task { @MainActor [weak self] in self?.finish(turnId, failed: nil, cancelFlag: cancelFlag) }
        }
        thread.name = "nova-turn-\(turnId)"
        thread.stackSize = 8 << 20
        thread.start()
        return turnId
    }

    private func showCard(turnId: Int64, request: PendingConfirm) {
        guard let idx = turns.firstIndex(where: { $0.id == turnId }), turns[idx].running else {
            request.resolve(.decline)
            return
        }
        cardCounter += 1
        let core = engine.core
        let always = core.canAlwaysAllow(call: request.call) ? core.allowEntry(call: request.call)?.label : nil
        request.turnId = turnId
        turns[idx].toolCard = ToolCard(seq: cardCounter, request: request, shownAtMs: permissionClockMs(), alwaysLabel: always)
        changed()
    }

    private func cardFinished(turnId: Int64, requestId: UUID) {
        guard let idx = turns.firstIndex(where: { $0.id == turnId }),
              turns[idx].toolCard?.request.id == requestId
        else { return }
        turns[idx].toolCard = nil
        changed()
    }

    private func handle(_ event: TurnEvent, turnId: Int64, cancelFlag: CancelFlag) {
        guard !cancelFlag.isCancelled, let idx = turns.firstIndex(where: { $0.id == turnId }) else { return }
        switch event {
        case .status(let text):
            turns[idx].status = text
            let label = text.trimmingCharacters(in: .whitespacesAndNewlines)
            if !label.isEmpty, turns[idx].stepLabels.last != label { turns[idx].stepLabels.append(label) }
        case .textDelta(let text):
            turns[idx].text += text
        case .replyTainted:
            turns[idx].tainted = true
        case .stats(let stats):
            turns[idx].stats = stats
        case .done:
            finish(turnId, failed: nil, cancelFlag: cancelFlag)
            return
        case .failed(let message, let retryable, let action):
            turns[idx].stats = nil
            let actionName: String?
            switch action {
            case .openPhoneBrainSettings: actionName = "OPEN_PHONE_BRAIN_SETTINGS"
            case .useDefaultModel: actionName = "USE_DEFAULT_MODEL"
            case nil: actionName = nil
            }
            finish(turnId, failed: Failure(message: message, retryable: retryable, action: actionName), cancelFlag: cancelFlag)
            return
        }
        changed()
    }

    private func finish(_ turnId: Int64, failed: Failure?, cancelFlag: CancelFlag? = nil) {
        if let cancelFlag, activeCancelFlag !== cancelFlag { return }
        guard let idx = turns.firstIndex(where: { $0.id == turnId }) else { return }
        let wasRunning = turns[idx].running
        turns[idx].running = false
        turns[idx].status = nil
        turns[idx].toolCard?.request.resolve(.decline)
        turns[idx].toolCard = nil
        if let failed, turns[idx].failed == nil { turns[idx].failed = failed }
        if activeTurnId == turnId {
            activeTurnId = nil
            activeHandle = nil
            activeAttachmentCancel = nil
        }
        if wasRunning {
            changed()
            persist()
        }
    }

    /// Stops the running turn (Stop, a new or other chat).
    private func cancelActive() {
        guard let turnId = activeTurnId else { return }
        activeCancelFlag.cancel()
        activeHandle?.cancel()
        activeAttachmentCancel?.cancel()
        if let idx = turns.firstIndex(where: { $0.id == turnId }) {
            turns[idx].toolCard?.request.resolve(.decline)
            turns[idx].toolCard = nil
            if turns[idx].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                turns[idx].text = Self.cancelledText
            }
        }
        activeTurnId = nil
        finishCancelled(turnId)
    }

    private func finishCancelled(_ turnId: Int64) {
        guard let idx = turns.firstIndex(where: { $0.id == turnId }) else { return }
        turns[idx].running = false
        turns[idx].status = nil
        activeHandle = nil
        activeAttachmentCancel = nil
        changed()
        persist()
    }

    private func persist() {
        guard let store = engine.chatsStore, let chatId else { return }
        var records: [MessageRecord] = []
        for turn in turns where !turn.running && turn.failed == nil {
            records.append(MessageRecord(
                chatId: chatId, position: Int32(records.count), fromUser: true, text: turn.input,
                attachment: turn.attachmentName, fromFile: false, tainted: false, thinking: nil, stats: nil, skillId: nil
            ))
            if !turn.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                records.append(MessageRecord(
                    chatId: chatId, position: Int32(records.count), fromUser: false, text: turn.text,
                    attachment: nil, fromFile: turn.fromFile, tainted: turn.tainted, thinking: nil, stats: turn.stats, skillId: turn.skillId
                ))
            }
        }
        guard !records.isEmpty else { return }
        let firstUser = turns.first?.input ?? "New chat"
        let title = String(firstUser.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
        let chat = ChatRecord(id: chatId, title: title.isEmpty ? "New chat" : title, updatedAt: nowMs(), brain: chatBrain, skill: chatSkillId)
        try? store.saveChat(chat: chat, messages: records)
        refreshChats()
    }

    // MARK: Encoding (apps/flutter/SPEC.md "Payloads", Android `HostCodec`)

    var actionableTurnId: Int64? { activeTurnId }

    func header() -> [String: Any] {
        let skill: Any = chatSkill.map {
            ["id": $0.id, "name": $0.name, "hint": $0.hint as Any? ?? NSNull()] as [String: Any]
        } ?? NSNull()
        return [
            "chatId": chatId as Any? ?? NSNull(),
            "chatBrain": chatBrain,
            "skill": skill,
            "actionableTurnId": activeTurnId.map { $0 as Any } ?? NSNull(),
            "toolCardPending": turns.contains { $0.toolCard != nil },
            "phoneBrainNudge": false,
            "query": query,
            "attaching": attaching,
            "attachError": attachError as Any? ?? NSNull(),
            "attachment": attachment?.toMap() as Any? ?? NSNull(),
            "attachmentIsNew": attachmentIsNew,
        ]
    }

    /// Every item, keyed `user:<turnId>` / `agent:<turnId>`, in order.
    func items() -> [(key: String, value: [String: Any])] {
        var out: [(String, [String: Any])] = []
        for turn in turns {
            let userKey = "user:\(turn.id)"
            out.append((userKey, ["type": "user", "key": userKey, "turnId": turn.id, "text": turn.input, "attachment": turn.attachmentName as Any? ?? NSNull()]))
            let agentKey = "agent:\(turn.id)"
            out.append((agentKey, ["type": "agent", "key": agentKey, "turnId": turn.id, "card": streamCard(turn)]))
        }
        return out
    }

    private func streamCard(_ t: Turn) -> [String: Any] {
        var card: [String: Any] = [
            "type": "stream",
            "input": t.input,
            "text": t.text,
            "status": t.status as Any? ?? NSNull(),
            "running": t.running,
            "tainted": t.tainted,
            "fromFile": t.fromFile,
            "moreOnScreen": false,
            "queuedTools": 0,
            "steps": steps(t),
            "toolCard": NSNull(),
            "toolCardShownAtMs": t.toolCard?.shownAtMs ?? 0,
            "failed": NSNull(),
            "media": [Any](),
            "stats": NSNull(),
            "skillId": t.skillId as Any? ?? NSNull(),
        ]
        if let tc = t.toolCard { card["toolCard"] = confirmCard(tc) }
        if let f = t.failed {
            card["failed"] = ["message": f.message, "retryable": f.retryable, "action": f.action as Any? ?? NSNull()]
        }
        if let s = t.stats {
            card["stats"] = [
                "rounds": Int64(s.rounds), "promptTokens": Int64(s.promptTokens), "reusedTokens": Int64(s.reusedTokens),
                "outTokens": Int64(s.outTokens), "prefillMs": Int64(s.prefillMs), "decodeMs": Int64(s.decodeMs),
            ]
        }
        return card
    }

    /// Android `StepTracker.stepsFor`: earlier status lines done, the latest running, the card's action running.
    private func steps(_ t: Turn) -> [[String: Any]] {
        var out: [[String: Any]] = []
        for (i, label) in t.stepLabels.enumerated() {
            let running = t.running && t.toolCard == nil && i == t.stepLabels.count - 1
            out.append(["label": label, "state": running ? "running" : "done"])
        }
        if t.running, let tc = t.toolCard {
            out.append(["label": tc.request.description, "state": "running"])
        }
        return out
    }

    private func confirmCard(_ tc: ToolCard) -> [String: Any] {
        let label = Self.confirmLabel(tc.request.call)
        return [
            "type": "confirm",
            "id": tc.cardId,
            "title": tc.request.description,
            "lines": tc.request.args.map { "\($0.key): \($0.value)" },
            "verb": label.verb,
            "target": label.target as Any? ?? NSNull(),
            "alwaysLabel": tc.alwaysLabel as Any? ?? NSNull(),
            "danger": label.danger,
            "cancelPrimary": label.danger,
            "voiceConfirmable": false,
            "shownAtMs": tc.shownAtMs,
        ]
    }

    private static let targetKeys = ["who", "to", "contact", "name", "rule", "app", "button", "number", "destination", "setting", "title", "path", "query"]

    /// Android `HostCodec.confirmLabel`: the verb, target and danger of the action a confirm card approves.
    static func confirmLabel(_ call: ToolCall) -> (verb: String, target: String?, danger: Bool) {
        let action = call.args["action"] ?? ""
        let key = action.isEmpty ? call.tool : "\(call.tool).\(action)"
        let danger = call.tool.hasPrefix("delete") || call.tool == "forget" || action == "delete"
        let verb: String
        if danger && call.tool == "forget" { verb = "Forget" }
        else if danger { verb = "Delete" }
        else if call.tool == "navigate" || call.tool == "compare_routes" { verb = "Open directions" }
        else if call.tool == "use_app" || call.tool == "screen_confirm" { verb = "Tap" }
        else if call.tool == "phone_call" { verb = "Call" }
        else if call.tool == "toggle" { verb = "Switch" }
        else if call.tool == "schedule_task" { verb = "Save rule" }
        else if call.tool == "change_rule" { verb = "Change rule" }
        else if call.tool == "youtube" { verb = "Play" }
        else if call.tool == "message" || call.tool == "send_email" || call.tool == "notifications"
            || key.hasPrefix("whatsapp") || key == "notifications.reply" { verb = "Send" }
        else { verb = "Allow" }
        let target = targetKeys.lazy.compactMap { k in
            call.args[k]?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty
        }.first
        return (verb, target, danger)
    }
}

/// Events with no current value (`nav.openModels`): a watcher only sees what happens after it watches.
@MainActor
final class HostEvents {
    private var listeners: [Int: (Any?) -> Void] = [:]
    private var nextId = 0

    func send(_ value: Any?) {
        for listener in listeners.values { listener(value) }
    }

    func topic() -> HostTopic {
        { _, emit in
            let id = self.nextId
            self.nextId += 1
            self.listeners[id] = emit
            return HostCancel { [weak self] in
                MainActor.assumeIsolated { _ = self?.listeners.removeValue(forKey: id) }
            }
        }
    }
}

final class CancelFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }
}

private final class ChatTurnListener: TurnListener, @unchecked Sendable {
    private let handler: @Sendable (TurnEvent) -> Void

    init(handler: @escaping @Sendable (TurnEvent) -> Void) {
        self.handler = handler
    }

    func onEvent(event: TurnEvent) {
        handler(event)
    }
}
