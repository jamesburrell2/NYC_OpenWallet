import NYCWalletKit
import SwiftUI

struct WelcomeView: View {
    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                Spacer()
                Image("Logo").resizable().scaledToFit().frame(width: 150).accessibilityHidden(true)
                Text("NewYorkCoin Wallet").font(.largeTitle.bold()).multilineTextAlignment(.center)
                Text("Send and receive NYC with no fees. Only you hold the keys.")
                    .multilineTextAlignment(.center).foregroundStyle(.secondary)
                Spacer()
                NavigationLink("Create a new wallet") { CreateWalletView() }.buttonStyle(PrimaryButton())
                NavigationLink("I have a recovery phrase") { RestoreWalletView() }
                    .frame(minHeight: 44)
            }
            .padding(24)
        }
    }
}

struct CreateWalletView: View {
    @State private var mnemonic = Mnemonic.generate()

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text("Write these 24 words on paper, in order. Anyone who has them can take your coins, "
                     + "and nobody can recover the wallet without them.")
                PhraseGrid(words: mnemonic.words)
                Text("Don't take a screenshot or keep them in an email or a note.").foregroundStyle(.secondary)
                NavigationLink("I wrote them down") { ConfirmPhraseView(mnemonic: mnemonic) }
                    .buttonStyle(PrimaryButton())
            }
            .padding()
        }
        .navigationTitle("Recovery phrase")
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct PhraseGrid: View {
    let words: [String]

    var body: some View {
        // Reads down the columns, the way people write a list.
        let rows = (words.count + 1) / 2
        HStack(alignment: .top, spacing: 12) {
            ForEach(0..<2, id: \.self) { column in
                VStack(alignment: .leading, spacing: 10) {
                    ForEach(Array(words.enumerated())[(column * rows)..<min((column + 1) * rows, words.count)],
                            id: \.offset) { index, word in
                        HStack(spacing: 8) {
                            Text("\(index + 1)").foregroundStyle(.secondary).frame(width: 26, alignment: .trailing)
                            Text(word).fontWeight(.medium).accessibilityIdentifier("word-\(index + 1)")
                        }
                        .font(.body.monospacedDigit())
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding()
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 14))
    }
}

/// Asks for three of the words before the wallet is made.
private struct ConfirmPhraseView: View {
    let mnemonic: Mnemonic
    @EnvironmentObject private var model: WalletModel
    @State private var questions: [Question]
    @State private var current = 0
    @State private var wasWrong = false
    @State private var error: String?

    private struct Question { let index: Int; let choices: [String] }

    init(mnemonic: Mnemonic) {
        self.mnemonic = mnemonic
        _questions = State(initialValue: (0..<mnemonic.words.count).shuffled().prefix(3).sorted().map { index in
            let answer = mnemonic.words[index]
            let others = Set(mnemonic.words).subtracting([answer]).shuffled().prefix(5)
            return Question(index: index, choices: (others + [answer]).shuffled())
        })
    }

    var body: some View {
        VStack(spacing: 20) {
            Text("Which one is word \(questions[current].index + 1)?")
                .font(.title2.bold()).accessibilityIdentifier("question")
            Text("Question \(current + 1) of \(questions.count)").foregroundStyle(.secondary)
            LazyVGrid(columns: [GridItem(), GridItem()], spacing: 12) {
                ForEach(questions[current].choices, id: \.self) { word in
                    Button { answer(word) } label: { Text(word).frame(maxWidth: .infinity, minHeight: 36) }
                        .buttonStyle(.bordered).accessibilityIdentifier("choice-\(word)")
                }
            }
            if wasWrong { Text("That's a different word. Check your paper and try again.").foregroundStyle(.red) }
            if let error { Text(error).foregroundStyle(.red) }
            Spacer()
        }
        .padding()
        .navigationTitle("Check your paper")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func answer(_ word: String) {
        error = nil
        wasWrong = word != mnemonic.words[questions[current].index]
        guard !wasWrong else { return }
        if current + 1 < questions.count {
            current += 1
        } else {
            do { try model.save(WalletSecret(phrase: mnemonic.phrase, passphrase: "")) }
            catch { self.error = error.localizedDescription }
        }
    }
}

struct RestoreWalletView: View {
    @EnvironmentObject private var model: WalletModel
    @State private var phrase = ""
    @State private var passphrase = ""
    @State private var usesPassphrase = false
    @State private var error: String?
    @FocusState private var isFocused: Bool

    var body: some View {
        Form {
            Section {
                TextField("Your words, with spaces between them", text: $phrase, axis: .vertical)
                    .lineLimit(4...8)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.asciiCapable)
                    .focused($isFocused)
                    .accessibilityIdentifier("phrase")
            } footer: {
                Text("12 to 24 words. A phrase from OpenWallet for Android opens the same NYC balance here.")
            }
            Section {
                Toggle("My wallet also has a password", isOn: $usesPassphrase.animation())
                if usesPassphrase {
                    SecureField("Password", text: $passphrase)
                }
            } footer: {
                if usesPassphrase {
                    Text("The password you chose with the phrase (its BIP39 passphrase). "
                         + "A wrong one opens a different, empty wallet.")
                }
            }
            if let error { Text(error).foregroundStyle(.red).accessibilityIdentifier("restore-error") }
            Button("Restore wallet", action: restore).disabled(phrase.isEmpty)
        }
        .navigationTitle("Restore")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { isFocused = true }
    }

    private func restore() {
        do {
            let mnemonic = try Mnemonic(phrase: phrase)
            try model.save(WalletSecret(phrase: mnemonic.phrase, passphrase: usesPassphrase ? passphrase : ""))
        } catch MnemonicError.wordCount(let count) {
            error = "That's \(count) \(count == 1 ? "word" : "words"). A phrase has 12, 15, 18, 21 or 24."
        } catch MnemonicError.unknownWord(let word) {
            error = "“\(word)” isn't a recovery word. Check its spelling."
        } catch MnemonicError.checksum {
            error = "These words don't belong together. Check that they're all right and in order."
        } catch {
            self.error = error.localizedDescription
        }
    }
}
