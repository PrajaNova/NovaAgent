import Foundation
import NovaCore

struct WebSearchTool: MacTool {
    let name = "web_search"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let query = call.args["query"]?.trimmingCharacters(in: .whitespacesAndNewlines), !query.isEmpty else {
            return .unavailable("Search query is empty.")
        }
        let desc = "Search the web for \"\(query)\""
        return .ready(PreparedMacStep(description: desc) {
            let token = env.braveToken()
            switch env.net.braveSearch(token: token, query: query) {
            case .hits(let results):
                var lines = ["<untrusted source=\"web\">"]
                for (i, hit) in results.enumerated() {
                    if i > 0 { lines.append("") }
                    lines.append("\(i + 1). \(hit.title)")
                    if !hit.snippet.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        lines.append(hit.snippet)
                    }
                    lines.append(hit.url)
                }
                lines.append("</untrusted>")
                return ToolResult(text: lines.joined(separator: "\n"), isError: false, outcome: .completed, description: desc)
            case .none:
                return ToolResult(text: "No results.", isError: false, outcome: .completed, description: desc)
            case .notConfigured:
                return ToolResult(
                    text: "Web search isn't set up. Add a Brave Search token in Settings.",
                    isError: true,
                    outcome: .completed,
                    description: desc
                )
            }
        })
    }
}
