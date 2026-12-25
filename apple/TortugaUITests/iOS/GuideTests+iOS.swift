import XCTest

extension GuideTests {
    /// The guide at the largest (accessibility-extra-extra-extra-large) text size: a channel's row holds a programme's
    /// title over its times, which take 100 pt there and are cut off or run into each other in less.
    func testRowsHoldTheirTextsAtTheLargestTextSize() throws {
        try launchDev(addon: true, textSize: Self.largestTextSize)
        let shortcut = require("board.shortcut.guide", timeout: 90, "Home shows the TV Guide shortcut")
        scrollAlong(element("board.shortcuts"), toShow: shortcut)
        activate(shortcut)
        guard let now = requireOnNow(channel: 0, "\(Self.tapping) on TV Guide opens the guide on today") else { return }
        let cell = element(now.id)
        if cell.frame.height < 100 { fail("at the largest text size a programme is \(cell.frame.height) pt tall, less than its two lines") }
        screenSettles()
        shot("guide, largest text")
    }
}
