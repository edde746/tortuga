import XCTest

/// The TV guide by touch on iPhone and iPad and with the pointer on the Mac, on the test addon's guide
/// (`GuideTestSupport`):
/// - Home's shortcuts offer TV Guide, which opens the guide on today with Tortuga One's programme on now picked (iPad
///   and the Mac: in the details over the channels, with Play);
/// - a tap or click on Tortuga One's next programme (in the day's last half hour the one before) picks it: iPad and the
///   Mac show it in the details, iPhone in a sheet with its details and Play, Play whole at the sheet's half height,
///   which Close puts away;
/// - the time scrolls sideways (a swipe on iOS, the wheel sideways on the Mac) with the channel column fixed, and the
///   Now chip brings it back, with the channels left where they are (`testNowKeepsTheChannelsShown`, on iPhone);
/// - Tomorrow's chip shows tomorrow (nothing on now), the Now chip today again with the programme on now picked;
/// - Play (iPhone: in the programme's sheet) plays the channel: the player plays its live stream; back from it, the
///   guide shows the time it was scrolled to (iOS);
/// - in Arabic the channels are named beside the programmes, as in English (`testChannelsShowInArabic`).
final class GuideTests: TortugaUITestCase {
    func testGuideOpensOnNowPicksScrollsSwitchesDaysAndPlaysAChannel() throws {
        try launchDev(addon: true)
        let shortcut = require("board.shortcut.guide", timeout: 90, "Home shows the TV Guide shortcut")
        // An iPhone's chips run past the screen's edge.
        scrollAlong(element("board.shortcuts"), toShow: shortcut)
        if shortcut.label != "TV Guide" { fail("Home's guide shortcut reads '\(shortcut.label)', not 'TV Guide'") }
        shot("home: tv guide shortcut")

        activate(shortcut)
        guard let now = requireOnNow(channel: 0, "\(Self.tapping) on TV Guide opens the guide on today") else { return }
        requireDaySelected(1, "the guide opened")
        requirePicked(now.id, "the guide opened on Tortuga One's programme on now")
        if hasDetails {
            requireDetailsTitle(now.title, "the guide opened")
            require("guide.play", "the details offer Play")
        }
        shot("guide on now")

        // The day's last half hour has no next programme: the one before stands in.
        let next = element("guide.programme.0.\(now.index + (guideProgrammesLeftToday > 0 ? 1 : -1))")
        activate(next)
        if hasDetails {
            requirePicked(next.identifier, "\(Self.tapping) on Tortuga One's next programme")
            requireDetailsTitle(next.label, "\(Self.tapping) on Tortuga One's next programme")
            shot("next programme picked")
        } else {
            let play = require("guide.play", "\(Self.tapping) on Tortuga One's next programme opens its sheet with Play")
            requireDetailsTitle(next.label, "the next programme's sheet")
            if !waitUntil(5, { windowFrame.contains(play.frame) }) {
                fail("the sheet at half height cuts Play: it lies at \(play.frame), the window at \(windowFrame)")
            }
            shot("next programme's sheet")
            activate(require("guide.sheet.close", "the sheet offers Close"))
            requireGone("guide.play", "Close puts the sheet away")
            requirePicked(next.identifier, "the sheet put away")
        }

        let channel = require("guide.channel.0", "the guide shows Tortuga One's logo")
        let (x, channelX) = (next.frame.minX, channel.frame.minX)
        // Toward later hours in the morning, earlier ones from noon: an evening's time shown already reaches midnight.
        let later = Calendar.current.component(.hour, from: Date()) < 12
        #if os(macOS)
        element("guide.grid").scroll(byDeltaX: later ? -600 : 600, deltaY: 0)
        #else
        if later { ready("guide.grid").swipeLeft() } else { ready("guide.grid").swipeRight() }
        #endif
        if !waitUntil(5, { later ? next.frame.minX < x - 50 : next.frame.minX > x + 50 }) {
            fail("scrolling sideways doesn't move the programmes along: the next one stays at x \(Int(next.frame.minX))")
        }
        if abs(channel.frame.minX - channelX) > 2 { fail("the time scrolled, the channel column moved from x \(Int(channelX)) to \(Int(channel.frame.minX))") }
        shot("time scrolled")
        activate(require("guide.now", "the guide offers the Now chip"))
        if !waitUntil(5, { abs(next.frame.minX - x) < 30 }) { fail("the Now chip leaves the next programme at x \(Int(next.frame.minX)), not back at \(Int(x))") }

        activate(require("guide.day.2", "the guide offers Tomorrow"))
        requireDaySelected(2, "\(Self.tapping) on Tomorrow")
        requireNothingOnNow(channel: 0, "Tomorrow picked")
        shot("tomorrow")
        activate(element("guide.now"))
        requireDaySelected(1, "the Now chip")
        guard let today = requireOnNow(channel: 0, "the Now chip shows today") else { return }
        requirePicked(today.id, "today again, the programme on now")
        shot("today again")

        #if os(iOS)
        // The guide comes back from the player at the time it was scrolled to.
        let cell = element(today.id)
        let grid = ready("guide.grid")
        grid.coordinate(withNormalizedOffset: CGVector(dx: later ? 0.6 : 0.4, dy: 0.2))
            .press(forDuration: 0.05, thenDragTo: grid.coordinate(withNormalizedOffset: CGVector(dx: later ? 0.4 : 0.6, dy: 0.2)), withVelocity: .slow, thenHoldForDuration: 0.3)
        let scrolledX = cell.frame.minX
        #endif
        if !hasDetails { activate(element(today.id)) }
        activate(require("guide.play", hasDetails ? "the details offer Play" : "\(Self.tapping) on the programme on now opens its sheet with Play"))
        requireChannelPlaying("Play on Tortuga One's programme on now")
        shot("playing")
        #if os(iOS)
        closePlayer(element("player.video"), "the player's back button closes the channel")
        // The channel's own page lies between the player and the guide.
        for _ in 0..<2 where !element("guide.grid").exists(within: 3) { goBack() }
        if !waitUntil(5, { cell.exists }) { fail("the guide comes back without the programme on now") }
        if !holds(for: 2, { abs(cell.frame.minX - scrolledX) < 5 }) {
            fail("back from the player the programme on now lies at x \(Int(cell.frame.minX)), not where it was scrolled to (\(Int(scrolledX)))")
        }
        shot("back in the guide")
        #endif
    }

