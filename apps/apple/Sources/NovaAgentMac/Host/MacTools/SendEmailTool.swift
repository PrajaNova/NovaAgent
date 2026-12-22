import AppKit
import Foundation
import NovaCore

struct SendEmailTool: MacTool {
    let name = "send_email"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        let to = call.args["to"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let subject = call.args["subject"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let body = call.args["body"] ?? ""

        var components = URLComponents()
        components.scheme = "mailto"
        components.path = to
        var queryItems: [URLQueryItem] = []
        if !subject.isEmpty { queryItems.append(URLQueryItem(name: "subject", value: subject)) }
        if !body.isEmpty { queryItems.append(URLQueryItem(name: "body", value: body)) }
        if !queryItems.isEmpty { components.queryItems = queryItems }

        guard let mailtoURL = components.url else {
            return .unavailable("Could not build email link.")
        }
        let desc: String
        if to.isEmpty {
            desc = subject.isEmpty ? "Draft email" : "Draft email \"\(subject)\""
        } else {
            desc = subject.isEmpty ? "Draft email to \(to)" : "Draft email to \(to): \"\(subject)\""
        }
        return .ready(PreparedMacStep(description: desc) {
            if NSWorkspace.shared.open(mailtoURL) {
                let target = to.isEmpty ? "Mail" : "Mail (to \(to))"
                return ToolResult(text: "Opened email draft in \(target). Nothing was sent.", isError: false, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Could not open Mail.", isError: true, outcome: .completed, description: desc)
        })
    }
}
