import AppKit
import Foundation
import NovaCore

struct OpenLinkTool: MacTool {
    let name = "open_link"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let raw = call.args["url"]?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return .unavailable("Link is empty.")
        }
        let encoded = Self.encodeQuerySpaces(raw)
        guard let url = URL(string: encoded),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = url.host, !host.isEmpty,
              url.user == nil
        else {
            return .unavailable("Only valid http or https links can be opened.")
        }
        let desc = "Open link \(url.absoluteString)"
        return .ready(PreparedMacStep(description: desc) {
            let ok = NSWorkspace.shared.open(url)
            if ok {
                return ToolResult(text: "Opened \(url.absoluteString).", isError: false, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Could not open link.", isError: true, outcome: .completed, description: desc)
        })
    }

    private static func encodeQuerySpaces(_ raw: String) -> String {
        guard let idx = raw.firstIndex(of: "?") else { return raw }
        return String(raw[..<idx]) + String(raw[idx...]).replacingOccurrences(of: " ", with: "+")
    }
}
