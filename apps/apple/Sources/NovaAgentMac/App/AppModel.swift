import Foundation
import NovaCore
import Observation
import UserNotifications

enum SidebarDestination: Hashable {
    case chat(String)
    case models
    case notes
    case memory
}

@MainActor
@Observable
final class AppModel {
    let dataDirectory: URL
    let core: Core
    let brain: TurnBrain
    let net: NetClient
    let notesStore: NotesStore?
    let memoryStore: MemoryStore?
    let tasksStore: TasksStore?
    let chatsStore: ChatsStore?
    let tracesStore: TracesStore?
    let slotHost: MacSlotHost
    let modelSlot: ModelSlot
    let modelsViewModel: ModelsViewModel
    let chatViewModel: ChatViewModel

    var storeErrors: [String] = []
    var selection: SidebarDestination? = .models
    var notesVersion: Int = 0
    var memoryVersion: Int = 0
    var tasksVersion: Int = 0

    private var scheduledTimers: [Int64: Timer] = [:]

    static let backgroundUnloadMs: UInt64 = 2 * 60 * 1_000
    static let traceTextCap: UInt32 = 4_000

    init() {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support", isDirectory: true)
        let dir = appSupport.appendingPathComponent("NovaAgent", isDirectory: true)
        self.dataDirectory = dir

        var errors: [String] = []
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            errors.append("Could not create data folder \(dir.path): \(error.localizedDescription)")
        }

        let core = Core()
        let brain = TurnBrain()
        let net = NetClient(braveEndpoint: nil)
        self.core = core
        self.brain = brain
        self.net = net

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

        let notesStore = openStore("notes.db") { try NotesStore.open(path: $0) }
        let memoryStore = openStore("memory.db") { try MemoryStore.open(path: $0) }
        let tasksStore = openStore("tasks.db") { try TasksStore.open(path: $0) }
        let chatsStore = openStore("chats.db") { try ChatsStore.open(path: $0) }
        let tracesStore = openStore("traces.db") { try TracesStore.open(path: $0, textCap: Self.traceTextCap, livePort: nil) }
        self.notesStore = notesStore
        self.memoryStore = memoryStore
        self.tasksStore = tasksStore
        self.chatsStore = chatsStore
        self.tracesStore = tracesStore
        self.storeErrors = errors

        let modelsDir = dir.appendingPathComponent("models", isDirectory: true)
        let host = MacSlotHost(modelsDirectory: modelsDir)
        self.slotHost = host
        let slot = ModelSlot(
            host: host,
            foreground: true,
            backgroundUnloadMs: Self.backgroundUnloadMs
        )
        self.modelSlot = slot
        let modelsVM = ModelsViewModel(dataDirectory: dir, net: net, slot: slot, slotHost: host)
        self.modelsViewModel = modelsVM

        let chatVM = ChatViewModel(
            core: core,
            brain: brain,
            net: net,
            modelSlot: slot,
            chatsStore: chatsStore,
            notesStore: notesStore,
            memoryStore: memoryStore,
            tasksStore: tasksStore,
            tracesStore: tracesStore,
            modelsViewModel: modelsVM,
            hostedConfigProvider: { Self.loadHostedConfig() },
            onDataChanged: { _ in },
            onTaskScheduled: { _ in }
        )
        self.chatViewModel = chatVM

        chatVM.onDataChanged = { [weak self] kind in
            Task { @MainActor in
                self?.bumpData(kind)
            }
        }
        chatVM.onTaskScheduled = { [weak self] task in
            Task { @MainActor in
                self?.armTimer(for: task)
            }
        }

        host.configure(
            slot: slot,
            activeModel: modelsVM.activeModel,
            contextTokens: modelsVM.contextTokensSnapshot()
        ) { [weak modelsVM] state in
            Task { @MainActor in
                modelsVM?.slotState = state
            }
        }

        if let existingTasks = try? tasksStore?.all() {
            for task in existingTasks where task.enabled {
                armTimer(for: task)
            }
        }
    }

    func bumpData(_ kind: MacDataKind) {
        switch kind {
        case .notes: notesVersion += 1
        case .memory: memoryVersion += 1
        case .tasks: tasksVersion += 1
        }
    }

    private func armTimer(for task: TaskRecord) {
        scheduledTimers[task.id]?.invalidate()
        guard let nextDate = Self.nextFireDate(time: task.time, days: task.days, after: Date()) else { return }
        let interval = max(1, nextDate.timeIntervalSinceNow)
        let timer = Timer.scheduledTimer(withTimeInterval: interval, repeats: false) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                let trigger = UNTimeIntervalNotificationTrigger(timeInterval: 1, repeats: false)
                let req = task.request
                Task.detached {
                    _ = MacNotifications.scheduleLocal(
                        identifier: "task-\(task.id)-\(Int(Date().timeIntervalSince1970))",
                        title: "Scheduled task",
                        body: req,
                        trigger: trigger
                    )
                }
                self.armTimer(for: task)
            }
        }
        scheduledTimers[task.id] = timer
    }

    private static func nextFireDate(time: String, days: String, after now: Date) -> Date? {
        let parts = time.split(separator: ":").compactMap { Int($0) }
        guard parts.count == 2 else { return nil }
        let (hour, minute) = (parts[0], parts[1])
        let cal = Calendar.current
        for offset in 0...7 {
            guard let day = cal.date(byAdding: .day, value: offset, to: now),
                  let candidate = cal.date(bySettingHour: hour, minute: minute, second: 0, of: day),
                  candidate > now,
                  matchesDays(days: days, weekday: cal.component(.weekday, from: candidate))
            else { continue }
            return candidate
        }
        return nil
    }

    private static func matchesDays(days: String, weekday: Int) -> Bool {
        // Calendar weekday: 1=Sun, 2=Mon, ..., 7=Sat
        switch days.lowercased() {
        case "daily": return true
        case "weekdays": return (2...6).contains(weekday)
        case "weekends": return weekday == 1 || weekday == 7
        case "sunday": return weekday == 1
        case "monday": return weekday == 2
        case "tuesday": return weekday == 3
        case "wednesday": return weekday == 4
        case "thursday": return weekday == 5
        case "friday": return weekday == 6
        case "saturday": return weekday == 7
        default: return true
        }
    }

    static func loadHostedConfig() -> FfiHostedConfig? {
        let defaults = UserDefaults.standard
        guard defaults.bool(forKey: "hosted_enabled") else { return nil }
        let baseUrl = defaults.string(forKey: "hosted_base_url")?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let model = defaults.string(forKey: "hosted_model")?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !baseUrl.isEmpty, !model.isEmpty else { return nil }
        let apiKey = Keychain.get(Keychain.hostedApiKey)
        return FfiHostedConfig(baseUrl: baseUrl, model: model, apiKey: apiKey)
    }
}
