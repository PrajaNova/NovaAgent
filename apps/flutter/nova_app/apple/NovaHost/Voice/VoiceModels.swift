import Foundation

/// Identifiers for the on-device voice models (same raw values as Android `VoiceModelId`).
enum VoiceModelId: String, CaseIterable {
    case vad = "VAD"
    case asrMoonshineBaseEn = "ASR_MOONSHINE_BASE_EN"
    case ttsSupertonicEn = "TTS_SUPERTONIC_EN"
    case kwsEn = "KWS_EN"

    /// The three models that make up NovaAgent's voice pack (KWS is Android-only).
    static let pack: [VoiceModelId] = [.vad, .asrMoonshineBaseEn, .ttsSupertonicEn]
}

/// Static metadata and integrity pin for a downloadable voice model (same catalog as Android `VoiceModels.kt`).
struct VoiceModelSpec {
    let id: VoiceModelId
    let url: String
    let sha256: String
    let archive: Bool
    let keepPatterns: [String]
    let approxBytes: Int64
    let license: String

    var fileName: String {
        let noQuery = url.split(separator: "?", maxSplits: 1).first.map(String.init) ?? url
        let last = (noQuery as NSString).lastPathComponent
        return last.isEmpty ? "model.bin" : last
    }

    static let all: [VoiceModelSpec] = [
        VoiceModelSpec(
            id: .vad,
            url: "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.int8.onnx",
            sha256: "c36d490aff5ab924ca6c7aeec4d8f6bd3d22db6fa17611b9c5b17eae58ac3a20",
            archive: false,
            keepPatterns: [#"silero_vad\.int8\.onnx$"#],
            approxBytes: 212_860,
            license: "MIT"
        ),
        VoiceModelSpec(
            id: .asrMoonshineBaseEn,
            url: "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2",
            sha256: "43232c1d13013d37317163baec3135bd771a186a4356f28c889bab453bb0e891",
            archive: true,
            keepPatterns: [
                #"(?:^|/)encoder_model\.ort$"#,
                #"(?:^|/)decoder_model_merged\.ort$"#,
                #"(?:^|/)tokens\.txt$"#,
            ],
            approxBytes: 111_266_225,
            license: "MIT"
        ),
        VoiceModelSpec(
            id: .ttsSupertonicEn,
            url: "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
            sha256: "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427",
            archive: true,
            keepPatterns: [
                #"(?:^|/)(?:duration_predictor|text_encoder|vector_estimator|vocoder)\.int8\.onnx$"#,
                #"(?:^|/)tts\.json$"#,
                #"(?:^|/)unicode_indexer\.bin$"#,
                #"(?:^|/)voice\.bin$"#,
            ],
            approxBytes: 128_774_318,
            license: "OpenRAIL-M"
        ),
    ]

    static let byId: [VoiceModelId: VoiceModelSpec] = Dictionary(uniqueKeysWithValues: all.map { ($0.id, $0) })
}

enum VoiceModelState: Equatable {
    case missing
    case downloading(bytes: Int64, total: Int64)
    case extracting
    case ready(dir: URL)
    case failed(reason: String, retryable: Bool)

    func encode(id: VoiceModelId, knownTotal: Int64?) -> [String: Any] {
        switch self {
        case .missing:
            return ["id": id.rawValue, "state": "Missing", "total": knownTotal as Any? ?? NSNull()]
        case .downloading(let bytes, let total):
            return ["id": id.rawValue, "state": "Downloading", "bytes": bytes, "total": total]
        case .extracting:
            return ["id": id.rawValue, "state": "Extracting"]
        case .ready:
            return ["id": id.rawValue, "state": "Ready"]
        case .failed(let reason, let retryable):
            return ["id": id.rawValue, "state": "Failed", "reason": reason, "retryable": retryable]
        }
    }
}

enum VoicePackError: Equatable {
    case noSpace(neededMb: Int64)
    case noConnection
    case downloadFailed

    var wireCode: String {
        switch self {
        case .noSpace(let mb): return "NoSpace:\(mb)"
        case .noConnection: return "NoConnection"
        case .downloadFailed: return "DownloadFailed"
        }
    }

    var userMessage: String {
        switch self {
        case .noSpace(let mb): return "Not enough space. Free up \(mb) MB and try again."
        case .noConnection: return "No internet connection."
        case .downloadFailed: return "Download failed. Try again."
        }
    }
}

enum VoicePackState: Equatable {
    case missing
    case updateAvailable
    case downloading(bytes: Int64, total: Int64)
    case ready
    case failed(VoicePackError)

