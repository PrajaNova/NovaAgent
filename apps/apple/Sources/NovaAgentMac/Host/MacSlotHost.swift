import Foundation
import NovaCore

/// Bridges `ModelSlot` callbacks onto Swift/macOS APIs using thread-safe snapshots (never hops synchronously to MainActor).
final class MacSlotHost: SlotHost, @unchecked Sendable {
    private let lock = NSLock()
    private weak var slot: ModelSlot?
    private var stateHandler: (@Sendable (SlotState) -> Void)?
    private var activeModel: LlmModel = BuiltInModels.default
    private var modelsDirectory: URL
    private var contextTokensByModel: [String: Int32] = [:]
    private let timerQueue = DispatchQueue(label: "com.prajanova.agent.unload-timer")
    private var unloadWorkItem: DispatchWorkItem?

    init(modelsDirectory: URL) {
        self.modelsDirectory = modelsDirectory
    }

    func configure(
        slot: ModelSlot,
        activeModel: LlmModel,
        contextTokens: [String: Int32],
        onState: @escaping @Sendable (SlotState) -> Void
    ) {
        lock.lock()
        self.slot = slot
        self.activeModel = activeModel
        self.contextTokensByModel = contextTokens
        self.stateHandler = onState
        lock.unlock()
    }

    func updateActiveModel(_ model: LlmModel) {
        lock.lock()
        self.activeModel = model
        lock.unlock()
    }

    func updateContextTokens(_ tokens: Int32, for modelId: String) {
        lock.lock()
        self.contextTokensByModel[modelId] = tokens
        lock.unlock()
    }

    func modelFile() throws -> String? {
        lock.lock()
        let model = activeModel
        let dir = modelsDirectory
        lock.unlock()
        return ModelsViewModel.verifiedModelPath(for: model, in: dir)
    }

    func gate(path: String, vision: Bool) throws {
        lock.lock()
        let model = activeModel
        let contextTokens = contextTokensByModel[model.id] ?? model.maxContextTokens
        lock.unlock()
        let fileSize = (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? NSNumber)?.int64Value ?? model.sizeBytes
        let avail = MacMemory.availableBytes()
        if let refusal = memoryCheck(
            model: model.memorySpec,
            fileBytes: fileSize,
            contextTokens: contextTokens,
            vision: vision,
            availBytes: avail,
            reserveBytes: MacMemory.reserveBytes
        ) {
            throw FfiLlmError.NotEnoughMemory(detail: refusal.message)
        }
    }

    func onLoaded(path: String, vision: Bool) {}

    func afterFirstReply(path: String, vision: Bool) {}

    func onStateChanged(state: SlotState) {
        lock.lock()
        let handler = stateHandler
        lock.unlock()
        handler?(state)
    }

    func onSwitchingChanged(switching: UInt32) {}

    func scheduleUnload(delayMs: UInt64, token: UInt64) {
        lock.lock()
        unloadWorkItem?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let currentSlot = self.slot
            self.lock.unlock()
            currentSlot?.onUnloadTimer(token: token)
        }
        unloadWorkItem = work
        lock.unlock()
        let deadline = DispatchTime.now() + .milliseconds(Int(min(delayMs, UInt64(Int.max))))
        timerQueue.asyncAfter(deadline: deadline, execute: work)
    }

    func cancelUnload() {
        lock.lock()
        unloadWorkItem?.cancel()
        unloadWorkItem = nil
        lock.unlock()
    }

    func setParked(parked: Bool) {}
}
