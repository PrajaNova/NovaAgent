import Foundation

/// The on-device models: built-ins and models added by link, downloads, the active model, its load options and
/// the model slot's state. The Apple counterpart of Android's `PhoneBrainSettings` + `ModelRegistry`; NovaHost's
/// `models.*` topics watch its subjects.
@MainActor
final class ModelsController {
    private static let activeModelKey = "active_model_id"
    private static let defaultRevKey = "default_rev"
    private static let defaultRevNow = "lfm3"
    private static let contextTokensPrefix = "context_tokens_"
    private static let cpuPrefix = "nova.cpu."
    private static let temperaturePrefix = "nova.temperature."
    private static let thinkingPrefix = "nova.thinking."
    private static let customModelsKey = "nova.customModels"
    nonisolated private static let verifiedMarker = ".verified"
    private static let spaceMultiplier = 1.1

    static let minContextTokens: Int32 = 1_024
    static let defaultContextTokens: Int32 = 8_192
    static let defaultMaxContextTokens: Int32 = 16_384
    static let maxContextTokensCap: Int32 = 32_768
    static let defaultTemperature = 0.1

    let modelsDirectory: URL
    let net: NetClient
    let slot: ModelSlot
    let slotHost: MacSlotHost

    private(set) var states: [String: ModelDownloadState] = [:]
    private(set) var activeModelId: String
    private(set) var slotState: SlotState = .unloaded
    private(set) var customModels: [LlmModel] = []

