import NovaCore
import SwiftUI

struct ModelsView: View {
    @Bindable var viewModel: ModelsViewModel

    var body: some View {
        List {
            Section {
                HStack {
                    Text("Model state")
                    Spacer()
                    statusBadge
                }
            }

            if let notice = viewModel.notice {
                Section {
                    Label(notice, systemImage: "exclamationmark.triangle")
                        .foregroundStyle(.orange)
                }
            }

            Section("Built-in Models") {
                ForEach(BuiltInModels.all) { model in
                    modelRow(model)
                }
            }
        }
        .navigationTitle("Models")
        .onAppear {
            viewModel.refreshStates()
        }
    }

    @ViewBuilder
    private var statusBadge: some View {
        switch viewModel.slotState {
        case .unloaded:
            Text("Not loaded").foregroundStyle(.secondary)
        case .loading:
            HStack(spacing: 6) {
                ProgressView().controlSize(.small)
                Text("Loading…").foregroundStyle(.secondary)
            }
        case .ready(let backend):
            Label("Ready on \(backend)", systemImage: "checkmark.circle.fill")
                .foregroundStyle(.green)
        case .failed(let err):
            Label(ModelsViewModel.describe(err), systemImage: "xmark.circle.fill")
                .foregroundStyle(.red)
                .lineLimit(1)
        }
    }

    @ViewBuilder
    private func modelRow(_ model: LlmModel) -> some View {
        let state = viewModel.states[model.id] ?? .notDownloaded
        let isActive = model.id == viewModel.activeModelId

        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .firstTextBaseline) {
                Text(model.name)
                    .font(.headline)
                if isActive {
                    Text("Active")
                        .font(.caption)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(.tint.opacity(0.15), in: Capsule())
                }
                Spacer()
                Text(model.formattedSize())
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }

            Text(model.summary)
                .font(.subheadline)
                .foregroundStyle(.secondary)

            if viewModel.isLikelyTooBig(model) {
                Label("May be large for this Mac's memory", systemImage: "exclamationmark.triangle")
                    .font(.caption)
                    .foregroundStyle(.orange)
            }

            switch state {
            case .notDownloaded:
                HStack {
                    Button("Download") {
                        viewModel.download(model)
                    }
                    .buttonStyle(.borderedProminent)
                    if !isActive {
                        Spacer()
                    }
                }
            case .downloading(let bytes, let total):
                let fraction = total > 0 ? min(1.0, Double(bytes) / Double(total)) : 0
                VStack(alignment: .leading, spacing: 4) {
                    ProgressView(value: fraction)
                    HStack {
                        Text("\(Int(fraction * 100))% (\(Self.formatProgress(bytes)) / \(Self.formatProgress(total)))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .monospacedDigit()
                        Spacer()
                        Button("Cancel") {
                            viewModel.cancelDownload(model)
                        }
                        .controlSize(.small)
                    }
                }
            case .ready:
                HStack {
                    if !isActive {
                        Button("Use this model") {
                            viewModel.useModel(model)
                        }
                        .buttonStyle(.borderedProminent)
                    } else {
                        Text("Selected")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("Delete", role: .destructive) {
                        viewModel.delete(model)
                    }
                    .controlSize(.small)
                }
            case .failed(let message, let retryable):
                VStack(alignment: .leading, spacing: 6) {
                    Label(message, systemImage: "exclamationmark.circle")
                        .font(.caption)
                        .foregroundStyle(.red)
                    if retryable {
                        Button("Retry") {
                            viewModel.download(model)
                        }
                        .controlSize(.small)
                    }
                }
            }
        }
        .padding(.vertical, 6)
    }

    private static func formatProgress(_ bytes: UInt64) -> String {
        if bytes >= 1_000_000_000 {
            return String(format: "%.2f GB", Double(bytes) / 1_000_000_000.0)
        }
        return "\(bytes / 1_000_000) MB"
    }
}