    #if os(iOS)
    /// On an iPhone in landscape, too low for the four channels: scrolled down to the last ones, Now brings the time
    /// back and leaves the channels where they are.
    func testNowKeepsTheChannelsShown() throws {
        try XCTSkipIf(isPad, "an iPad shows the test addon's four channels whole")
        try launchDev(addon: true)
        let shortcut = require("board.shortcut.guide", timeout: 90, "Home shows the TV Guide shortcut")
        scrollAlong(element("board.shortcuts"), toShow: shortcut)
        activate(shortcut)
        requireOnNow(channel: 0, "the guide opens on today")
        turn(to: .landscapeLeft)
        defer { turn(to: .portrait) }
        let last = require("guide.channel.3", "the guide lists its last channel")
        let grid = ready("guide.grid")
        let y = last.frame.minY
        grid.swipeUp()
        if !waitUntil(5, { last.frame.minY < y - 20 }) { fail("the channels don't scroll: the last one stays at y \(Int(last.frame.minY))") }
        if Calendar.current.component(.hour, from: Date()) < 12 { grid.swipeLeft() } else { grid.swipeRight() }
        let scrolled = last.frame.minY
        shot("landscape: channels and time scrolled")
        activate(element("guide.now"))
        let shown = grid.frame
        // Four's every other slot is empty.
        if !waitUntil(10, { (guideCells(channel: 2) + guideCells(channel: 3)).contains { $0.onNow && $0.frame.intersects(shown) } }) {
            fail("the Now chip doesn't bring the time back")
        }
        if abs(last.frame.minY - scrolled) > 5 { fail("the Now chip moved the last channel from y \(Int(scrolled)) to \(Int(last.frame.minY))") }
        shot("landscape: back on now")
    }
    #endif

    /// In Arabic, laid out right to left, the time still runs from left to right, and the first channel's logo and name
    /// are whole on screen at the left of the programmes, as the guide opens (shot as "guide in arabic").
    func testChannelsShowInArabic() throws {
        try launchDev(addon: true, languages: ["ar"])
        let shortcut = require("board.shortcut.guide", timeout: 90, "Home shows the TV Guide shortcut")
        scrollAlong(element("board.shortcuts"), toShow: shortcut)
        activate(shortcut)
        let channel = require("guide.channel.0", timeout: 30, "the guide lists its first channel")
        let grid = require("guide.grid", "the guide shows its programmes")
        // The grid scrolls to its opening time once laid out.
        if !waitUntil(5, { channel.frame.minX >= windowFrame.minX && channel.frame.maxX <= windowFrame.maxX }) {
            fail("in Arabic the first channel lies at \(channel.frame), off the window (\(windowFrame))")
        }
        if channel.frame.maxX > grid.frame.minX + 2 { fail("in Arabic the first channel (\(channel.frame)) isn't left of the programmes (\(grid.frame))") }
        let cells = guideCells(channel: 0)
        if cells.count < 2 || cells[0].frame.minX > cells[1].frame.minX { fail("in Arabic the programmes don't run from left to right: \(cells.prefix(2).map(\.frame))") }
        shot("guide in arabic")
    }

    /// iPad and the Mac show the picked programme in the details over the channels; iPhone in a sheet.
    private var hasDetails: Bool {
        #if os(iOS)
        isPad
        #else
        true
        #endif
    }

    /// Waits up to 5 s for the programme `id` to read as picked (selected); fails with `what`.
    private func requirePicked(_ id: String, _ what: String) {
        let cell = element(id)
        if !waitUntil(5, { cell.exists && cell.isSelected }) { fail("\(what): \(id) isn't picked") }
    }
}
