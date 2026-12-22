import SwiftUI

struct ToolCardView: View {
    let request: PendingConfirm
    let onAnswer: (ConfirmAnswer) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Image(systemName: "hand.raised.fill")
                    .foregroundStyle(.orange)
                Text(request.description)
                    .font(.headline)
            }

            if !request.args.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(request.args, id: \.key) { pair in
                        HStack(alignment: .top, spacing: 6) {
                            Text("\(pair.key):")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .frame(minWidth: 64, alignment: .leading)
                            Text(pair.value)
                                .font(.caption)
                                .textSelection(.enabled)
                        }
                    }
                }
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
            }

            HStack(spacing: 10) {
                // TODO(always-allow): needs nova-policy
                Button {
                    onAnswer(.allow)
                } label: {
                    Label("Allow once", systemImage: "checkmark")
                }
                .buttonStyle(.borderedProminent)

                Button(role: .cancel) {
                    onAnswer(.decline)
                } label: {
                    Label("No", systemImage: "xmark")
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.background, in: RoundedRectangle(cornerRadius: 12))
        .overlay(
            RoundedRectangle(cornerRadius: 12)
                .stroke(.orange.opacity(0.45), lineWidth: 1)
        )
    }
}