    let rows = HostSubject<[[String: Any]]>([])
    let slotSubject = HostSubject<[String: Any]>(["state": "Unloaded", "status": "Not loaded"])
    let loadingIds = HostSubject<[String]>([])
    let notice = HostSubject<String?>(nil)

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
        if let data = defaults.data(forKey: Self.customModelsKey),
           let saved = try? JSONDecoder().decode([LlmModel].self, from: data) {
            self.customModels = saved
        }
        let stored = defaults.string(forKey: Self.activeModelKey)
        // A stored Qwen3.5 2B was the old default saved like a choice: it reads as the default (LFM3) until the user picks again.
        // It moves only once LFM3 is downloaded and verified, so a working user is never left without a model.
        let oldDefault = stored == "qwen3_5_2b"
            && defaults.string(forKey: Self.defaultRevKey) != Self.defaultRevNow
            && Self.verifiedModelPath(for: BuiltInModels.default, in: self.modelsDirectory) != nil
        let known = BuiltInModels.all + customModels
        if let stored, !oldDefault, known.contains(where: { $0.id == stored }) {
            self.activeModelId = stored
        } else {
            self.activeModelId = BuiltInModels.default.id
        }
        try? FileManager.default.createDirectory(at: modelsDirectory, withIntermediateDirectories: true)
        refreshStates()
    }

    var allModels: [LlmModel] { BuiltInModels.all + customModels }

    func model(id: String) -> LlmModel? { allModels.first { $0.id == id } }

    var activeModel: LlmModel { model(id: activeModelId) ?? BuiltInModels.default }

    var statusText: String {
        switch slotState {
        case .unloaded: return "Not loaded"
        case .loading: return "Loading…"
        case .ready(let backend): return "Ready on \(backend)"
        case .failed(let error): return "Error: \(Self.describe(error))"
        }
    }

    func slotChanged(_ state: SlotState) {
        slotState = state
        var out: [String: Any] = ["status": statusText]
        switch state {
        case .unloaded: out["state"] = "Unloaded"
        case .loading: out["state"] = "Loading"
        case .ready(let backend):
            out["state"] = "Ready"
            out["backend"] = backend
        case .failed(let error):
            out["state"] = "Failed"
            out["error"] = Self.describe(error)
        }
        slotSubject.send(out)
    }

    // MARK: Options

    static func maxContext(_ model: LlmModel) -> Int32 {
        min(model.maxContextTokens > 0 ? model.maxContextTokens : defaultMaxContextTokens, maxContextTokensCap)
    }

    func contextTokens(for model: LlmModel) -> Int32 {
        let saved = defaults.integer(forKey: Self.contextTokensPrefix + model.id)
        let wanted = saved >= Int(Self.minContextTokens) ? Int32(min(saved, Int(Int32.max))) : Self.defaultContextTokens
        return max(Self.minContextTokens, min(wanted, Self.maxContext(model)))
    }

    /// Metal is right on Apple GPUs, so the GPU is the default here (Android defaults to the CPU for the S22).
    func cpuOnly(for model: LlmModel) -> Bool { defaults.bool(forKey: Self.cpuPrefix + model.id) }

    func temperature(for model: LlmModel) -> Double {
        defaults.object(forKey: Self.temperaturePrefix + model.id) as? Double ?? Self.defaultTemperature
    }

    func thinkingTokens(for model: LlmModel) -> Int32 {
        let saved = Int32(defaults.integer(forKey: Self.thinkingPrefix + model.id))
        return max(0, min(saved, contextTokens(for: model) / 8))
    }

    func loadOptions(for model: LlmModel) -> LlmOptions {
        LlmOptions(
            contextTokens: contextTokens(for: model),
            temperature: temperature(for: model),
            thinkingTokens: thinkingTokens(for: model),
            cpuOnly: cpuOnly(for: model)
        )
    }

    func options(id: String) throws -> [String: Any] {
        guard let model = model(id: id) else { throw HostError(code: "notFound", message: "No model \(id)") }
        return [
            "contextTokens": Int64(contextTokens(for: model)),
            "cpu": cpuOnly(for: model),
            "temperature": temperature(for: model),
            "thinkingTokens": Int64(thinkingTokens(for: model)),
            "min": Int64(Self.minContextTokens),
            "max": Int64(Self.maxContext(model)),
        ]
    }

    func setOptions(id: String, contextTokens: Int32, cpu: Bool, temperature: Double, thinkingTokens: Int32) throws {
        guard let model = model(id: id) else { throw HostError(code: "notFound", message: "No model \(id)") }
        let oldLoad = loadOptions(for: model)
        let clamped = max(Self.minContextTokens, min(contextTokens, Self.maxContext(model)))
        defaults.set(Int(clamped), forKey: Self.contextTokensPrefix + model.id)
        defaults.set(cpu, forKey: Self.cpuPrefix + model.id)
        defaults.set(max(0, min(temperature, 1.5)), forKey: Self.temperaturePrefix + model.id)
        defaults.set(Int(max(0, thinkingTokens)), forKey: Self.thinkingPrefix + model.id)
        slotHost.updateContextTokens(clamped, for: model.id)
        let newLoad = loadOptions(for: model)
        if model.id == activeModelId {
            slot.setLoadOptions(opts: newLoad)
            if newLoad.contextTokens != oldLoad.contextTokens || newLoad.cpuOnly != oldLoad.cpuOnly {
                slot.requestReload()
            }
        }
        publishRows()
    }

    func contextTokensSnapshot() -> [String: Int32] {
        var map: [String: Int32] = [:]
        for model in allModels {
            map[model.id] = contextTokens(for: model)
        }
        return map
    }

    func checkMemory(id: String, contextTokens: Int32, sizeBytes: Int64?) throws -> [String: Any] {
        guard let model = model(id: id) else { throw HostError(code: "notFound", message: "No model \(id)") }
        let size = sizeBytes ?? model.sizeBytes
        let refusal = memoryCheck(
            model: model.memorySpec,
            fileBytes: size,
            contextTokens: contextTokens,
            vision: false,
            availBytes: MacMemory.availableBytes(),
            reserveBytes: MacMemory.reserveBytes
        )
        return [
            "fits": refusal == nil,
            "needBytes": memoryNeed(model: model.memorySpec, fileBytes: size, contextTokens: contextTokens, vision: false),
            "likelyTooBig": isLikelyTooBig(model),
            "belowMinRam": belowMinRam(model: model.memorySpec, totalBytes: MacMemory.totalBytes()),
        ]
    }

    func isLikelyTooBig(_ model: LlmModel) -> Bool {
        likelyTooBig(model: model.memorySpec, sizeBytes: model.sizeBytes, totalBytes: MacMemory.totalBytes())
    }

    // MARK: Rows

    func refreshStates() {
        for model in allModels {
            if case .downloading = states[model.id] {
                continue
            }
            if let path = Self.verifiedModelPath(for: model, in: modelsDirectory) {
                states[model.id] = .ready(path: path)
            } else if case .failed = states[model.id] {
                continue
            } else {
                states[model.id] = .notDownloaded
            }
        }
        publishRows()
    }

    func publishRows() {
        rows.send(allModels.map(encodeRow))
    }

    private func encodeRow(_ model: LlmModel) -> [String: Any] {
        let state = states[model.id] ?? .notDownloaded
        var row: [String: Any]
        var downloaded: Int64 = 0
        var total: Int64 = model.sizeBytes
        switch state {
        case .notDownloaded:
            row = ["state": "NotDownloaded"]
        case .downloading(let bytes, let t):
            let pct = t > 0 ? Int64(min(100, Double(bytes) * 100 / Double(t))) : 0
            row = ["state": "Downloading", "percent": pct]
            downloaded = Int64(clamping: bytes)
            total = Int64(clamping: t)
        case .ready:
            row = ["state": "Ready"]
            downloaded = total
        case .failed(let message, _):
            row = ["state": "Error", "message": message]
        }
        let need = memoryNeed(
            model: model.memorySpec,
            fileBytes: model.sizeBytes,
            contextTokens: contextTokens(for: model),
            vision: false
        )
        return [
            "model": Self.encodeModel(model),
            "row": row,
            "active": model.id == activeModelId,
            "maybeTooBig": isLikelyTooBig(model),
            "hasToken": Keychain.get(Self.tokenAccount(model.id)) != nil,
            "memoryNeedBytes": need,
            "downloadedBytes": downloaded,
            "totalBytes": total,
        ]
    }

    static func encodeModel(_ m: LlmModel) -> [String: Any] {
        [
            "id": m.id,
            "name": m.name,
            "url": m.url,
            "sizeBytes": m.sizeBytes > 0 ? m.sizeBytes as Any : NSNull(),
            "builtIn": m.builtIn,
            "minTotalRamGb": m.minTotalRamGb > 0 ? Int64(m.minTotalRamGb) as Any : NSNull(),
            "maxContextTokens": m.maxContextTokens > 0 ? Int64(m.maxContextTokens) as Any : NSNull(),
            "summary": m.summary.isEmpty ? NSNull() : m.summary as Any,
            "vision": false,
            "tools": true,
            "architecture": NSNull(),
            "parameterCount": NSNull(),
        ]
    }

    /// The model file when it is complete: for a model with a known hash the `.verified` marker must match it,
    /// and with a known size the file must have it.
    nonisolated static func verifiedModelPath(for model: LlmModel, in modelsDirectory: URL) -> String? {
        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let file = dir.appendingPathComponent(model.fileName)
        guard FileManager.default.fileExists(atPath: file.path),
              let attrs = try? FileManager.default.attributesOfItem(atPath: file.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value, size > 0
        else {
            return nil
        }
        if model.sizeBytes > 0, size != model.sizeBytes { return nil }
        if !model.sha256.isEmpty {
            let marker = dir.appendingPathComponent(verifiedMarker)
            guard let hash = try? String(contentsOf: marker, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines),
                  hash == model.sha256.lowercased()
            else { return nil }
        }
        return file.path
    }

    // MARK: Actions

    func download(id: String) {
        guard let model = model(id: id) else { return }
        if case .downloading = states[model.id] { return }
        if Self.verifiedModelPath(for: model, in: modelsDirectory) != nil {
            refreshStates()
            return
        }
        notice.send(nil)
        if !freeSpaceOk(for: model) {
            let neededMb = max(1, Int(ceil(Double(model.sizeBytes) * Self.spaceMultiplier / (1024.0 * 1024.0))))
            states[model.id] = .failed(message: "Needs \(neededMb) MB free", retryable: true)
            publishRows()
            return
        }

        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let part = modelsDirectory.appendingPathComponent("\(model.folderName).part")
        let token = CancelToken()
        cancelTokens[model.id] = token
        states[model.id] = .downloading(bytes: 0, total: UInt64(max(0, model.sizeBytes)))
        publishRows()

        let args = LlmInstallArgs(
            url: model.url,
            sha256: model.sha256.isEmpty ? nil : model.sha256,
            fileName: model.fileName,
            hfToken: Keychain.get(Self.tokenAccount(model.id)) ?? Keychain.get(Keychain.hfTokenKey),
            partPath: part.path,
            destDir: dir.path
        )
        let netClient = net
        let modelId = model.id
        let fallbackTotal = UInt64(max(0, model.sizeBytes))
        let listener = ModelDownloadProgressListener { [weak self] bytes, total in
            Task { @MainActor in
                guard let self, self.cancelTokens[modelId] != nil else { return }
                self.states[modelId] = .downloading(bytes: bytes, total: total ?? fallbackTotal)
                self.publishRows()
            }
        }

        Task.detached(priority: .userInitiated) { [weak self] in
            let outcome: ModelDownloadState
            do {
                _ = try netClient.installLlmModel(args: args, cancel: token, listener: listener)
                outcome = .ready(path: dir.appendingPathComponent(model.fileName).path)
            } catch let err as FfiDownloadError {
                switch err {
                case .Cancelled: outcome = .notDownloaded
                case .Http(let detail, let retryable): outcome = .failed(message: detail, retryable: retryable)
                case .Io(let detail): outcome = .failed(message: detail, retryable: true)
                }
            } catch {
                outcome = .failed(message: error.localizedDescription, retryable: true)
            }
            await MainActor.run {
                guard let self else { return }
                self.cancelTokens.removeValue(forKey: modelId)
                if case .ready = outcome, let path = Self.verifiedModelPath(for: model, in: self.modelsDirectory) {
                    self.states[modelId] = .ready(path: path)
                } else {
                    self.states[modelId] = outcome
                }
                self.publishRows()
            }
        }
    }

    func cancelDownload(id: String) {
        cancelTokens[id]?.cancel()
    }

    func delete(id: String, then: (@MainActor () -> Void)? = nil) {
        guard let model = model(id: id) else { return }
        cancelTokens[model.id]?.cancel()
        cancelTokens.removeValue(forKey: model.id)
        let isActive = model.id == activeModelId
        let dir = modelsDirectory.appendingPathComponent(model.folderName, isDirectory: true)
        let part = modelsDirectory.appendingPathComponent("\(model.folderName).part")
        let slotRef = slot
        Task.detached(priority: .userInitiated) { [weak self] in
            if isActive { slotRef.evictBegin(reason: .delete) }
            try? FileManager.default.removeItem(at: dir)
            netDeletePart(partPath: part.path)
            if isActive { slotRef.evictEnd(reason: .delete) }
            await MainActor.run {
                self?.states[model.id] = .notDownloaded
                self?.publishRows()
                then?()
            }
        }
    }

    /// Makes `id` the active model. Returns false (with a notice) when it isn't downloaded.
    @discardableResult
    func use(id: String) -> Bool {
        guard let model = model(id: id) else { return false }
        guard states[model.id]?.isReady == true else {
            notice.send("Download \(model.name) first.")
            return false
        }
        guard model.id != activeModelId else { return true }
        notice.send(nil)
        activeModelId = model.id
        defaults.set(model.id, forKey: Self.activeModelKey)
        defaults.set(Self.defaultRevNow, forKey: Self.defaultRevKey)
        publishRows()
        let slotRef = slot
        let hostRef = slotHost
        let opts = loadOptions(for: model)
        Task.detached(priority: .userInitiated) {
            slotRef.evictBegin(reason: .switch)
            hostRef.updateActiveModel(model)
            slotRef.setLoadOptions(opts: opts)
            slotRef.evictEnd(reason: .switch)
        }
        return true
    }

    /// Uses `id` and loads it now, so the first reply doesn't wait for the load.
    func load(id: String) {
        guard use(id: id), !loadingIds.value.contains(id) else { return }
        loadingIds.send(loadingIds.value + [id])
        let slotRef = slot
        Task.detached(priority: .userInitiated) { [weak self] in
            slotRef.awaitSwitch()
            let failure: String?
            do {
                try slotRef.warmUp()
                failure = nil
            } catch let e as FfiLlmError {
                failure = Self.describe(e)
            } catch {
                failure = "\(error)"
            }
            await MainActor.run {
                guard let self else { return }
                self.loadingIds.send(self.loadingIds.value.filter { $0 != id })
                if let failure { self.notice.send(failure) }
            }
        }
    }

    // MARK: Models added by link

    static func tokenAccount(_ id: String) -> String { "hf_model_token_\(id)" }

    func add(
        url rawUrl: String,
        name: String?,
        token: String?,
        minRamGb: Double?,
        sizeBytes: Int64?,
        sha256: String?,
        maxContextTokens: Int32?
    ) -> [String: Any] {
        let url = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parsed = URL(string: url), parsed.scheme?.lowercased() == "https", parsed.host != nil else {
            return ["invalid": "Enter an https:// link to a .gguf file"]
        }
        let path = (url.split(separator: "?").first.map(String.init) ?? url).lowercased()
        guard path.hasSuffix(".gguf") else {
            return ["invalid": "The link must point to a .gguf file"]
        }
        if let existing = allModels.first(where: { $0.url == url }) {
            return ["invalid": "\(existing.name) is already in the list"]
        }
        let fileName = parsed.lastPathComponent
        let display = name?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty
            ?? fileName.replacingOccurrences(of: ".gguf", with: "", options: .caseInsensitive)
        let id = "custom_" + String(UUID().uuidString.prefix(8)).lowercased()
        let model = LlmModel(
            id: id,
            name: display,
            url: url,
            sha256: sha256?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? "",
            sizeBytes: sizeBytes ?? 0,
            memoryBytes: 0,
            minTotalRamGb: Int32(minRamGb.map { $0.rounded(.up) } ?? 0),
            maxContextTokens: maxContextTokens ?? 0,
            summary: "",
            builtIn: false
        )
        if let token = token?.trimmingCharacters(in: .whitespacesAndNewlines), !token.isEmpty {
            Keychain.set(token, for: Self.tokenAccount(id))
        }
        customModels.append(model)
        saveCustom()
        refreshStates()
        return ["added": Self.encodeModel(model)]
    }

    func edit(id: String, name: String, token: [String: Any]?) throws {
        guard let idx = customModels.firstIndex(where: { $0.id == id }) else {
            throw HostError(code: "notFound", message: "Only models added by link can be edited")
        }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { customModels[idx].name = trimmed }
        if token?["clear"] as? Bool == true {
            Keychain.delete(Self.tokenAccount(id))
        } else if let set = token?["set"] as? String {
            Keychain.set(set, for: Self.tokenAccount(id))
        }
        saveCustom()
        publishRows()
    }

    func remove(id: String) {
        guard customModels.contains(where: { $0.id == id }) else { return }
        let wasActive = id == activeModelId
        delete(id: id) { [weak self] in
            guard let self else { return }
            self.customModels.removeAll { $0.id == id }
            Keychain.delete(Self.tokenAccount(id))
            self.states.removeValue(forKey: id)
            self.saveCustom()
            if wasActive {
                self.activeModelId = BuiltInModels.default.id
                self.defaults.set(self.activeModelId, forKey: Self.activeModelKey)
                self.slotHost.updateActiveModel(BuiltInModels.default)
                self.slot.setLoadOptions(opts: self.loadOptions(for: BuiltInModels.default))
            }
            self.publishRows()
        }
    }

    private func saveCustom() {
        if let data = try? JSONEncoder().encode(customModels) {
            defaults.set(data, forKey: Self.customModelsKey)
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

    nonisolated static func describe(_ error: FfiLlmError) -> String {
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

extension String {
    var nonEmpty: String? { isEmpty ? nil : self }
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
