import NovaCore
import SwiftUI

struct MessageBubble: View {
    let message: DisplayMessage

    var body: some View {
        HStack {
            if message.fromUser {
                Spacer(minLength: 60)
            }

            VStack(alignment: message.fromUser ? .trailing : .leading, spacing: 4) {
                if message.text.isEmpty && message.isStreaming {
                    ProgressView()
                        .controlSize(.small)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 2)
                } else {
                    Text(renderedText)
                        .textSelection(.enabled)
                        .frame(alignment: .leading)
                }
                if message.tainted && !message.fromUser {
                    Label("Uses external data", systemImage: "shield.lefthalf.filled")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                if let stats = message.stats, !message.fromUser {
                    Text(formatReplyStats(stats: stats))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(
                message.fromUser
                    ? Color.accentColor.opacity(0.18)
                    : Color.secondary.opacity(0.12),
                in: RoundedRectangle(cornerRadius: 12, style: .continuous)
            )

            if !message.fromUser {
                Spacer(minLength: 60)
            }
        }
    }

    private var renderedText: AttributedString {
        if message.fromUser {
            return AttributedString(message.text)
        }
        if let parsed = try? AttributedString(
            markdown: message.text,
            options: AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        ) {
            return parsed
        }
        return AttributedString(message.text)
    }
}
