import Foundation
import NovaCore
import Observation

struct DisplayMessage: Identifiable, Equatable, Sendable {
    let id: UUID
    let fromUser: Bool
    var text: String
    var tainted: Bool
    var fromFile: Bool
    var isStreaming: Bool
    var stats: ReplyStats?

    init(
        id: UUID = UUID(),
        fromUser: Bool,
        text: String,
        tainted: Bool = false,
        fromFile: Bool = false,
        isStreaming: Bool = false,
        stats: ReplyStats? = nil
    ) {
        self.id = id
        self.fromUser = fromUser
        self.text = text
        self.tainted = tainted
        self.fromFile = fromFile
        self.isStreaming = isStreaming
        self.stats = stats
    }
}

struct ChatErrorState: Equatable, Sendable {
    let message: String
    let retryable: Bool
    let retryInput: String
}

@MainActor
@Observable
final class ChatViewModel {
    static let maxReplyTokens: Int32 = 256
    static let minFreeTokens: Int32 = 400

    let core: Core
    let brain: TurnBrain
    let net: NetClient
    let modelSlot: ModelSlot
    let chatsStore: ChatsStore?
    let notesStore: NotesStore?
    let memoryStore: MemoryStore?
    let tasksStore: TasksStore?
    let tracesStore: TracesStore?
    let modelsViewModel: ModelsViewModel
    let hostedConfigProvider: @MainActor () -> FfiHostedConfig?
    var onDataChanged: @Sendable (MacDataKind) -> Void
    var onTaskScheduled: @Sendable (TaskRecord) -> Void

    let specs: [ToolSpec]
    let skills: [Skill]

    var chats: [ChatRecord] = []
    var searchQuery: String = ""
    var activeChatId: String?
    var messages: [DisplayMessage] = []
    var composerText: String = ""
    var statusText: String?
    var isRunning: Bool = false
    var errorState: ChatErrorState?
    var pendingConfirm: PendingConfirm?

    private var activeHandle: TurnHandle?
    private var activeCancelFlag = CancelFlag()
    private var turnCounter: Int64 = 0

    init(
        core: Core,
        brain: TurnBrain,
        net: NetClient,
        modelSlot: ModelSlot,
        chatsStore: ChatsStore?,
        notesStore: NotesStore?,
        memoryStore: MemoryStore?,
        tasksStore: TasksStore?,
        tracesStore: TracesStore?,
        modelsViewModel: ModelsViewModel,
        hostedConfigProvider: @escaping @MainActor () -> FfiHostedConfig?,
        onDataChanged: @escaping @Sendable (MacDataKind) -> Void,
        onTaskScheduled: @escaping @Sendable (TaskRecord) -> Void
    ) {
        self.core = core
        self.brain = brain
        self.net = net
        self.modelSlot = modelSlot
        self.chatsStore = chatsStore
        self.notesStore = notesStore
        self.memoryStore = memoryStore
        self.tasksStore = tasksStore
        self.tracesStore = tracesStore
        self.modelsViewModel = modelsViewModel
        self.hostedConfigProvider = hostedConfigProvider
        self.onDataChanged = onDataChanged
        self.onTaskScheduled = onTaskScheduled

        let macSpecs = MacTools.specs(from: core)
        self.specs = macSpecs
        self.skills = MacTools.loadSkills(core: core, knownTools: Set(macSpecs.map(\.name)))
        refreshChats()
    }

