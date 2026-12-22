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
        }
        Settings {
            SettingsView()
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
                List(selection: $appModel.selection) {
                    Section("Chats") {
                        Text("No chats yet")
                            .foregroundStyle(.secondary)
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
                .navigationSplitViewColumnWidth(min: 200, ideal: 240)
            } detail: {
                switch appModel.selection {
                case .chat(let id):
                    ContentUnavailableView("Chat", systemImage: "bubble.left.and.bubble.right", description: Text(id))
                case .models, .none:
                    ModelsView(viewModel: appModel.modelsViewModel)
                case .notes:
                    ContentUnavailableView("Notes", systemImage: "note.text", description: Text("Saved notes will appear here."))
                case .memory:
                    ContentUnavailableView("Memory", systemImage: "brain", description: Text("Remembered facts will appear here."))
                }
            }
        }
    }
}
