import NovaCore
import SwiftUI

struct SettingsView: View {
    @Bindable var modelsViewModel: ModelsViewModel

    @AppStorage("hosted_enabled") private var hostedEnabled = false
    @AppStorage("hosted_provider") private var hostedProvider = "openai_compatible"
    @AppStorage("hosted_base_url") private var hostedBaseUrl = ""
    @AppStorage("hosted_model") private var hostedModel = ""

    @State private var braveToken: String = ""
    @State private var hostedKey: String = ""
    @State private var testStatus: String?
    @State private var isTesting = false
    @State private var savedBanner: String?

    private static let contextChoices: [Int32] = [1_024, 2_048, 4_096]

    var body: some View {
        Form {
            Section("Appearance") {
                LabeledContent("Theme") {
                    Text("Follows System")
                        .foregroundStyle(.secondary)
                }
            }

            Section("Web Search") {
                SecureField("Brave Search token", text: $braveToken)
                HStack {
                    Button("Save Token") {
                        Keychain.set(braveToken, for: Keychain.braveTokenKey)
                        savedBanner = "Saved Brave token in Keychain."
                    }
                    if !braveToken.isEmpty {
                        Button("Clear", role: .destructive) {
                            braveToken = ""
                            Keychain.delete(Keychain.braveTokenKey)
                            savedBanner = "Removed Brave token from Keychain."
                        }
                    }
                }
                Text("Stored securely in the macOS Keychain.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Section("Hosted Model (Optional, Typed Chat Only)") {
                Toggle("Use hosted model instead of on-device model", isOn: $hostedEnabled)

                Picker("Provider", selection: $hostedProvider) {
                    Text("OpenAI-compatible").tag("openai_compatible")
                    Text("Claude (Anthropic)").tag("claude")
                }
                .onChange(of: hostedProvider) { _, newValue in
                    if newValue == "claude" && hostedBaseUrl.isEmpty {
                        hostedBaseUrl = "https://api.anthropic.com"
                    }
                }

                TextField("Base URL", text: $hostedBaseUrl, prompt: Text("https://api.example.com/v1"))
                TextField("Model", text: $hostedModel, prompt: Text("e.g. gpt-4o-mini"))
                SecureField("API key", text: $hostedKey)

                HStack(spacing: 10) {
                    Button("Save Key") {
                        Keychain.set(hostedKey, for: Keychain.hostedApiKey)
                        savedBanner = "Saved hosted API key in Keychain."
                    }
                    if !hostedKey.isEmpty {
                        Button("Clear Key", role: .destructive) {
                            hostedKey = ""
                            Keychain.delete(Keychain.hostedApiKey)
                            savedBanner = "Removed hosted API key from Keychain."
                        }
                    }
                    Spacer()
                    Button(isTesting ? "Testing…" : "Test Connection") {
                        testConnection()
                    }
                    .disabled(isTesting || hostedBaseUrl.trimmingCharacters(in: .whitespaces).isEmpty || hostedModel.trimmingCharacters(in: .whitespaces).isEmpty)
                }

                if let testStatus {
                    Text(testStatus)
                        .font(.caption)
                        .foregroundStyle(testStatus.hasPrefix("Connected") ? .green : .red)
                }

                Text("Off by default. When enabled, typed chat uses the same ask-first rules from nova-policy. API key stays in the Keychain.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Section("On-Device Context Size") {
                ForEach(BuiltInModels.all) { model in
                    let options = Self.contextChoices.filter { $0 <= model.maxContextTokens }
                    Picker(
                        model.name,
                        selection: Binding(
                            get: { modelsViewModel.contextTokens(for: model) },
                            set: { modelsViewModel.setContextTokens($0, for: model) }
                        )
                    ) {
                        ForEach(options, id: \.self) { value in
                            Text("\(value) tokens").tag(value)
                        }
                    }
                }
            }

            if let savedBanner {
                Section {
                    Text(savedBanner)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
        }
        .formStyle(.grouped)
        .frame(minWidth: 500, minHeight: 460)
        .onAppear {
            braveToken = Keychain.get(Keychain.braveTokenKey) ?? ""
            hostedKey = Keychain.get(Keychain.hostedApiKey) ?? ""
        }
    }

    private func testConnection() {
        let baseUrl = hostedBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let model = hostedModel.trimmingCharacters(in: .whitespacesAndNewlines)
        let apiKeyTrimmed = hostedKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let cfg = FfiHostedConfig(
            baseUrl: baseUrl,
            model: model,
            apiKey: apiKeyTrimmed.isEmpty ? nil : apiKeyTrimmed
        )
        isTesting = true
        testStatus = nil
        Task.detached(priority: .userInitiated) {
            let result = hostedTestConnection(cfg: cfg)
            await MainActor.run {
                isTesting = false
                switch result {
                case .ok(let name):
                    testStatus = "Connected to \(name)."
                case .failed(let message):
                    testStatus = "Failed: \(message)"
                }
            }
        }
    }
}