    func refreshChats() {
        guard let store = chatsStore else {
            chats = []
            return
        }
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            chats = q.isEmpty ? try store.allChats() : try store.search(q: q)
        } catch {
            chats = []
        }
    }

    func newChat() -> String {
        cancelTurn()
        let id = UUID().uuidString
        activeChatId = id
        messages = []
        statusText = nil
        errorState = nil
        return id
    }

    func openChat(id: String) {
        guard id != activeChatId else { return }
        cancelTurn()
        activeChatId = id
        statusText = nil
        errorState = nil
        guard let store = chatsStore else {
            messages = []
            return
        }
        do {
            let saved = try store.messages(chatId: id)
            messages = saved.map {
                DisplayMessage(
                    fromUser: $0.fromUser,
                    text: $0.text,
                    tainted: $0.tainted,
                    fromFile: $0.fromFile,
                    isStreaming: false,
                    stats: $0.stats
                )
            }
        } catch {
            messages = []
            errorState = ChatErrorState(message: "Could not load chat: \(error)", retryable: false, retryInput: "")
        }
    }

    func deleteChat(id: String) {
        guard let store = chatsStore else { return }
        if activeChatId == id {
            cancelTurn()
            activeChatId = nil
            messages = []
            statusText = nil
            errorState = nil
        }
        _ = try? store.deleteChat(id: id)
        refreshChats()
    }

    func send() {
        let input = composerText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !input.isEmpty, !isRunning else { return }
        composerText = ""
        startTurn(input: input)
    }

    func retry() {
        guard let err = errorState, !err.retryInput.isEmpty, !isRunning else { return }
        let input = err.retryInput
        errorState = nil
        startTurn(input: input)
    }

    func cancelTurn() {
        activeCancelFlag.cancel()
        activeHandle?.cancel()
        pendingConfirm?.resolve(.decline)
        pendingConfirm = nil
        if let last = messages.indices.last, messages[last].isStreaming {
            messages[last].isStreaming = false
            if messages[last].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                messages.remove(at: last)
            }
        }
        statusText = nil
        isRunning = false
        activeHandle = nil
    }

    func answerConfirm(_ answer: ConfirmAnswer) {
        let req = pendingConfirm
        pendingConfirm = nil
        req?.resolve(answer)
    }

    private func startTurn(input: String) {
        let chatId = activeChatId ?? newChat()
        activeChatId = chatId
        errorState = nil
        statusText = nil
        isRunning = true

        let historyTurns = messages
            .filter { !$0.isStreaming }
            .map { ChatTurn(fromUser: $0.fromUser, text: $0.text, tainted: $0.tainted, fromFile: $0.fromFile) }

        messages.append(DisplayMessage(fromUser: true, text: input))
        let assistantId = UUID()
        messages.append(DisplayMessage(id: assistantId, fromUser: false, text: "", isStreaming: true))
        persistActiveChat()

        turnCounter += 1
        let turnId = turnCounter
        let cancelFlag = CancelFlag()
        activeCancelFlag = cancelFlag
        let handle = TurnHandle(slot: modelSlot)
        activeHandle = handle

        let hosted = hostedConfigProvider()
        let activeModel = modelsViewModel.activeModel
        let llmOptions: LlmOptions
        let modelId: String
        if let hosted {
            llmOptions = LlmOptions(contextTokens: MacHost.hostedContextTokens, temperature: 0.7, thinkingTokens: 0)
            modelId = hosted.model
        } else {
            llmOptions = LlmOptions(
                contextTokens: modelsViewModel.contextTokens(for: activeModel),
                temperature: 0.1,
                thinkingTokens: 0
            )
            modelId = activeModel.id
        }

        let env = MacToolEnv(
            core: core,
            net: net,
            notesStore: notesStore,
            memoryStore: memoryStore,
            tasksStore: tasksStore,
            skills: skills,
            braveToken: { Keychain.get(Keychain.braveTokenKey) ?? "" },
            onDataChanged: onDataChanged,
            onTaskScheduled: onTaskScheduled
        )

        let host = MacHost(
            env: env,
            options: llmOptions,
            modelId: modelId,
            onConfirmRequest: { [weak self] request in
                Task { @MainActor in
                    // Stop (or a closed chat) before the card appeared: answer No instead of waiting.
                    guard let self, !cancelFlag.isCancelled else {
                        request.resolve(.decline)
                        return
                    }
                    self.pendingConfirm = request
                }
            },
            onConfirmFinished: { [weak self] id in
                Task { @MainActor in
                    if self?.pendingConfirm?.id == id {
                        self?.pendingConfirm = nil
                    }
                }
            },
            isCancelled: { cancelFlag.isCancelled }
        )

        let listener = ChatTurnListener { [weak self] event in
            Task { @MainActor in
                self?.handleEvent(event, assistantId: assistantId, input: input, cancelFlag: cancelFlag)
            }
        }

        let config = TurnConfig(
            maxTokens: Self.maxReplyTokens,
            minFreeTokens: Self.minFreeTokens,
            specs: specs,
            skills: skills,
            learns: true,
            frontApp: nil
        )
        let brainRef = brain
        let slotRef = modelSlot
        let tracesRef = tracesStore

        // Dedicated OS thread: never blocks MainActor or Swift cooperative pool while awaiting tools/confirmations.
        let thread = Thread { [weak self] in
            brainRef.runTurn(
                turnId: turnId,
                input: input,
                history: historyTurns,
                config: config,
                host: host,
                slot: slotRef,
                hosted: hosted,
                source: .brain,
                listener: listener,
                handle: handle,
                traces: tracesRef
            )
            Task { @MainActor [weak self] in
                self?.finishTurn(assistantId: assistantId, cancelFlag: cancelFlag)
            }
        }
        thread.name = "nova-turn-\(turnId)"
        thread.start()
    }

    private func handleEvent(_ event: TurnEvent, assistantId: UUID, input: String, cancelFlag: CancelFlag) {
        guard !cancelFlag.isCancelled else { return }
        switch event {
        case .status(let text):
            statusText = text
        case .textDelta(let text):
            if let idx = messages.firstIndex(where: { $0.id == assistantId }) {
                messages[idx].text += text
            }
        case .replyTainted:
            if let idx = messages.firstIndex(where: { $0.id == assistantId }) {
                messages[idx].tainted = true
            }
        case .stats(let stats):
            if let idx = messages.firstIndex(where: { $0.id == assistantId }) {
                messages[idx].stats = stats
            }
        case .done:
            finishTurn(assistantId: assistantId, cancelFlag: cancelFlag)
        case .failed(let message, let retryable, _):
            if let idx = messages.firstIndex(where: { $0.id == assistantId }) {
                messages[idx].stats = nil
            }
            errorState = ChatErrorState(message: message, retryable: retryable, retryInput: input)
            finishTurn(assistantId: assistantId, cancelFlag: cancelFlag)
        }
    }

    private func finishTurn(assistantId: UUID, cancelFlag: CancelFlag) {
        guard activeCancelFlag === cancelFlag else { return }
        if let idx = messages.firstIndex(where: { $0.id == assistantId }) {
            messages[idx].isStreaming = false
            if messages[idx].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                messages.remove(at: idx)
            }
        }
        pendingConfirm = nil
        statusText = nil
        isRunning = false
        activeHandle = nil
        persistActiveChat()
    }

    private func persistActiveChat() {
        guard let store = chatsStore, let chatId = activeChatId else { return }
        let saveable = messages.filter { !$0.isStreaming && !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
        guard !saveable.isEmpty else { return }
        let firstUser = saveable.first(where: { $0.fromUser })?.text ?? "New chat"
        let title = String(firstUser.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let chatRecord = ChatRecord(id: chatId, title: title.isEmpty ? "New chat" : title, updatedAt: nowMs, brain: modelsViewModel.activeModelId)
        let msgRecords = saveable.enumerated().map { idx, msg in
            MessageRecord(
                chatId: chatId,
                position: Int32(idx),
                fromUser: msg.fromUser,
                text: msg.text,
                attachment: nil,
                fromFile: msg.fromFile,
                tainted: msg.tainted,
                thinking: nil,
                stats: msg.stats
            )
        }
        try? store.saveChat(chat: chatRecord, messages: msgRecords)
        refreshChats()
    }
}

private final class CancelFlag: @unchecked Sendable {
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
