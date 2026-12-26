import Foundation

/// Owns the Rust core objects (stores, model slot, turn brain) for the app's whole life: the Apple counterpart of
/// Android's `AppGraph`. NovaHost's bridges read and drive it; it never touches Flutter.
@MainActor
final class NovaEngine {
    let dataDirectory: URL
    let core: Core
    let brain: TurnBrain
    let net: NetClient
    let notesStore: NotesStore?
    let memoryStore: MemoryStore?
    let tasksStore: TasksStore?
    let chatsStore: ChatsStore?
    let tracesStore: TracesStore?
    let allowListStore: AllowListStore?
    let slotHost: MacSlotHost
    let modelSlot: ModelSlot
    let models: ModelsController
    let settings: SettingsStore
    let attachments: AttachmentStore
    let attachmentTurn: AttachmentTurn
    private(set) var chat: ChatController!
    private(set) var rules: RulesScheduler!
    private(set) var voiceModelsInstance: VoiceModelManager?
    private(set) var voiceInstance: VoiceController?

    /// Bumped when a tool changes memory or tasks, so watchers re-read.
    let memoryVersion = HostSubject(0)
    let tasksVersion = HostSubject(0)
    let voiceModelsCreated = HostSubject(0)
    let voiceCreated = HostSubject(0)

    var storeErrors: [String] = []

    static let backgroundUnloadMs: UInt64 = 2 * 60 * 1_000
    static let traceTextCap: UInt32 = 4_000

    init() {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? PlatformSupport.home.appendingPathComponent("Library/Application Support", isDirectory: true)
        // The folder the old SwiftUI Mac app used, so chats, memory and models carry over.
        let dir = appSupport.appendingPathComponent("NovaAgent", isDirectory: true)
        self.dataDirectory = dir

        var errors: [String] = []
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            errors.append("Could not create data folder \(dir.path): \(error.localizedDescription)")
        }

        self.core = Core()
        self.brain = TurnBrain()
        let net = NetClient(braveEndpoint: nil)
        self.net = net
        self.settings = SettingsStore()
        let attachmentTurn = AttachmentTurn()
        self.attachmentTurn = attachmentTurn
        let attachments = AttachmentStore(onDelete: { attachmentTurn.forget() })
        attachments.clearOld()
        self.attachments = attachments

        // Never delete a database file on open/migration failure (rust-core.md section 7).
        func openStore<T>(_ name: String, _ opener: (String) throws -> T) -> T? {
            let path = dir.appendingPathComponent(name).path
            do {
                return try opener(path)
            } catch {
                errors.append("Could not open \(name): \(error)")
                return nil
            }
        }

        self.notesStore = openStore("notes.db") { try NotesStore.open(path: $0) }
        self.memoryStore = openStore("memory.db") { try MemoryStore.open(path: $0) }
        self.tasksStore = openStore("tasks.db") { try TasksStore.open(path: $0) }
        self.chatsStore = openStore("chats.db") { try ChatsStore.open(path: $0) }
        self.tracesStore = openStore("traces.db") { try TracesStore.open(path: $0, textCap: Self.traceTextCap, livePort: nil) }
        self.allowListStore = openStore("allow_list.db") { try AllowListStore.open(path: $0) }
        self.storeErrors = errors

        let host = MacSlotHost(modelsDirectory: dir.appendingPathComponent("models", isDirectory: true))
        self.slotHost = host
        let slot = ModelSlot(host: host, foreground: true, backgroundUnloadMs: Self.backgroundUnloadMs)
        self.modelSlot = slot
        let models = ModelsController(dataDirectory: dir, net: net, slot: slot, slotHost: host)
        self.models = models

        host.configure(
            slot: slot,
            activeModel: models.activeModel,
            contextTokens: models.contextTokensSnapshot()
        ) { [weak models] state in
            Task { @MainActor in models?.slotChanged(state) }
        }
        slot.setLoadOptions(opts: models.loadOptions(for: models.activeModel))

        self.chat = ChatController(engine: self)
        self.rules = RulesScheduler(engine: self)
        self.rules.armAll()

