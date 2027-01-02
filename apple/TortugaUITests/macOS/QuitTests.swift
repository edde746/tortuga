import AppKit
import XCTest

/// Quitting the app as its user does: the process ends by itself within seconds.
final class QuitTests: TortugaUITestCase {
    func testQuitCommandEndsTheApp() throws {
        try launchSignedOut()
        app.typeKey("q", modifierFlags: .command)
        requireEnd("⌘Q")
    }

    func testClosingTheWindowEndsTheApp() throws {
        try launchSignedOut()
        app.windows.firstMatch.buttons[XCUIIdentifierCloseWindow].click()
        requireEnd("the window's close button")
    }

    private func launchSignedOut() throws {
        launch(["--dev-sign-in-server", try signInServer.absoluteString])
        require("signIn.server.edit", timeout: 60, "the sign-in screen shows")
    }

    private func requireEnd(_ what: String) {
        if !app.wait(for: .notRunning, timeout: 5) { fail("\(what) leaves the app running after 5 s") }
    }
}

/// The app's answers to AppKit within one quit.
final class QuitTeardownTests: XCTestCase {
    /// Now and then AppKit asks again once it has the reply: the app must not put it off a second time, for no other
    /// reply comes. While the teardown runs its one reply is still to come.
    @MainActor
    func testAskedAgainAfterItsReplyTheAppQuits() async {
        let teardown = QuitTeardown()
        let (finish, finishing) = AsyncStream<Void>.makeStream()
        teardown.shutdown = { for await _ in finish {} }
        let replied = expectation(description: "the teardown's reply")
        XCTAssertEqual(teardown.answer { replied.fulfill() }, .terminateLater)
        XCTAssertEqual(teardown.answer { XCTFail("a second reply") }, .terminateLater)
        finishing.finish()
        await fulfillment(of: [replied], timeout: 5)
        XCTAssertEqual(teardown.answer { XCTFail("a second reply") }, .terminateNow)
    }
}
