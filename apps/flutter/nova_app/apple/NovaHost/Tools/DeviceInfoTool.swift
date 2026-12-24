import Foundation

struct DeviceInfoTool: MacTool {
    let name = "device_info"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        .ready(PreparedMacStep(description: "Check device info") {
            let info = ProcessInfo.processInfo
            let os = info.operatingSystemVersionString
            let host = PlatformSupport.deviceName
            let ramGb = String(format: "%.1f", Double(info.physicalMemory) / 1_000_000_000.0)
            let freeDisk = Self.freeDiskGb()
            var lines = [
                "Device: \(host)",
                "\(PlatformSupport.osName): \(os)",
                "Memory: \(ramGb) GB",
            ]
            if let freeDisk {
                lines.append("Free storage: \(freeDisk) GB")
            }
            lines.append("CPU cores: \(info.processorCount)")
            return ToolResult(text: lines.joined(separator: "\n"), isError: false, outcome: .completed, description: "Check device info")
        })
    }

    private static func freeDiskGb() -> String? {
        let home = PlatformSupport.home
        guard let values = try? home.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
              let bytes = values.volumeAvailableCapacityForImportantUsage
        else { return nil }
        return String(format: "%.1f", Double(bytes) / 1_000_000_000.0)
    }
}
