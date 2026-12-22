import Foundation
import NovaCore
import Observation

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

    var storeErrors: [String] = []
    var selection: SidebarDestination? = .models
    var slotState: SlotState = .unloaded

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

        self.core = Core()
        self.brain = TurnBrain()
        self.net = NetClient(braveEndpoint: nil)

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
        self.storeErrors = errors

        let host = MacSlotHost()
        self.slotHost = host
        let slot = ModelSlot(
            host: host,
            foreground: true,
            backgroundUnloadMs: Self.backgroundUnloadMs
        )
        self.modelSlot = slot
        host.attach(slot: slot) { [weak self] state in
            Task { @MainActor in
                self?.slotState = state
            }
        }
    }
}