    func encode() -> [String: Any] {
        switch self {
        case .missing: return ["state": "Missing"]
        case .updateAvailable: return ["state": "UpdateAvailable"]
        case .downloading(let bytes, let total): return ["state": "Downloading", "bytes": bytes, "total": total]
        case .ready: return ["state": "Ready"]
        case .failed(let err): return ["state": "Failed", "error": err.wireCode, "message": err.userMessage]
        }
    }
}

/// Downloads (resumable), verifies (SHA-256), and installs (atomic move) voice models into
/// `<dataDirectory>/voice/<id>` via Rust `nova-net` (`NetClient.installVoiceModel`), mirroring Android `ModelManager`.
@MainActor
final class VoiceModelManager {
    private static let verifiedMarker = ".verified"
    private static let spaceMultiplier = 2.2
    private static let singleFileSpaceMultiplier = 1.1
    private static let bytesPerMiB = 1024.0 * 1024.0

    private let rootDir: URL
    private let net: NetClient
    let pack: HostSubject<VoicePackState>
    private let states: [VoiceModelId: HostSubject<VoiceModelState>]

    private var cancelTokens: [VoiceModelId: CancelToken] = [:]
    private var modelTasks: [VoiceModelId: Task<Void, Never>] = [:]
    private var packTask: Task<Void, Never>?
    private var packCancelled = false

    init(dataDirectory: URL, net: NetClient) {
        self.rootDir = dataDirectory.appendingPathComponent("voice", isDirectory: true)
        self.net = net
        var initial: [VoiceModelId: HostSubject<VoiceModelState>] = [:]
        for id in VoiceModelId.allCases {
            initial[id] = HostSubject(.missing)
        }
        self.states = initial
        self.pack = HostSubject(.missing)
        refreshExisting()
    }

    func stateSubject(for id: VoiceModelId) -> HostSubject<VoiceModelState> {
        states[id] ?? HostSubject(.missing)
    }

    func readyDir(for id: VoiceModelId) -> URL? {
        let dir = modelDir(id)
        if Self.isReadyDir(id: id, dir: dir) {
            if case .ready = stateSubject(for: id).value {
                return dir
            }
            stateSubject(for: id).send(.ready(dir: dir))
            refreshPackIfIdle()
            return dir
        }
        if case .ready = stateSubject(for: id).value {
            stateSubject(for: id).send(.missing)
            refreshPackIfIdle()
        }
        return nil
    }

    var isPackReady: Bool {
        VoiceModelId.pack.allSatisfy { Self.isReadyDir(id: $0, dir: modelDir($0)) }
    }

