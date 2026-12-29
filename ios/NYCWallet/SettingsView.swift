import NYCWalletKit
import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var model: WalletModel
    @Environment(\.dismiss) private var dismiss
    @State private var secret: WalletSecret?
    @State private var error: String?
    @State private var isErasing = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Toggle("Ask for Face ID or passcode to open", isOn: $model.requireUnlock)
                    Button("Show recovery phrase", action: showPhrase)
                    if let error { Text(error).foregroundStyle(.red) }
                } header: {
                    Text("Security")
                } footer: {
                    Text("Sending and showing the phrase always ask for Face ID, Touch ID or your passcode.")
                }
                Section("Network") {
                    NavigationLink { ServerView(server: model.server) } label: {
                        LabeledContent("Server", value: model.server.host)
                    }
                    if let height = model.snapshot?.tipHeight, height > 0 {
                        LabeledContent("Latest block", value: height.formatted())
                    }
                }
                Section("About") {
                    LabeledContent("Version", value: Bundle.main.object(
                        forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")
                    Link("paywith.nyc", destination: URL(string: "https://paywith.nyc")!)
                    Link("Source code", destination: URL(string: "https://github.com/jamesburrell2/NYC_OpenWallet")!)
                }
                Section {
                    Button("Remove wallet from this iPhone", role: .destructive) { isErasing = true }
                } footer: {
                    Text("You can only get it back with your recovery phrase.")
                }
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
            .navigationDestination(isPresented: Binding(get: { secret != nil }, set: { if !$0 { secret = nil } })) {
                if let secret { ShowPhraseView(secret: secret) }
            }
            .alert("Remove this wallet?", isPresented: $isErasing) {
                Button("Cancel", role: .cancel) {}
                Button("Remove", role: .destructive, action: erase)
            } message: {
                Text("Without your recovery phrase, the coins in it are gone for good.")
            }
        }
    }

    private func showPhrase() {
        error = nil
        Task {
            do { secret = try await SecretStore.load(reason: "Show your recovery phrase") }
            catch SecretStoreError.cancelled {}
            catch { self.error = error.localizedDescription }
        }
    }

    private func erase() {
        error = nil
        Task {
            // Reading the phrase first makes sure that the owner is the one removing it.
            do { _ = try await SecretStore.load(reason: "Remove this wallet") }
            catch SecretStoreError.cancelled { return }
            catch SecretStoreError.keychain(errSecItemNotFound) {} // Nothing left to protect.
            catch { return self.error = error.localizedDescription }
            dismiss()
            model.erase()
        }
    }
}

private struct ShowPhraseView: View {
    let secret: WalletSecret

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("Anyone who sees these words can take your coins.")
                PhraseGrid(words: secret.phrase.split(separator: " ").map(String.init))
                if !secret.passphrase.isEmpty {
                    Text("This wallet also needs the password you restored it with.").foregroundStyle(.secondary)
                }
            }
            .padding()
        }
        .navigationTitle("Recovery phrase")
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct ServerView: View {
    @EnvironmentObject private var model: WalletModel
    @Environment(\.dismiss) private var dismiss
    @State private var host: String
    @State private var port: String

    init(server: ServerAddress) {
        _host = State(initialValue: server.host)
        _port = State(initialValue: String(server.port))
    }

    var body: some View {
        Form {
            Section {
                TextField("Host", text: $host).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .keyboardType(.URL)
                TextField("Port", text: $port).keyboardType(.numberPad)
            } footer: {
                Text("An Electrum server for NewYorkCoin. It must use TLS with a valid certificate. The server can see "
                     + "your addresses, but it can't spend your coins.")
            }
            Button("Save") {
                guard let server = entered else { return }
                model.use(server)
                dismiss()
            }
            .disabled(entered == nil)
            Button("Use the standard server") {
                model.use(.standard)
                dismiss()
            }
        }
        .navigationTitle("Server")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var entered: ServerAddress? {
        let host = host.trimmingCharacters(in: .whitespaces)
        guard !host.isEmpty, let port = Int(port), (1...65535).contains(port) else { return nil }
        return ServerAddress(host: host, port: port)
    }
}
