import AppKit
import Foundation
import NovaCore

struct OpenFileTool: MacTool {
    let name = "open_file"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let rawPath = call.args["path"]?.trimmingCharacters(in: .whitespacesAndNewlines), !rawPath.isEmpty else {
            return .unavailable("File path is empty.")
        }
        guard let url = MacFileGate.resolveAllowedPath(rawPath) else {
            return .unavailable("Files can only be opened inside Documents, Desktop, or Downloads.")
        }
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else {
            return .unavailable("File not found.")
        }
        let desc = "Open file \(url.lastPathComponent)"
        return .ready(PreparedMacStep(description: desc) {
            if NSWorkspace.shared.open(url) {
                return ToolResult(text: "Opened \(url.path).", isError: false, outcome: .completed, description: desc)
            }
            return ToolResult(text: "No app could open \(url.lastPathComponent).", isError: true, outcome: .completed, description: desc)
        })
    }
}
