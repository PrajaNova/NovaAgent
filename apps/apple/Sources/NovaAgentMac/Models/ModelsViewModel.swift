import Foundation
import NovaCore
import Observation

@MainActor
@Observable
final class ModelsViewModel {
    private static let activeModelKey = "active_model_id"
    private static let defaultRevKey = "default_rev"
    private static let defaultRevNow = "lfm3"
    private static let contextTokensPrefix = "context_tokens_"
    nonisolated private static let verifiedMarker = ".verified"
    private static let spaceMultiplier = 1.1

    let modelsDirectory: URL
    let net: NetClient
    let slot: ModelSlot
    let slotHost: MacSlotHost

    var states: [String: ModelDownloadState] = [:]
    var activeModelId: String
    var slotState: SlotState = .unloaded
    var notice: String?

    private var cancelTokens: [String: CancelToken] = [:]
    private let defaults: UserDefaults

    init(
        dataDirectory: URL,
        net: NetClient,
        slot: ModelSlot,
        slotHost: MacSlotHost,
        defaults: UserDefaults = .standard
    ) {
        self.modelsDirectory = dataDirectory.appendingPathComponent("models", isDirectory: true)
        self.net = net
        self.slot = slot
        self.slotHost = slotHost
        self.defaults = defaults
        let stored = defaults.string(forKey: Self.activeModelKey)
        // A stored Qwen3.5 2B was the old default saved like a choice: it reads as the default (LFM3) until the user picks again.
        // It moves only once LFM3 is downloaded and verified, so a working user is never left without a model.
        let oldDefault = stored == "qwen3_5_2b"
            && defaults.string(forKey: Self.defaultRevKey) != Self.defaultRevNow
            && Self.verifiedModelPath(for: BuiltInModels.default, in: self.modelsDirectory) != nil
        if let stored, !oldDefault, BuiltInModels.model(id: stored) != nil {
            self.activeModelId = stored
        } else {
            self.activeModelId = BuiltInModels.default.id
        }
        try? FileManager.default.createDirectory(at: modelsDirectory, withIntermediateDirectories: true)
        refreshStates()
    }

    var activeModel: LlmModel {
        BuiltInModels.model(id: activeModelId) ?? BuiltInModels.default
    }

    var statusText: String {
        switch slotState {
        case .unloaded:
            return "Not loaded"
        case .loading:
            return "Loading…"
        case .ready(let backend):
            return "Ready on \(backend)"
        case .failed(let error):
            return "Error: \(Self.describe(error))"
        }
    }

    func contextTokens(for model: LlmModel) -> Int32 {
        let saved = defaults.integer(forKey: Self.contextTokensPrefix + model.id)
        if saved >= 1_024 {
            return Int32(min(saved, Int(model.maxContextTokens)))
        }
        return model.maxContextTokens
    }

    func setContextTokens(_ value: Int32, for model: LlmModel) {
        let clamped = max(1_024, min(value, model.maxContextTokens))
        defaults.set(Int(clamped), forKey: Self.contextTokensPrefix + model.id)
        slotHost.updateContextTokens(clamped, for: model.id)
        if model.id == activeModelId {
            slot.requestReload()
        }
    }

    func contextTokensSnapshot() -> [String: Int32] {
        var map: [String: Int32] = [:]
        for model in BuiltInModels.all {
            map[model.id] = contextTokens(for: model)
        }
        return map
    }

    func isLikelyTooBig(_ model: LlmModel) -> Bool {
        likelyTooBig(model: model.memorySpec, sizeBytes: model.sizeBytes, totalBytes: MacMemory.totalBytes())
    }

    func refreshStates() {
        for model in BuiltInModels.all {
            if case .downloading = states[model.id] {
                continue
            }
            if let path = Self.verifiedModelPath(for: model, in: modelsDirectory) {
                states[model.id] = .ready(path: path)
            } else {
                states[model.id] = .notDownloaded
            }
        }
    }

