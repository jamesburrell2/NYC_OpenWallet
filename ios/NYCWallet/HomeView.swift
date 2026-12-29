import NYCWalletKit
import SwiftUI

struct HomeView: View {
    private enum Sheet: Identifiable {
        case send(PaymentRequest?), receive, settings

        var id: Int {
            switch self {
            case .send: return 0
            case .receive: return 1
            case .settings: return 2
            }
        }
    }

    @EnvironmentObject private var model: WalletModel
    @State private var sheet: Sheet?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    balance
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                }
                Section("Activity") {
                    if let activity = model.snapshot?.activity, !activity.isEmpty {
                        ForEach(activity) { item in
                            NavigationLink { ActivityDetailView(txid: item.txid) } label: { ActivityRow(item: item) }
                        }
                    } else {
                        Text(model.connection == .online ? "Nothing yet. Tap Receive to get your first NYC."
                             : "Your payments will show here.")
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .refreshable { await model.refresh() }
            .navigationTitle("NYC Wallet")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                Button { sheet = .settings } label: { Label("Settings", systemImage: "gearshape") }
            }
            .sheet(item: $sheet) { sheet in
                Group {
                    switch sheet {
                    case .send(let request): SendView(request: request)
                    case .receive: ReceiveView()
                    case .settings: SettingsView()
                    }
                }
                .modifier(CoveredWhenInactive())
            }
            .onAppear(perform: openRequest)
            .onChange(of: model.incomingRequest) { _ in openRequest() }
        }
    }

    private var balance: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Balance").font(.subheadline).opacity(0.8)
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text(model.snapshot?.total.display ?? "0").font(.system(size: 38, weight: .bold, design: .rounded))
                    .minimumScaleFactor(0.4).lineLimit(1)
                Text("NYC").font(.headline).opacity(0.8)
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("balance")
            if let pending = model.snapshot?.pending, pending > .zero {
                Text("\(pending.display) NYC is on its way").font(.footnote).opacity(0.85)
            }
            if let maturing = model.snapshot?.maturing, maturing > .zero {
                Text("\(maturing.display) NYC of mining rewards can't be spent yet").font(.footnote).opacity(0.85)
            }
            HStack(spacing: 12) {
                action("Send", "arrow.up") { sheet = .send(nil) }
                action("Receive", "arrow.down") { sheet = .receive }
            }
            .padding(.top, 12)
            ConnectionLabel(connection: model.connection).padding(.top, 4)
        }
        .foregroundStyle(.white)
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(LinearGradient(colors: [.navy, .brand], startPoint: .topLeading, endPoint: .bottomTrailing),
                    in: RoundedRectangle(cornerRadius: 20))
    }

    private func action(_ title: String, _ icon: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Label(title, systemImage: icon).font(.headline)
                .frame(maxWidth: .infinity, minHeight: 48)
                .foregroundStyle(Color.navy)
                .background(.white, in: RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(title.lowercased())
    }

    private func openRequest() {
        guard let request = model.incomingRequest else { return }
        model.incomingRequest = nil
        sheet = .send(request)
    }
}

private struct ConnectionLabel: View {
    let connection: WalletModel.Connection

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 6) {
            Circle().fill(color).frame(width: 8, height: 8).accessibilityHidden(true)
            Text(text).font(.footnote).opacity(0.85).accessibilityIdentifier("connection")
        }
    }

    private var color: Color {
        switch connection {
        case .online: return .green
        case .offline: return .orange
        default: return .yellow
        }
    }

    private var text: String {
        switch connection {
        case .connecting: return "Connecting…"
        case .syncing: return "Checking for payments…"
        case .online: return "Up to date"
        case .offline(let reason): return "Offline. \(reason)"
        }
    }
}

private struct ActivityRow: View {
    let item: Activity

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(item.kind.title)
                Text(item.confirmations == 0 ? "Waiting for a block"
                     : item.date?.formatted(date: .abbreviated, time: .shortened) ?? "Confirmed")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            Spacer()
            Text(item.signedAmount).fontWeight(.medium).monospacedDigit()
                .foregroundStyle(item.change > .zero ? Color.green : Color.primary)
        }
    }
}

struct ActivityDetailView: View {
    @EnvironmentObject private var model: WalletModel
    let txid: String

    var body: some View {
        // Looked up each time, so that confirmations count up while it's open.
        if let item = model.snapshot?.activity.first(where: { $0.txid == txid }) {
            Form {
                LabeledContent("Amount", value: item.signedAmount + " NYC")
                LabeledContent("Status", value: item.confirmations == 0 ? "Waiting for a block"
                               : item.confirmations == 1 ? "1 confirmation" : "\(item.confirmations) confirmations")
                if let date = item.date {
                    LabeledContent("Date", value: date.formatted(date: .long, time: .shortened))
                }
                if !item.recipients.isEmpty {
                    Section("To") {
                        ForEach(item.recipients, id: \.self) { Text($0).font(.callout.monospaced()).textSelection(.enabled) }
                    }
                }
                Section("Transaction ID") {
                    Text(txid).font(.callout.monospaced()).textSelection(.enabled)
                    Link("See it on the explorer", destination: URL(string: "https://explorer.paywith.nyc/tx/\(txid)")!)
                }
            }
            .navigationTitle(item.kind.title)
            .navigationBarTitleDisplayMode(.inline)
        } else {
            Text("The network no longer lists this payment.").foregroundStyle(.secondary)
        }
    }
}

extension Activity {
    var signedAmount: String { (change > .zero ? "+" : "") + change.display }
}

extension Activity.Kind {
    var title: String {
        switch self {
        case .received: return "Received"
        case .sent: return "Sent"
        case .movedToSelf: return "Moved within your wallet"
        case .mined: return "Mining reward"
        }
    }
}
