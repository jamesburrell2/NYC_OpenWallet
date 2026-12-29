import NYCWalletKit
import SwiftUI

@main
struct NYCWalletApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = WalletModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .onAppear { model.connect() }
                .onOpenURL { url in
                    if let request = try? PaymentRequest(url.absoluteString) { model.incomingRequest = request }
                }
        }
        .onChange(of: phase) { phase in
            switch phase {
            case .active: model.connect()
            case .background:
                model.lock()
                model.disconnect()
            default: break
            }
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate {
    /// Third-party keyboards could record a recovery phrase, so this app doesn't allow them.
    func application(_ application: UIApplication,
                     shouldAllowExtensionPointIdentifier identifier: UIApplication.ExtensionPointIdentifier) -> Bool {
        identifier != .keyboard
    }
}

struct RootView: View {
    @EnvironmentObject private var model: WalletModel
    @Environment(\.scenePhase) private var phase

    var body: some View {
        ZStack {
            if let error = model.startupError {
                VStack(spacing: 12) {
                    Text("Your wallet couldn't be opened").font(.headline)
                    Text(error).multilineTextAlignment(.center)
                    Text("Your coins are not affected. Unlock your iPhone, close the app and open it again.")
                        .multilineTextAlignment(.center).foregroundStyle(.secondary)
                }.padding()
            } else if !model.hasWallet {
                WelcomeView()
            } else if model.isLocked {
                LockView()
            } else {
                HomeView()
            }
        }
        // Keeps balances out of the app switcher's picture. Screens with a phrase cover themselves.
        .overlay { if phase != .active { Cover() } }
    }
}

struct Cover: View {
    var body: some View {
        ZStack {
            Color(.systemBackground).ignoresSafeArea()
            Image("Logo").resizable().scaledToFit().frame(width: 120)
        }
    }
}

/// Hides a sheet's contents while the app isn't in front. Sheets sit above the root view's cover.
struct CoveredWhenInactive: ViewModifier {
    @Environment(\.scenePhase) private var phase
    func body(content: Content) -> some View { content.overlay { if phase != .active { Cover() } } }
}

private struct LockView: View {
    @EnvironmentObject private var model: WalletModel

    var body: some View {
        VStack(spacing: 24) {
            Image("Logo").resizable().scaledToFit().frame(width: 120).accessibilityHidden(true)
            Button("Unlock") { Task { await model.unlock() } }.buttonStyle(PrimaryButton())
        }
        .padding(32)
        .task { await model.unlock() }
    }
}

struct PrimaryButton: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.headline)
            .frame(maxWidth: .infinity, minHeight: 50)
            .foregroundStyle(.white)
            .background(Color.brand.opacity(isEnabled ? (configuration.isPressed ? 0.8 : 1) : 0.4),
                        in: RoundedRectangle(cornerRadius: 14))
    }
}

/// An address or a transaction ID. iOS adds a hyphen where it breaks a long word, which would look like
/// part of the address, so this gives it invisible places to break instead.
struct CodeText: View {
    let code: String

    init(_ code: String) { self.code = code }

    var body: some View {
        Text(code.map(String.init).joined(separator: "\u{200B}"))
            .font(.callout.monospaced())
            .accessibilityLabel(code)
            .contextMenu {
                Button { UIPasteboard.general.string = code } label: { Label("Copy", systemImage: "doc.on.doc") }
            }
    }
}

extension Color {
    static let navy = Color(red: 4 / 255, green: 30 / 255, blue: 66 / 255)
    static let brand = Color(red: 10 / 255, green: 84 / 255, blue: 152 / 255)
}
