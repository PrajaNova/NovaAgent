import NovaCore
import SwiftUI

struct NotesView: View {
    let store: NotesStore?
    let refreshToken: Int

    @State private var notes: [NoteRecord] = []
    @State private var errorMessage: String?
    @State private var noteToDelete: NoteRecord?

    var body: some View {
        Group {
            if store == nil {
                ContentUnavailableView(
                    "Notes unavailable",
                    systemImage: "exclamationmark.triangle",
                    description: Text("The notes database could not be opened.")
                )
            } else if notes.isEmpty {
                ContentUnavailableView(
                    "No notes yet",
                    systemImage: "note.text",
                    description: Text("Ask NovaAgent to save a note and it will appear here.")
                )
            } else {
                List(notes, id: \.id) { note in
                    HStack(alignment: .top, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(note.text)
                                .textSelection(.enabled)
                            Text(Self.formatDate(note.createdAt))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button(role: .destructive) {
                            noteToDelete = note
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                        .help("Delete note")
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .navigationTitle("Notes")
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
            "Delete this note?",
            isPresented: Binding(
                get: { noteToDelete != nil },
                set: { if !$0 { noteToDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("Delete", role: .destructive) {
                if let note = noteToDelete {
                    delete(note)
                }
                noteToDelete = nil
            }
            Button("Cancel", role: .cancel) {
                noteToDelete = nil
            }
        } message: {
            if let note = noteToDelete {
                Text(note.text)
            }
        }
    }

    private func reload() {
        guard let store else {
            notes = []
            return
        }
        do {
            notes = try store.all()
            errorMessage = nil
        } catch {
            errorMessage = "Could not load notes: \(error)"
        }
    }

    private func delete(_ note: NoteRecord) {
        guard let store else { return }
        do {
            _ = try store.delete(id: note.id)
            reload()
        } catch {
            errorMessage = "Could not delete note: \(error)"
        }
    }

    private static func formatDate(_ epochMs: Int64) -> String {
        let date = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        return date.formatted(date: .abbreviated, time: .shortened)
    }
}
