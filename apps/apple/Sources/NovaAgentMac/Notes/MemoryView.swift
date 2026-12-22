import NovaCore
import SwiftUI

struct MemoryView: View {
    let store: MemoryStore?
    let refreshToken: Int

    @State private var memories: [MemoryRecord] = []
    @State private var errorMessage: String?
    @State private var memoryToDelete: MemoryRecord?

    var body: some View {
        Group {
            if store == nil {
                ContentUnavailableView(
                    "Memory unavailable",
                    systemImage: "exclamationmark.triangle",
                    description: Text("The memory database could not be opened.")
                )
            } else if memories.isEmpty {
                ContentUnavailableView(
                    "Nothing remembered yet",
                    systemImage: "brain",
                    description: Text("Facts saved in NovaAgent's memory will appear here.")
                )
            } else {
                List(memories, id: \.key) { record in
                    HStack(alignment: .top, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(record.text)
                                .textSelection(.enabled)
                            HStack(spacing: 8) {
                                Text(record.key)
                                    .font(.caption.monospaced())
                                    .foregroundStyle(.secondary)
                                Text(Self.formatDate(record.updatedAt))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        Spacer()
                        Button(role: .destructive) {
                            memoryToDelete = record
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                        .help("Delete memory")
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .navigationTitle("Memory")
        .overlay(alignment: .bottom) {
            if let errorMessage {
                Text(errorMessage)
                    .font(.caption)
                    .foregroundStyle(.red)
                    .padding(8)
            }
        }
        .onAppear(perform: reload)
        .onChange(of: refreshToken) { _, _ in reload() }
        .confirmationDialog(
            "Forget this memory?",
            isPresented: Binding(
                get: { memoryToDelete != nil },
                set: { if !$0 { memoryToDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("Delete", role: .destructive) {
                if let record = memoryToDelete {
                    delete(record)
                }
                memoryToDelete = nil
            }
            Button("Cancel", role: .cancel) {
                memoryToDelete = nil
            }
        } message: {
            if let record = memoryToDelete {
                Text(record.text)
            }
        }
    }

    private func reload() {
        guard let store else {
            memories = []
            return
        }
        do {
            memories = try store.all()
            errorMessage = nil
        } catch {
            errorMessage = "Could not load memories: \(error)"
        }
    }

    private func delete(_ record: MemoryRecord) {
        guard let store else { return }
        do {
            _ = try store.delete(key: record.key)
            reload()
        } catch {
            errorMessage = "Could not delete memory: \(error)"
        }
    }

    private static func formatDate(_ epochMs: Int64) -> String {
        let date = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        return date.formatted(date: .abbreviated, time: .shortened)
    }
}
