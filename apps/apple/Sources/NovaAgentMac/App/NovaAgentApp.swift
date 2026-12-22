import AppKit
import SwiftUI

@main
struct NovaAgentApp: App {
    @State private var appModel = AppModel()

    var body: some Scene {
        WindowGroup("NovaAgent") {
            RootView(appModel: appModel)
                .frame(minWidth: 800, minHeight: 560)
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
                    appModel.modelSlot.onForeground()
                }
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.didHideNotification)) { _ in
                    appModel.modelSlot.onBackground()
                }
                .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in
                    appModel.modelSlot.onBackground()
                }
                .onDisappear {
                    appModel.chatViewModel.cancelTurn()
                }
        }
        Settings {
            SettingsView(modelsViewModel: appModel.modelsViewModel)
        }
    }
}

private struct RootView: View {
    @Bindable var appModel: AppModel

    var body: some View {
        VStack(spacing: 0) {
            if !appModel.storeErrors.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(appModel.storeErrors, id: \.self) { message in
                        Label(message, systemImage: "exclamationmark.triangle.fill")
                            .font(.callout)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(.red.opacity(0.12))
            }

            NavigationSplitView {
                ChatListView(
                    viewModel: appModel.chatViewModel,
                    selection: $appModel.selection
                )
            } detail: {
                switch appModel.selection {
                case .chat(let id):
                    ChatView(viewModel: appModel.chatViewModel)
                        .onAppear {
                            appModel.chatViewModel.openChat(id: id)
                        }
                        .onChange(of: id) { _, newId in
                            appModel.chatViewModel.openChat(id: newId)
                        }
                case .models, .none:
                    ModelsView(viewModel: appModel.modelsViewModel)
                case .notes:
                    NotesView(store: appModel.notesStore, refreshToken: appModel.notesVersion)
                case .memory:
                    MemoryView(store: appModel.memoryStore, refreshToken: appModel.memoryVersion)
                }
            }
        }
    }
}
