import NovaCore
import SwiftUI

struct ChatListView: View {
    @Bindable var viewModel: ChatViewModel
    @Binding var selection: SidebarDestination?
    @State private var chatToDelete: ChatRecord?

    var body: some View {
        List(selection: $selection) {
            Section {
                TextField("Search chats", text: $viewModel.searchQuery)
                    .textFieldStyle(.roundedBorder)
                    .onChange(of: viewModel.searchQuery) { _, _ in
                        viewModel.refreshChats()
                    }
            }

            Section("Chats") {
                if viewModel.chats.isEmpty {
                    Text("No chats yet")
                        .foregroundStyle(.secondary)
                        .font(.callout)
                } else {
                    ForEach(viewModel.chats, id: \.id) { chat in
                        Label(chat.title, systemImage: "bubble.left")
                            .lineLimit(1)
                            .tag(SidebarDestination.chat(chat.id))
                            .contextMenu {
                                Button("Delete Chat", role: .destructive) {
                                    chatToDelete = chat
                                }
                            }
                    }
                }
            }

            Section("Library") {
                Label("Models", systemImage: "cpu")
                    .tag(SidebarDestination.models)
                Label("Notes", systemImage: "note.text")
                    .tag(SidebarDestination.notes)
                Label("Memory", systemImage: "brain")
                    .tag(SidebarDestination.memory)
            }
        }
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    let id = viewModel.newChat()
                    selection = .chat(id)
                } label: {
                    Label("New Chat", systemImage: "square.and.pencil")
                }
                .keyboardShortcut("n", modifiers: .command)
                .help("New Chat (⌘N)")
            }
        }
        .confirmationDialog(
            "Delete this chat?",
            isPresented: Binding(
                get: { chatToDelete != nil },
                set: { if !$0 { chatToDelete = nil } }
            ),
            titleVisibility: .visible
        ) {
            Button("Delete", role: .destructive) {
                if let chat = chatToDelete {
                    let deletedActive = selection == .chat(chat.id)
                    viewModel.deleteChat(id: chat.id)
                    if deletedActive {
                        selection = .models
                    }
                }
                chatToDelete = nil
            }
            Button("Cancel", role: .cancel) {
                chatToDelete = nil
            }
        } message: {
            Text("This removes the chat and its messages permanently.")
        }
        .navigationSplitViewColumnWidth(min: 220, ideal: 260)
    }
}
