import Foundation

/// A `.gguf` model entry mirroring Android `core/LlmModel.kt`: built in, or added by link
/// (then `sha256` may be empty and `sizeBytes` 0 when unknown).
struct LlmModel: Identifiable, Hashable, Sendable, Codable {
    let id: String
    var name: String
    let url: String
    let sha256: String
    let sizeBytes: Int64
    let memoryBytes: Int64
    let minTotalRamGb: Int32
    let maxContextTokens: Int32
    let summary: String
    var builtIn: Bool = true

    var folderName: String { "llm_\(id)" }

    var fileName: String {
        let base = url.split(separator: "#").first.map(String.init) ?? url
        let noQuery = base.split(separator: "?").first.map(String.init) ?? base
        return noQuery.split(separator: "/").last.map(String.init) ?? "\(id).gguf"
    }

    var memorySpec: ModelMemorySpec {
        ModelMemorySpec(
            name: name,
            memoryBytes: memoryBytes > 0 ? memoryBytes : nil,
            measuredPeakBytes: nil,
            measuredVisionPeakBytes: nil,
            minTotalRamGb: minTotalRamGb > 0 ? minTotalRamGb : nil
        )
    }

    func formattedSize() -> String {
        if sizeBytes >= 1_000_000_000 {
            return String(format: "%.1f GB", Double(sizeBytes) / 1_000_000_000.0)
        }
        return "\(sizeBytes / 1_000_000) MB"
    }
}

enum BuiltInModels {
    /// The default (owner, 2026-12-23).
    static let lfm3_1_7B = LlmModel(
        id: "lfm3_1_7b",
        name: "LFM3 1.7B",
        url: "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/cd0c74c575b5c416f3011b5b4c298077f26ca8c2/LFM3-1.7B-QAD-Q4_0.gguf",
        sha256: "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
        sizeBytes: 1_049_615_680,
        memoryBytes: 2_000_000_000,
        minTotalRamGb: 6,
        maxContextTokens: 4_096,
        summary: "Fast everyday chat and local tool calling."
    )

    static let qwen35_2B = LlmModel(
        id: "qwen3_5_2b",
        name: "Qwen3.5 2B",
        url: "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q4_0.gguf",
        sha256: "cd70221bebaee0503e0f6717e174250cd7825aa88438b3aabec9ad55731d9bb1",
        sizeBytes: 1_214_873_856,
        memoryBytes: 2_600_000_000,
        minTotalRamGb: 6,
        maxContextTokens: 4_096,
        summary: "Fast everyday chat and local tool calling."
    )

    static let qwen35_4B = LlmModel(
        id: "qwen3_5_4b",
        name: "Qwen3.5 4B",
        url: "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_0.gguf",
        sha256: "298fcb5fe7a77ccc79745ae24751560c5ac56874caff4bb39b1f2055bd72b8bb",
        sizeBytes: 2_583_221_408,
        memoryBytes: 3_900_000_000,
        minTotalRamGb: 8,
        maxContextTokens: 4_096,
        summary: "Balanced everyday chat and local tool calling."
    )

    static let all: [LlmModel] = [lfm3_1_7B, qwen35_2B, qwen35_4B]
    static let `default`: LlmModel = lfm3_1_7B

    static func model(id: String) -> LlmModel? {
        all.first { $0.id == id }
    }
}

enum ModelDownloadState: Equatable, Sendable {
    case notDownloaded
    case downloading(bytes: UInt64, total: UInt64)
    case ready(path: String)
    case failed(message: String, retryable: Bool)

    var isReady: Bool {
        if case .ready = self { return true }
        return false
    }

    var readyPath: String? {
        if case .ready(let path) = self { return path }
        return nil
    }
}

enum MacMemory {
    static let reserveBytes: Int64 = 512 * 1024 * 1024
    static let defaultContextTokens: Int32 = 4_096

    static func totalBytes() -> Int64 {
        Int64(ProcessInfo.processInfo.physicalMemory)
    }

    static func availableBytes() -> Int64 {
        var stats = vm_statistics64()
        var count = mach_msg_type_number_t(MemoryLayout<vm_statistics64>.size / MemoryLayout<integer_t>.size)
        let host = mach_host_self()
        defer { mach_port_deallocate(mach_task_self_, host) }
        let result = withUnsafeMutablePointer(to: &stats) { ptr in
            ptr.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { intPtr in
                host_statistics64(host, HOST_VM_INFO64, intPtr, &count)
            }
        }
        guard result == KERN_SUCCESS else {
            return totalBytes() / 2
        }
        var pageSize: vm_size_t = 0
        host_page_size(host, &pageSize)
        let reclaimable = UInt64(stats.free_count) + UInt64(stats.inactive_count) + UInt64(stats.purgeable_count)
        return Int64(min(reclaimable * UInt64(pageSize), UInt64(Int64.max)))
    }
}
