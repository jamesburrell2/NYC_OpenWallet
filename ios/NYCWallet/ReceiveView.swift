import CoreImage.CIFilterBuiltins
import NYCWalletKit
import SwiftUI

struct ReceiveView: View {
    @EnvironmentObject private var model: WalletModel
    @Environment(\.dismiss) private var dismiss
    @State private var amount = ""
    @State private var copied = false

    var body: some View {
        NavigationStack {
            ScrollView {
                if let address = model.snapshot?.receiveAddress {
                    let request = PaymentRequest(address: address, amount: Amount(typed: amount))
                    VStack(spacing: 20) {
                        QRCode(text: request.uri)
                            .frame(width: 240, height: 240)
                            .padding(16)
                            .background(.white, in: RoundedRectangle(cornerRadius: 16))
                            .accessibilityLabel("QR code for your address")
                        Text(address.string).font(.callout.monospaced()).multilineTextAlignment(.center)
                            .textSelection(.enabled).accessibilityIdentifier("receive-address")
                        HStack {
                            Button {
                                UIPasteboard.general.string = address.string
                                copied = true
                            } label: {
                                Label(copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc")
                                    .frame(maxWidth: .infinity, minHeight: 34)
                            }
                            ShareLink(item: request.uri) {
                                Label("Share", systemImage: "square.and.arrow.up").frame(maxWidth: .infinity, minHeight: 34)
                            }
                        }
                        .buttonStyle(.bordered)
                        TextField("Ask for an amount (optional)", text: $amount)
                            .keyboardType(.decimalPad).textFieldStyle(.roundedBorder)
                        Text("Send only NewYorkCoin to this address. You get a new address after each payment; "
                             + "the old ones keep working.")
                            .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
                    }
                    .padding()
                    .onChange(of: address) { _ in copied = false }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle("Receive")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
        }
    }
}

struct QRCode: View {
    let text: String

    var body: some View {
        if let image = Self.image(for: text) {
            Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
        }
    }

    private static func image(for text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage,
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}
