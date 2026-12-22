import SwiftUI

struct ChatView: View {
    @Bindable var viewModel: ChatViewModel

    var body: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        if viewModel.messages.isEmpty {
                            ContentUnavailableView(
                                "Start a conversation",
                                systemImage: "bubble.left.and.bubble.right",
                                description: Text("Ask NovaAgent anything or run a local Mac action.")
                            )
                            .frame(maxWidth: .infinity)
                            .padding(.top, 80)
                        } else {
                            ForEach(viewModel.messages) { msg in
                                MessageBubble(message: msg)
                                    .id(msg.id)
                            }
                        }

                        if let confirm = viewModel.pendingConfirm {
                            ToolCardView(request: confirm) { answer in
                                viewModel.answerConfirm(answer)
                            }
                            .id(confirm.id)
                        }

                        if let status = viewModel.statusText, !status.isEmpty {
                            HStack(spacing: 6) {
                                ProgressView().controlSize(.small)
                                Text(status)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            .id("status-line")
                        }

                        if let error = viewModel.errorState {
                            HStack(spacing: 8) {
                                Label(error.message, systemImage: "exclamationmark.triangle.fill")
                                    .font(.callout)
                                    .foregroundStyle(.red)
                                Spacer()
                                if error.retryable && !error.retryInput.isEmpty {
                                    Button("Retry") {
                                        viewModel.retry()
                                    }
                                    .controlSize(.small)
                                }
                            }
                            .padding(10)
                            .background(.red.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                            .id("error-banner")
                        }
                    }
                    .padding(16)
                }
                .onChange(of: viewModel.messages.last?.text) { _, _ in
                    if let lastId = viewModel.messages.last?.id {
                        proxy.scrollTo(lastId, anchor: .bottom)
                    }
                }
                .onChange(of: viewModel.pendingConfirm?.id) { _, id in
                    if let id {
                        proxy.scrollTo(id, anchor: .bottom)
                    }
                }
            }

            Divider()

            Composer(
                text: $viewModel.composerText,
                isRunning: viewModel.isRunning,
                onSend: { viewModel.send() },
                onStop: { viewModel.cancelTurn() }
            )
        }
        .navigationTitle("NovaAgent")
    }
}
