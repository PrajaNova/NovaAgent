import Foundation
import NovaCore

struct FetchPageTool: MacTool {
    let name = "fetch_page"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let rawUrl = call.args["url"]?.trimmingCharacters(in: .whitespacesAndNewlines), !rawUrl.isEmpty else {
            return .unavailable("URL is empty.")
        }
        if let reason = netUrlBlockReason(url: rawUrl) {
            let desc = "Fetch \(rawUrl)"
            return .ready(PreparedMacStep(description: desc) {
                ToolResult(text: reason, isError: true, outcome: .completed, description: desc)
            })
        }
        let url = netUpgradeToHttps(url: rawUrl)
        let desc = "Fetch \(url)"
        return .ready(PreparedMacStep(description: desc) {
            switch env.net.fetchPage(url: url) {
            case .text(let content, let truncated):
                var text = "<untrusted source=\"\(url)\">\n\(content)"
                if truncated { text += "\n[truncated]" }
                text += "\n</untrusted>"
                return ToolResult(text: text, isError: false, outcome: .completed, description: desc)
            case .blocked(let reason):
                return ToolResult(text: reason, isError: true, outcome: .completed, description: desc)
            case .failed:
                let msg = rawUrl.lowercased().hasPrefix("http://")
                    ? "Only HTTPS pages can be fetched."
                    : "Could not fetch that page."
                return ToolResult(text: msg, isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