        let brain = self.brain
        let cachePath = dir.appendingPathComponent("embed_cache.db").path
        let specs = self.chat.specs
        let skills = self.chat.skills
        DispatchQueue.global(qos: .utility).async {
            guard let url = Bundle.main.resourceURL?
                .appendingPathComponent("embed", isDirectory: true)
                .appendingPathComponent("bge-small-en-v1.5-q8_0.gguf"),
                FileManager.default.fileExists(atPath: url.path)
            else {
                NSLog("NovaEmbed: embedding model not found in app bundle")
                return
            }
            brain.setEmbedderModel(path: url.path, cachePath: cachePath, specs: specs, skills: skills)
        }
    }

    func dataChanged(_ kind: MacDataKind) {
        switch kind {
        case .notes: break
        case .memory: memoryVersion.send(memoryVersion.value + 1)
        case .tasks: tasksVersion.send(tasksVersion.value + 1)
        }
    }

    func ensureVoiceModels() -> VoiceModelManager {
        if let existing = voiceModelsInstance { return existing }
        let manager = VoiceModelManager(dataDirectory: dataDirectory, net: net)
        voiceModelsInstance = manager
        voiceModelsCreated.send(voiceModelsCreated.value + 1)
        return manager
    }

    func ensureVoice() -> VoiceController {
        if let existing = voiceInstance { return existing }
        let controller = VoiceController(engine: self, models: ensureVoiceModels())
        voiceInstance = controller
        voiceCreated.send(voiceCreated.value + 1)
        return controller
    }

    func onForeground() {
        modelSlot.onForeground()
        rules.checkDueRules()
        voiceInstance?.onForeground()
    }
    func onBackground() {
        modelSlot.onBackground()
        voiceInstance?.onBackground()
    }

    /// The hosted connection when one is saved (URL and model; the key stays in the Keychain).
    func hostedConfig() -> FfiHostedConfig? {
        let baseUrl = settings.hostedUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let model = settings.hostedModel.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !baseUrl.isEmpty, !model.isEmpty else { return nil }
        return FfiHostedConfig(baseUrl: baseUrl, model: model, apiKey: Keychain.get(Keychain.hostedApiKey))
    }

    func armTimer(for task: TaskRecord) {
        rules.scheduleCreated(task)
    }
}

/// The app settings NovaHost shows (`settings`, SPEC "Settings"), in UserDefaults.
@MainActor
final class SettingsStore {
    private let defaults: UserDefaults
    let subject: HostSubject<[String: Any]>

    static let boolKeys: Set<String> = ["voiceReply", "voiceHandsFree", "voiceNoiseReduction", "wakeScreenOff", "talkHintShown"]
    static let stringKeys: Set<String> = ["fontScale", "theme", "voicePacing", "voiceListenSensitivity"]
    static let numberKeys: Set<String> = ["voiceSpeakerId", "voiceSpeed"]
    private static let prefix = "nova.settings."

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        self.subject = HostSubject([:])
        subject.send(snapshot())
    }

    var onboardingDone: Bool {
        get { defaults.bool(forKey: Self.prefix + "onboardingDone") }
        set { defaults.set(newValue, forKey: Self.prefix + "onboardingDone"); subject.send(snapshot()) }
    }

    /// Hosted URL and model: the UserDefaults keys the old Mac app used.
    var hostedUrl: String {
        get { defaults.string(forKey: "hosted_base_url") ?? "" }
        set { defaults.set(newValue, forKey: "hosted_base_url"); subject.send(snapshot()) }
    }

    var hostedModel: String {
        get { defaults.string(forKey: "hosted_model") ?? "" }
        set { defaults.set(newValue, forKey: "hosted_model"); subject.send(snapshot()) }
    }

    func set(_ key: String, _ value: Any?) throws {
        if Self.boolKeys.contains(key) {
            guard let b = value as? Bool else { throw HostError.badArgs("\(key) needs a bool") }
            defaults.set(b, forKey: Self.prefix + key)
        } else if Self.stringKeys.contains(key) {
            guard let s = value as? String else { throw HostError.badArgs("\(key) needs a string") }
            defaults.set(s, forKey: Self.prefix + key)
        } else if Self.numberKeys.contains(key) {
            guard let n = value as? NSNumber else { throw HostError.badArgs("\(key) needs a number") }
            defaults.set(n.doubleValue, forKey: Self.prefix + key)
        } else {
            throw HostError.badArgs("Unknown setting \(key)")
        }
        subject.send(snapshot())
    }

    /// Every field of Android's `LauncherSettings`, with its defaults. Voice and wake word don't exist on Apple yet.
    func snapshot() -> [String: Any] {
        func b(_ k: String, _ d: Bool) -> Bool { defaults.object(forKey: Self.prefix + k) as? Bool ?? d }
        func s(_ k: String, _ d: String) -> String { defaults.string(forKey: Self.prefix + k) ?? d }
        func n(_ k: String, _ d: Double) -> Double { defaults.object(forKey: Self.prefix + k) as? Double ?? d }
        return [
            "theme": s("theme", "GLASS"),
            "fontScale": s("fontScale", "MEDIUM"),
            "backgroundUri": NSNull(),
            "voiceReply": b("voiceReply", false),
            "voiceHandsFree": b("voiceHandsFree", false),
            "voiceSpeakerId": Int64(n("voiceSpeakerId", 0)),
            "voiceSpeed": n("voiceSpeed", 1.0),
            "voicePacing": s("voicePacing", "NATURAL"),
            "voiceListenSensitivity": s("voiceListenSensitivity", "NORMAL"),
            "voiceNoiseReduction": b("voiceNoiseReduction", true),
            "wakeWord": false,
            "wakeScreenOff": b("wakeScreenOff", true),
            "talkHintShown": b("talkHintShown", false),
            "onboardingDone": defaults.bool(forKey: Self.prefix + "onboardingDone"),
            "hostedUrl": hostedUrl,
            "hostedModel": hostedModel,
        ]
    }
}
