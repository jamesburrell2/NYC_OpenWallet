import XCTest

/// Walks through the app in the simulator, and keeps a screenshot of each screen.
final class WalletFlowTests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments = ["-reset"]
        app.launch()
    }

    func testCreateWallet() {
        snapshot("1-welcome")
        app.buttons["Create a new wallet"].tap()
        XCTAssertTrue(app.staticTexts["word-1"].waitForExistence(timeout: 10))
        let words = (1...24).map { app.staticTexts["word-\($0)"].label }
        XCTAssertFalse(words.contains(""))
        snapshot("2-recovery-phrase")
        app.swipeUp()
        app.buttons["I wrote them down"].tap()

        for question in 0..<3 {
            let prompt = app.staticTexts["question"]
            XCTAssertTrue(prompt.waitForExistence(timeout: 10))
            let number = Int(prompt.label.filter(\.isNumber))!
            if question == 0 {
                let wrong = app.buttons.matching(NSPredicate(
                    format: "identifier BEGINSWITH 'choice-' AND identifier != %@", "choice-\(words[number - 1])"))
                wrong.firstMatch.tap()
                XCTAssertTrue(app.staticTexts["That's a different word. Check your paper and try again."].exists)
                snapshot("3-check")
            }
            app.buttons["choice-\(words[number - 1])"].tap()
        }
        XCTAssertTrue(app.buttons["receive"].waitForExistence(timeout: 10))
        waitUntilOnline()
        snapshot("4-new-wallet")

        // The same phrase must come back out of the keychain.
        app.buttons["Settings"].tap()
        XCTAssertTrue(app.buttons["Show recovery phrase"].waitForExistence(timeout: 10))
        snapshot("5-settings")
        app.buttons["Show recovery phrase"].tap()
        XCTAssertTrue(app.staticTexts["word-24"].waitForExistence(timeout: 10))
        XCTAssertEqual((1...24).map { app.staticTexts["word-\($0)"].label }, words)

        // The wallet is still there after the app is closed.
        app.terminate()
        app.launchArguments = []
        app.launch()
        XCTAssertTrue(app.buttons["receive"].waitForExistence(timeout: 10))
    }

    func testRestoreReceiveAndSend() {
        app.buttons["I have a recovery phrase"].tap()
        let field = app.descendants(matching: .any)["phrase"].firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText("abandon abandon abandon")
        app.buttons["Restore wallet"].tap()
        XCTAssertTrue(app.staticTexts["restore-error"].waitForExistence(timeout: 5))
        snapshot("6-restore-mistake")
        // The published BIP39 test phrase. Never send coins to it.
        field.tap()
        field.typeText(String(repeating: " abandon", count: 8) + " about")
        app.buttons["Restore wallet"].tap()
        XCTAssertTrue(app.buttons["receive"].waitForExistence(timeout: 10))
        waitUntilOnline()
        snapshot("7-restored")

        app.buttons["receive"].tap()
        let address = app.staticTexts["receive-address"]
        XCTAssertTrue(address.waitForExistence(timeout: 10))
        XCTAssertTrue(address.label.hasPrefix("R"))
        snapshot("8-receive")
        app.buttons["Done"].tap()

        app.buttons["send"].tap()
        let recipient = app.descendants(matching: .any)["recipient"].firstMatch
        XCTAssertTrue(recipient.waitForExistence(timeout: 10))
        recipient.tap()
        recipient.typeText("nyc1qw508d6qejxtdg4y5r3zarvary0c5xw7kxyz")
        let amount = app.textFields["amount"]
        amount.tap()
        amount.typeText("25")
        app.buttons["Review"].tap()
        let error = app.staticTexts["send-error"]
        XCTAssertTrue(error.waitForExistence(timeout: 5))
        XCTAssertTrue(error.label.contains("nyc1"))
        snapshot("9-send")
    }

    /// The tests don't fail when the public server is down; the screenshots show the state.
    private func waitUntilOnline() {
        let label = app.staticTexts["connection"]
        let online = NSPredicate(format: "label == 'Up to date'")
        let result = XCTWaiter().wait(for: [expectation(for: online, evaluatedWith: label)], timeout: 45)
        if result != .completed { print("NOTE: not online: \(label.label)") }
    }

    private func snapshot(_ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
