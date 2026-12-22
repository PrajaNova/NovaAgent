import SwiftUI

struct SettingsView: View {
    var body: some View {
        Form {
            Text("NovaAgent settings will appear here.")
                .foregroundStyle(.secondary)
        }
        .formStyle(.grouped)
        .frame(minWidth: 460, minHeight: 320)
    }
}