    nonisolated static func verifiedModelPath(for model: LlmModel, in modelsDirectory: URL) -> String? {
        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let file = dir.appendingPathComponent(model.fileName)
        let marker = dir.appendingPathComponent(verifiedMarker)
        guard FileManager.default.fileExists(atPath: file.path),
              let attrs = try? FileManager.default.attributesOfItem(atPath: file.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value,
              size == model.sizeBytes,
              let hash = try? String(contentsOf: marker, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines),
              hash == model.sha256.lowercased()
        else {
            return nil
        }
        return file.path
    }

    func download(_ model: LlmModel) {
        if case .downloading = states[model.id] { return }
        if Self.verifiedModelPath(for: model, in: modelsDirectory) != nil {
            refreshStates()
            return
        }
        notice = nil
        if !freeSpaceOk(for: model) {
            let neededMb = max(1, Int(ceil(Double(model.sizeBytes) * Self.spaceMultiplier / (1024.0 * 1024.0))))
            states[model.id] = .failed(message: "Needs \(neededMb) MB free", retryable: true)
            return
        }

        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let part = modelsDirectory.appendingPathComponent("\(model.folderName).part")
        let token = CancelToken()
        cancelTokens[model.id] = token
        states[model.id] = .downloading(bytes: 0, total: UInt64(model.sizeBytes))

        let args = LlmInstallArgs(
            url: model.url,
            sha256: model.sha256,
            fileName: model.fileName,
            hfToken: nil,
            partPath: part.path,
            destDir: dir.path
        )
        let netClient = net
        let modelId = model.id
        let fallbackTotal = UInt64(model.sizeBytes)
        let listener = ModelDownloadProgressListener { [weak self] bytes, total in
            Task { @MainActor in
                guard let self, self.cancelTokens[modelId] != nil else { return }
                self.states[modelId] = .downloading(bytes: bytes, total: total ?? fallbackTotal)
            }
        }

        Task.detached(priority: .userInitiated) { [weak self] in
            do {
                _ = try netClient.installLlmModel(args: args, cancel: token, listener: listener)
                await MainActor.run {
                    guard let self else { return }
                    self.cancelTokens.removeValue(forKey: modelId)
                    let path = Self.verifiedModelPath(for: model, in: self.modelsDirectory)
                        ?? dir.appendingPathComponent(model.fileName).path
                    self.states[modelId] = .ready(path: path)
                }
            } catch let err as FfiDownloadError {
                await MainActor.run {
                    guard let self else { return }
                    self.cancelTokens.removeValue(forKey: modelId)
                    switch err {
                    case .Cancelled:
                        self.states[modelId] = .notDownloaded
                    case .Http(let detail, let retryable):
                        self.states[modelId] = .failed(message: detail, retryable: retryable)
                    case .Io(let detail):
                        self.states[modelId] = .failed(message: detail, retryable: true)
                    }
                }
            } catch {
                await MainActor.run {
                    guard let self else { return }
                    self.cancelTokens.removeValue(forKey: modelId)
                    self.states[modelId] = .failed(message: error.localizedDescription, retryable: true)
                }
            }
        }
    }

    func cancelDownload(_ model: LlmModel) {
        cancelTokens[model.id]?.cancel()
    }

    func delete(_ model: LlmModel) {
        cancelTokens[model.id]?.cancel()
        cancelTokens.removeValue(forKey: model.id)
        let isActive = model.id == activeModelId
        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let part = modelsDirectory.appendingPathComponent("\(model.folderName).part")
        let slotRef = slot
        Task.detached(priority: .userInitiated) { [weak self] in
            if isActive {
                slotRef.evictBegin(reason: .delete)
            }
            defer {
                if isActive {
                    slotRef.evictEnd(reason: .delete)
                }
            }
            try? FileManager.default.removeItem(at: dir)
            netDeletePart(partPath: part.path)
            await MainActor.run {
                self?.states[model.id] = .notDownloaded
            }
        }
    }

    func useModel(_ model: LlmModel) {
        guard model.id != activeModelId else { return }
        notice = nil
        let slotRef = slot
        let hostRef = slotHost
        Task.detached(priority: .userInitiated) { [weak self] in
            slotRef.evictBegin(reason: .switch)
            hostRef.updateActiveModel(model)
            await MainActor.run {
                guard let self else { return }
                self.activeModelId = model.id
                self.defaults.set(model.id, forKey: Self.activeModelKey)
                self.defaults.set(Self.defaultRevNow, forKey: Self.defaultRevKey)
            }
            slotRef.evictEnd(reason: .switch)
        }
    }

    private func freeSpaceOk(for model: LlmModel) -> Bool {
        let probe = FileManager.default.fileExists(atPath: modelsDirectory.path)
            ? modelsDirectory
            : modelsDirectory.deletingLastPathComponent()
        guard let values = try? probe.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
              let available = values.volumeAvailableCapacityForImportantUsage
        else {
            return true
        }
        return Double(available) >= Double(model.sizeBytes) * Self.spaceMultiplier
    }

    static func describe(_ error: FfiLlmError) -> String {
        switch error {
        case .NotDownloaded:
            return "Model is not downloaded"
        case .LoadFailed(let detail):
            return detail.isEmpty ? "Could not load the model" : detail
        case .NotEnoughMemory(let detail):
            return detail ?? "Not enough free memory"
        case .OutOfMemory:
            return "Out of memory"
        case .ContextOverflow:
            return "Conversation too long for context window"
        case .NoVision:
            return "This model does not support images"
        case .ToolCallParse:
            return "Could not parse tool call"
        case .GenerationFailed(_, _, let detail):
            return detail.isEmpty ? "Generation failed" : detail
        }
    }
}

private final class ModelDownloadProgressListener: DownloadListener, @unchecked Sendable {
    private let onUpdate: @Sendable (UInt64, UInt64?) -> Void

    init(onUpdate: @escaping @Sendable (UInt64, UInt64?) -> Void) {
        self.onUpdate = onUpdate
    }

    func onProgress(bytes: UInt64, total: UInt64?) {
        onUpdate(bytes, total)
    }

    func onExtracting() {}
}
