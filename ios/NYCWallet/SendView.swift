import NYCWalletKit
import SwiftUI

struct SendView: View {
    @EnvironmentObject private var model: WalletModel
    @Environment(\.dismiss) private var dismiss
    @State private var recipient: String
    @State private var amount: String
    @State private var payment: Payment?
    @State private var isScanning = false
    @State private var error: String?
    @FocusState private var isTyping: Bool

    init(request: PaymentRequest?) {
        _recipient = State(initialValue: request?.address.string ?? "")
        _amount = State(initialValue: request?.amount?.editable ?? "")
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("To") {
                    // One line: a second one would start with a hyphen that isn't in the address.
                    TextField("NYC address", text: $recipient)
                        .font(.footnote.monospaced())
                        .focused($isTyping)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.asciiCapable)
                        .accessibilityIdentifier("recipient")
                    HStack {
                        // iOS's own paste button, which doesn't ask for permission each time.
                        PasteButton(payloadType: String.self) { texts in
                            Task { @MainActor in if let text = texts.first { fill(from: text) } }
                        }
                        Spacer()
                        Button { isScanning = true } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                            .buttonStyle(.bordered)
                    }
                }
                Section {
                    HStack {
                        TextField("0", text: $amount).keyboardType(.decimalPad).font(.title2)
                            .focused($isTyping)
                            .accessibilityIdentifier("amount")
                        Text("NYC").foregroundStyle(.secondary)
                        Button("Max") { amount = Payment.largest(from: model.snapshot?.coins ?? []).editable }
                            .buttonStyle(.bordered)
                    }
                } header: {
                    Text("Amount")
                } footer: {
                    Text("You can send up to \((model.snapshot?.available ?? .zero).display) NYC. There is no fee.")
                }
                if let error { Text(error).foregroundStyle(.red).accessibilityIdentifier("send-error") }
                Button("Review", action: review)
                    .disabled(recipient.isEmpty || amount.isEmpty)
            }
            .navigationTitle("Send")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
            .navigationDestination(isPresented: Binding(get: { payment != nil }, set: { if !$0 { payment = nil } })) {
                if let payment { ReviewView(payment: payment, close: { dismiss() }) }
            }
            .sheet(isPresented: $isScanning) {
                ScannerView { text in
                    isScanning = false
                    fill(from: text)
                }
            }
            .onChange(of: recipient) { _ in error = nil }
            .onChange(of: amount) { _ in error = nil }
        }
    }

    private func fill(from text: String) {
        do {
            let request = try PaymentRequest(text)
            recipient = request.address.string
            if let requested = request.amount { amount = requested.editable }
        } catch {
            recipient = text.trimmingCharacters(in: .whitespacesAndNewlines)
            // After the change above has cleared the old message.
            Task { self.error = Self.explain(error) }
        }
    }

    private func review() {
        isTyping = false // So that the keyboard doesn't cover a message.
        guard let snapshot = model.snapshot else { return }
        do {
            let address = try PaymentRequest(recipient).address
            guard let value = Amount(typed: amount) else {
                error = "Check the amount. Use digits, with at most 8 after the decimal point."
                return
            }
            payment = try Payment(to: address, amount: value, from: snapshot.coins, changeTo: snapshot.changeAddress)
        } catch {
            self.error = Self.explain(error)
        }
    }

    static func explain(_ error: Error) -> String {
        switch error {
        case AddressError.segwitNotActive:
            return "Addresses that start with nyc1 aren't safe yet: until the network turns SegWit on, anyone "
                + "could take the coins. Ask for an address that starts with R."
        case AddressError.otherCoin: return "That address belongs to a different coin."
        case AddressError.notAnAddress: return "That isn't a NewYorkCoin address. Check it and try again."
        case PaymentError.zeroAmount: return "Enter an amount above zero."
        case PaymentError.insufficientFunds(let available):
            return "You can send up to \(available.display) NYC right now."
        case PaymentError.tooManyCoins(let largest):
            return "Your balance is made of many small payments. You can send up to \(largest.display) NYC at once, "
                + "then send the rest."
        default: return error.localizedDescription
        }
    }
}

private struct ReviewView: View {
    let payment: Payment
    let close: () -> Void
    @EnvironmentObject private var model: WalletModel
    @State private var isSending = false
    @State private var sentID: String?
    @State private var error: String?

    var body: some View {
        Group {
            if sentID != nil {
                VStack(spacing: 16) {
                    Image(systemName: "checkmark.circle.fill").font(.system(size: 64)).foregroundStyle(.green)
                        .accessibilityHidden(true)
                    Text("Sent").font(.title.bold())
                    Text("\(payment.amount.display) NYC is on its way. A block usually confirms it within a minute.")
                        .multilineTextAlignment(.center).foregroundStyle(.secondary)
                    Button("Done", action: close).buttonStyle(PrimaryButton())
                }
                .padding(24)
            } else {
                Form {
                    LabeledContent("Amount", value: payment.amount.display + " NYC")
                    LabeledContent("Fee", value: "None")
                    Section("To") { CodeText(payment.recipient.string) }
                    Section {
                        Button(action: send) {
                            HStack { if isSending { ProgressView() }; Text(isSending ? "Sending…" : "Send") }
                        }
                        .buttonStyle(PrimaryButton())
                        .disabled(isSending)
                        .listRowInsets(EdgeInsets())
                    } footer: {
                        Text("Check the address. A payment can't be taken back.")
                    }
                    if let error { Text(error).foregroundStyle(.red) }
                }
            }
        }
        .navigationTitle(sentID == nil ? "Review" : "")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(isSending || sentID != nil)
        .interactiveDismissDisabled(isSending)
    }

    private func send() {
        isSending = true
        error = nil
        Task {
            defer { isSending = false }
            do { sentID = try await model.send(payment) }
            catch SecretStoreError.cancelled {}
            catch { self.error = error.localizedDescription }
        }
    }
}
