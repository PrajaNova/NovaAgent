
#if os(macOS)
import AppKit
#endif
import Foundation

struct OpenAppTool: MacTool {
    let name = "open_app"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let query = call.args["name"]?.trimmingCharacters(in: .whitespacesAndNewlines), !query.isEmpty else {
            return .unavailable("App name is empty.")
        }
        let apps = MacTools.installedApps()
        let hits = env.core.appSearchFilter(query: query, apps: apps)
        guard let hit = hits.first else {
            return .unavailable("I couldn't find an app named \"\(query)\".")
        }
        let url = URL(fileURLWithPath: hit.id)
        let desc = "Open \(hit.label)"
        #if os(macOS)
        return .ready(PreparedMacStep(description: desc) {
            let config = NSWorkspace.OpenConfiguration()
            let sem = DispatchSemaphore(value: 0)
            let errBox = OpenErrorBox()
            NSWorkspace.shared.openApplication(at: url, configuration: config) { _, error in
                errBox.set(error?.localizedDescription)
                sem.signal()
            }
            _ = sem.wait(timeout: .now() + .seconds(10))
            if let err = errBox.get() {
                return ToolResult(text: "Could not open \(hit.label): \(err)", isError: true, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Opened \(hit.label).", isError: false, outcome: .completed, description: desc)
        })
        #else
        _ = url
        return .unavailable("Opening other apps isn't available on \(PlatformSupport.osName).")
        #endif
    }

    private final class OpenErrorBox: @unchecked Sendable {
        private let lock = NSLock()
        private var message: String?
        func set(_ message: String?) { lock.lock(); self.message = message; lock.unlock() }
        func get() -> String? { lock.lock(); defer { lock.unlock() }; return message }
    }
}