    func downloadPack() {
        if packTask != nil { return }
        let missing = VoiceModelId.pack.filter { !Self.isReadyDir(id: $0, dir: modelDir($0)) }
        if missing.isEmpty {
            pack.send(.ready)
            return
        }
        let needed = missing.reduce(Int64(0)) { $0 + Self.requiredBytes(VoiceModelSpec.byId[$1]!) }
        let avail = availableBytes()
        if avail < needed {
            let deficit = max(1, needed - avail)
            let mb = max(1, Int64(ceil(Double(deficit) / Self.bytesPerMiB)))
            pack.send(.failed(.noSpace(neededMb: mb)))
            return
        }

        let totalBytes = VoiceModelId.pack.reduce(Int64(0)) { $0 + (VoiceModelSpec.byId[$1]?.approxBytes ?? 0) }
        var completedBytes = VoiceModelId.pack
            .filter { !missing.contains($0) }
            .reduce(Int64(0)) { $0 + (VoiceModelSpec.byId[$1]?.approxBytes ?? 0) }

        packCancelled = false
        pack.send(.downloading(bytes: completedBytes, total: totalBytes))

        packTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.packTask = nil }
            for id in missing {
                if self.packCancelled || Task.isCancelled {
                    self.pack.send(self.computeIdlePackState())
                    return
                }
                guard let spec = VoiceModelSpec.byId[id] else { continue }
                let baseBytes = completedBytes
                let err = await self.runModelDownload(id: id) { modelBytes in
                    let clamped = min(totalBytes, baseBytes + modelBytes)
                    self.pack.send(.downloading(bytes: clamped, total: totalBytes))
                }
                if self.packCancelled || Task.isCancelled {
                    self.pack.send(self.computeIdlePackState())
                    return
                }
                if let err {
                    self.pack.send(.failed(err))
                    return
                }
                if !Self.isReadyDir(id: id, dir: self.modelDir(id)) {
                    self.pack.send(.failed(.downloadFailed))
                    return
                }
                completedBytes += spec.approxBytes
                self.pack.send(.downloading(bytes: min(totalBytes, completedBytes), total: totalBytes))
            }
            self.pack.send(self.isPackReady ? .ready : .failed(.downloadFailed))
        }
    }

    func download(id: VoiceModelId) {
        guard let _ = VoiceModelSpec.byId[id] else { return }
        if readyDir(for: id) != nil { return }
        if modelTasks[id] != nil { return }
        modelTasks[id] = Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.modelTasks[id] = nil
                self.refreshPackIfIdle()
            }
            _ = await self.runModelDownload(id: id, onProgressBytes: nil)
        }
    }

    func cancel(id: VoiceModelId) {
        cancelTokens[id]?.cancel()
        cancelTokens[id] = nil
        modelTasks[id]?.cancel()
        modelTasks[id] = nil
        if case .downloading = stateSubject(for: id).value {
            stateSubject(for: id).send(.missing)
        }
        refreshPackIfIdle()
    }

    func deletePack() {
        packCancelled = true
        packTask?.cancel()
        for id in VoiceModelId.pack {
            cancelTokens[id]?.cancel()
            cancelTokens[id] = nil
            modelTasks[id]?.cancel()
            modelTasks[id] = nil
            removeFiles(id: id)
            stateSubject(for: id).send(.missing)
        }
        pack.send(.missing)
    }

    func delete(id: VoiceModelId) {
        cancelTokens[id]?.cancel()
        cancelTokens[id] = nil
        modelTasks[id]?.cancel()
        modelTasks[id] = nil
        removeFiles(id: id)
        stateSubject(for: id).send(.missing)
        refreshPackIfIdle()
    }

    // MARK: Internals

    private func refreshExisting() {
        for id in VoiceModelId.pack {
            let dir = modelDir(id)
            if Self.isReadyDir(id: id, dir: dir) {
                stateSubject(for: id).send(.ready(dir: dir))
            } else {
                stateSubject(for: id).send(.missing)
            }
        }
        pack.send(computeIdlePackState())
    }

    private func computeIdlePackState() -> VoicePackState {
        let readyCount = VoiceModelId.pack.filter { Self.isReadyDir(id: $0, dir: modelDir($0)) }.count
        if readyCount == VoiceModelId.pack.count { return .ready }
        return readyCount > 0 ? .updateAvailable : .missing
    }

    private func refreshPackIfIdle() {
        if packTask != nil { return }
        pack.send(computeIdlePackState())
    }

    private func runModelDownload(id: VoiceModelId, onProgressBytes: ((Int64) -> Void)?) async -> VoicePackError? {
        guard let spec = VoiceModelSpec.byId[id] else { return .downloadFailed }
        let dest = modelDir(id)
        if Self.isReadyDir(id: id, dir: dest) {
            stateSubject(for: id).send(.ready(dir: dest))
            return nil
        }
        let needed = Self.requiredBytes(spec)
        let avail = availableBytes()
        if avail < needed {
            let deficit = max(1, needed - avail)
            let mb = max(1, Int64(ceil(Double(deficit) / Self.bytesPerMiB)))
            stateSubject(for: id).send(.failed(reason: "Needs \(mb) MB free", retryable: true))
            return .noSpace(neededMb: mb)
        }

        try? FileManager.default.createDirectory(at: rootDir, withIntermediateDirectories: true)
        let part = partFile(id)
        let tmp = tmpDir(id)
        let token = CancelToken()
        cancelTokens[id] = token
        defer { if cancelTokens[id] === token { cancelTokens[id] = nil } }

        let subject = stateSubject(for: id)
        subject.send(.downloading(bytes: 0, total: spec.approxBytes))

        let listener = VoiceDownloadListener(
            onProgress: { bytes, total in
                Task { @MainActor in
                    let b = Int64(clamping: bytes)
                    let t = total.map { Int64(clamping: $0) } ?? spec.approxBytes
                    subject.send(.downloading(bytes: b, total: t))
                    onProgressBytes?(b)
                }
            },
            onExtracting: {
                Task { @MainActor in subject.send(.extracting) }
            }
        )

        let args = VoiceInstallArgs(
            url: spec.url,
            sha256: spec.sha256,
            archive: spec.archive,
            keepPatterns: spec.keepPatterns,
            fileName: spec.fileName,
            approxBytes: UInt64(max(0, spec.approxBytes)),
            partPath: part.path,
            tmpDir: tmp.path,
            destDir: dest.path
        )
        let netRef = self.net
        let outcome: Result<Void, Error> = await Task.detached {
            do {
                try netRef.installVoiceModel(args: args, cancel: token, listener: listener)
                return .success(())
            } catch {
                return .failure(error)
            }
        }.value

        switch outcome {
        case .success:
            if Self.isReadyDir(id: id, dir: dest) {
                subject.send(.ready(dir: dest))
                return nil
            }
            subject.send(.failed(reason: "Download verification failed", retryable: true))
            return .downloadFailed
        case .failure(let error):
            if let dl = error as? FfiDownloadError {
                switch dl {
                case .Cancelled:
                    if !Self.isReadyDir(id: id, dir: dest) { subject.send(.missing) }
                    return .downloadFailed
                case .Http(let detail, let retryable):
                    subject.send(.failed(reason: detail, retryable: retryable))
                    return .downloadFailed
                case .Io(let detail):
                    subject.send(.failed(reason: detail, retryable: true))
                    return Self.classifyIoError(detail)
                }
            }
            let msg = error.localizedDescription
            subject.send(.failed(reason: msg, retryable: true))
            return Self.classifyIoError(msg)
        }
    }

    private func removeFiles(id: VoiceModelId) {
        let fm = FileManager.default
        try? fm.removeItem(at: modelDir(id))
        netDeletePart(partPath: partFile(id).path)
        try? fm.removeItem(at: tmpDir(id))
    }

    private func modelDir(_ id: VoiceModelId) -> URL {
        rootDir.appendingPathComponent(id.rawValue.lowercased(), isDirectory: true)
    }

    private func partFile(_ id: VoiceModelId) -> URL {
        rootDir.appendingPathComponent("\(id.rawValue.lowercased()).part")
    }

    private func tmpDir(_ id: VoiceModelId) -> URL {
        rootDir.appendingPathComponent("\(id.rawValue.lowercased()).tmp", isDirectory: true)
    }

    private func availableBytes() -> Int64 {
        let probe = FileManager.default.fileExists(atPath: rootDir.path) ? rootDir : rootDir.deletingLastPathComponent()
        if let values = try? probe.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]) {
            if let important = values.volumeAvailableCapacityForImportantUsage, important > 0 { return important }
            if let cap = values.volumeAvailableCapacity { return Int64(cap) }
        }
        return Int64.max / 2
    }

    private static func requiredBytes(_ spec: VoiceModelSpec) -> Int64 {
        Int64(ceil(Double(spec.approxBytes) * (spec.archive ? spaceMultiplier : singleFileSpaceMultiplier)))
    }

    private static func classifyIoError(_ detail: String) -> VoicePackError {
        let lower = detail.lowercased()
        let hints = ["connect", "network", "dns", "host", "offline", "unreachable", "resolve", "timed out", "timeout"]
        return hints.contains(where: { lower.contains($0) }) ? .noConnection : .downloadFailed
    }

    static func isReadyDir(id: VoiceModelId, dir: URL) -> Bool {
        guard let spec = VoiceModelSpec.byId[id] else { return false }
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: dir.path, isDirectory: &isDir), isDir.boolValue else { return false }
        let marker = dir.appendingPathComponent(verifiedMarker)
        guard let recorded = try? String(contentsOf: marker, encoding: .utf8)
            .trimmingCharacters(in: .whitespacesAndNewlines),
              recorded.caseInsensitiveCompare(spec.sha256) == .orderedSame
        else { return false }
        guard let enumerator = fm.enumerator(at: dir, includingPropertiesForKeys: [.isRegularFileKey]) else { return false }
        var relPaths: [String] = []
        let prefix = dir.standardizedFileURL.path + "/"
        for case let fileURL as URL in enumerator {
            let name = fileURL.lastPathComponent
            if name == verifiedMarker { continue }
            guard (try? fileURL.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else { continue }
            let full = fileURL.standardizedFileURL.path
            if full.hasPrefix(prefix) { relPaths.append(String(full.dropFirst(prefix.count))) }
        }
        if relPaths.isEmpty { return false }
        if spec.archive {
            for pattern in spec.keepPatterns {
                guard let regex = try? NSRegularExpression(pattern: pattern) else { return false }
                let matched = relPaths.contains { rel in
                    regex.firstMatch(in: rel, range: NSRange(rel.startIndex..., in: rel)) != nil
                }
                if !matched { return false }
            }
        }
        return true
    }
}

private final class VoiceDownloadListener: DownloadListener, @unchecked Sendable {
    private let progressHandler: @Sendable (UInt64, UInt64?) -> Void
    private let extractingHandler: @Sendable () -> Void

    init(
        onProgress: @escaping @Sendable (UInt64, UInt64?) -> Void,
        onExtracting: @escaping @Sendable () -> Void
    ) {
        self.progressHandler = onProgress
        self.extractingHandler = onExtracting
    }

    func onProgress(bytes: UInt64, total: UInt64?) {
        progressHandler(bytes, total)
    }

    func onExtracting() {
        extractingHandler()
    }
}
