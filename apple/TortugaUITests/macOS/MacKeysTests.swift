import AppKit
import XCTest

/// The arrow keys and Return through the Mac's screens, with the system's Keyboard navigation (System Settings →
/// Keyboard) on or off, as the Mac has it: Home's shelves, Discover's and Library's grids, Search's results and a
/// title's page, entered from the sidebar by Right or Return, or by the first arrow where nothing has focus. The focused
/// element is the app's own probe's (`app.keyboardFocus`).
final class MacKeysTests: TortugaUITestCase {
    /// Right in the sidebar goes into the page, the arrows between its shortcuts and cards, Return opens the focused card,
    /// back on Home the arrows go on from it, and Left past the first card goes back to the sidebar.
    func testArrowsOnHome() throws {
        try launchDev(addon: true)
        openInSidebar("nav.board", showing: "board.row.0.item.0")
        press(.rightArrow)
        requireFocus("board.shortcut.", "Right in the sidebar goes into Home")
        press(.downArrow)
        let first = requireFocus("board.row.0.item.0", "Down from the shortcuts goes to the first shelf")
        shot("home first poster focused")
        press(.rightArrow)
        requireFocus("board.row.0.item.1", "Right goes to the next card")
        shot("home second poster focused")
        press(.leftArrow)
        press(.leftArrow)
        requireFocus("AXOutline", "Left past the first card goes to the sidebar")
        press(.return)
        requireFocus(first, "Return in the sidebar goes back to the card that had focus")
        for _ in 0..<3 { press(.downArrow) }
        let lower = requireFocus("board.row.3.item.", "Down goes from shelf to shelf")
        requireOnScreen(lower, "Down to the fourth shelf")
        for _ in 0..<9 { press(.rightArrow) }
        let far = requireFocus("board.row.3.item.", "Right goes along the shelf")
        if far == lower { fail("Right along the fourth shelf leaves focus on \(lower)") }
        requireOnScreen(far, "Right along the fourth shelf")
        shot("home fourth shelf focused")
        press(.return)
        require("detail.play", timeout: 60, "Return opens the focused card")
        sleep(2)
        press(.downArrow)
        requireFocus("detail.play", "the first arrow on a title's page goes to Play")
        shot("play focused")
        press(.rightArrow)
        requireFocus("detail.library", "Right goes along the actions")
        app.typeKey("1", modifierFlags: .command)
        require(far, timeout: 30, "⌘1 goes back to Home")
        sleep(2)
        requireFocus(far, "back on Home focus is on the card that was opened")
        press(.upArrow)
        let above = requireFocus("board.row.2.item.", "Up back on Home goes on from it")
        if abs(element(above).frame.midX - element(far).frame.midX) > element(far).frame.width {
            fail("Up back on Home goes to \(above), not over \(far)")
        }
    }

    /// In Library's grid an arrow goes to the card beside or under the focused one, Up from the first row to the filters,
    /// whose menus take Return and the arrows; in a grid opened again where the pointer scrolled it, the arrows scroll on
    /// from there, and it opens again where they left it.
    func testArrowsInLibrary() throws {
        try launchDev(addon: true, arguments: Self.pagesInLibrary)
        openInSidebar("nav.library", showing: "library.item.0")
        press(.rightArrow)
        requireFocus("library.item.0", "Right in the sidebar goes to the grid's first card")
        press(.rightArrow)
        let beside = requireFocus("library.item.1", "Right goes to the card beside it")
        press(.downArrow)
        let under = requireFocus("library.item.", "Down goes to the next row")
        if abs(element(under).frame.midX - element(beside).frame.midX) > 2 { fail("Down from \(beside) goes to \(under), not under it") }
        shot("library card focused")
        press(.upArrow)
        press(.upArrow)
        // The app reports focus in the header row as the window's content, XCUITest as the filter's.
        let filters = ["library.view", "library.type", "library.sort"]
        guard filters.contains(where: { element($0).value(forKey: "hasKeyboardFocus") as? Bool == true }) else {
            return fail("Up from the first row goes to none of the filters: focus is on \(keyboardFocus)")
        }
        shot("library filter focused")
        let sort = element("library.sort")
        for _ in 0..<2 where sort.value(forKey: "hasKeyboardFocus") as? Bool != true { press(.rightArrow) }
        let before = sort.title
        // Down to the menu's first entry, the sort picked, and to the next.
        for key in [XCUIKeyboardKey.return, .downArrow, .downArrow] { press(key) }
        shot("library sort menu opened by Return")
        press(.return)
        if !waitUntil(5, { sort.title != before }) { fail("the keys in the sort's menu leave it at \(before)") }
        sleep(2)
        if NSApplication.shared.isFullKeyboardAccessEnabled {
            // Down opens a focused menu there: to the grid by the sidebar.
            for _ in 0..<4 where keyboardFocus != "AXOutline" { press(.leftArrow) }
            press(.rightArrow)
        } else {
            press(.downArrow)
        }
        requireFocus("library.item.", "the keys go back from the filters to the grid")
        for _ in 0..<4 { press(.downArrow) }
        let low = requireFocus("library.item.", "Down goes on through the grid")
        requireOnScreen(low, "Down through the grid")
        // Scrolled by the pointer, the grid opens there again.
        app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.6, dy: 0.6)).scroll(byDeltaX: 0, deltaY: -300)
        sleep(2)
        openInSidebar("nav.discover", showing: "discover.item.0")
        openInSidebar("nav.library", showing: "library.view")
        press(.rightArrow)
        let again = requireFocus("library.item.", "Right goes into the grid opened again")
        if again == "library.item.0" { fail("the grid opened again is back at its top") }
        for _ in 0..<2 { press(.downArrow) }
        let lower = requireFocus("library.item.", "Down goes on through the grid opened again")
        if lower == again { fail("Down in the grid opened again leaves focus on \(again)") }
        requireOnScreen(lower, "Down through the grid opened again")
        shot("library opened again, two rows down")
        openInSidebar("nav.discover", showing: "discover.item.0")
        openInSidebar("nav.library", showing: lower)
        requireOnScreen(lower, "the grid opened where the arrows left it")
        press(.rightArrow)
        for _ in 0..<4 { press(.upArrow) }
        requireOnScreen(requireFocus("library.item.", "Up goes back through the grid"), "Up through the grid opened again")
    }

    /// Discover's grid, as Library's; Down in Search's field goes to the results, and Up from them back to the field.
    func testArrowsInDiscoverAndSearch() throws {
        try launchDev()
        openInSidebar("nav.discover", showing: "discover.item.0")
        press(.rightArrow)
        requireFocus("discover.item.0", "Right in the sidebar goes to Discover's first card")
        press(.downArrow)
        let under = requireFocus("discover.item.", "Down goes to the next row")
        if under == "discover.item.0" { fail("Down leaves focus on Discover's first card") }
        shot("discover card focused")
        ready("nav.search").click()
        requireFocus("search.field", "a click on Search goes to its field")
        app.typeText("matrix")
        require("search.group.0.item.0", timeout: 60, "matrix lists results")
        sleep(2)
        press(.downArrow)
        requireFocus("search.group.0.item.0", "Down in the field goes to the first result")
        shot("search result focused")
        press(.upArrow)
        requireFocus("search.field", "Up from the first results goes back to the field")
        press(.downArrow)
        press(.return)
        require("detail.play", timeout: 60, "Return opens the focused result")
    }

    /// On a series' page the first arrow goes to Play, Right along the actions, whose menu Return opens, and on to the
    /// episodes, where Down goes from one to the next; Return on one opens its streams.
    func testArrowsOnASeriesPage() throws {
        try launchDev(addon: true, open: ["board", "detail:series:tortuga-series"])
        require("detail.play", timeout: 90, "the series' page shows Play")
        require("detail.episode.0", timeout: 30, "the series lists its episodes")
        sleep(3)
        press(.downArrow)
        requireFocus("detail.play", "the page's first arrow goes to Play")
        press(.rightArrow)
        let action = requireFocus("detail.", "Right goes along the actions")
        if action == "detail.play" { fail("Right leaves focus on Play") }
        shot("action focused")
        for _ in 0..<8 where keyboardFocus != "detail.download" { press(.rightArrow) }
        requireFocus("detail.download", "Right goes along the actions to the download")
        press(.return)
        _ = menuEntry("All episodes", "Return on the download opens its menu")
        shot("download menu opened by Return")
        app.typeKey(.escape, modifierFlags: [])
        sleep(1)
        for _ in 0..<4 where !keyboardFocus.hasPrefix("detail.episode.") { press(.rightArrow) }
        requireFocus("detail.episode.", "Right past the actions goes to the episodes")
        for _ in 0..<3 { press(.upArrow) }
        for _ in 0..<2 where keyboardFocus != "detail.episode.0" { press(.downArrow) }
        requireFocus("detail.episode.0", "Up and Down go between the season and its episodes")
        press(.downArrow)
        requireFocus("detail.episode.1", "Down goes to the next episode")
        shot("episode focused")
        press(.rightArrow)
        requireFocus("detail.episode.1.menu", "Right goes to the episode's menu")
        press(.leftArrow)
        press(.leftArrow)
        let back = requireFocus("detail.", "Left from the episodes goes back to the details")
        if back.hasPrefix("detail.episode.") { fail("Left from the episodes leaves focus on \(back)") }
        for _ in 0..<4 where !keyboardFocus.hasPrefix("detail.episode.") { press(.rightArrow) }
        press(.return)
        require("streams.row.0", timeout: 60, "Return on an episode opens its streams")
    }

    /// Once the player has closed, the next arrow goes back to the control of the title's page that had focus.
    func testArrowsGoOnAfterThePlayer() throws {
        try launchDev(addon: true, open: ["board", "detail:movie:tt0111161"])
        require("detail.play", timeout: 90, "the film's page shows Play")
        sleep(3)
        press(.downArrow)
        requireFocus("detail.play", "the page's first arrow goes to Play")
        press(.return)
        ready(require("streams.row.0", timeout: 60, "Return on Play lists the streams")).click()
        require("player.video", "a click on the first stream opens the player")
        requirePlayback(1, timeout: 90)
        // The first ones may close prompts to skip.
        for _ in 0..<5 where element("player.video").exists { press(.escape) }
        requireGone("player.video", "Escape closes the player")
        sleep(2)
        press(.downArrow)
        requireFocus("detail.play", "an arrow after the player goes back to Play")
    }

    /// A click on a page takes the keys from the sidebar, so the next arrow stays on the page. With the system's Keyboard
    /// navigation off a click also takes focus and its ring off a card, and Tab goes to the sidebar, not from card to
    /// card.
    func testClicksAndTabKeepTheirWays() throws {
        try launchDev(addon: true)
        openInSidebar("nav.board", showing: "board.row.0.item.0")
        ready("board.row.0.item.0").click()
        require("detail.play", timeout: 60, "a click opens a title's page")
        sleep(2)
        press(.downArrow)
        requireFocus("detail.play", "the first arrow on a page opened by a click goes to Play")
        try XCTSkipIf(NSApplication.shared.isFullKeyboardAccessEnabled, "the Mac's Keyboard navigation is on")
        app.windows.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.98, dy: 0.5)).click()
        if !waitUntil(3, { keyboardFocus == "AXWindow" }) { fail("a click leaves focus on \(keyboardFocus)") }
        press(.downArrow)
        requireFocus("detail.play", "an arrow after the click goes back to Play")
        press(.tab)
        requireFocus("AXOutline", "Tab goes to the sidebar")
    }

    // MARK: - Steps

    /// Clicks the sidebar's `id` and waits for `content` and for the screen to settle.
    private func openInSidebar(_ id: String, showing content: String) {
        ready(require(id, timeout: 90, "the sidebar lists \(id)")).click()
        require(content, timeout: 90, "\(id) shows \(content)")
        sleep(3)
    }

    /// Presses a key and gives the focus probe, which looks four times a second, time to see what it did.
    private func press(_ key: XCUIKeyboardKey) {
        app.typeKey(key, modifierFlags: [])
        Thread.sleep(forTimeInterval: 0.9)
    }

    /// What has the keyboard's focus: its accessibility identifier, else its role (the sidebar's list: AXOutline).
    private var keyboardFocus: String {
        let probe = element("app.keyboardFocus")
        guard probe.exists, probe.label.hasPrefix("focus=") else { return "none" }
        return String(probe.label.dropFirst("focus=".count))
    }

    /// Fails with `what` unless an element whose identifier starts with `prefix` has focus; the element's.
    @discardableResult
    private func requireFocus(_ prefix: String, _ what: String) -> String {
        if !waitUntil(3, { keyboardFocus.hasPrefix(prefix) }) { fail("\(what): focus is on \(keyboardFocus), not \(prefix)") }
        return keyboardFocus
    }

    /// Fails with `what` unless the element lies inside the window.
    private func requireOnScreen(_ id: String, _ what: String) {
        let window = app.windows.firstMatch.frame
        if !waitUntil(3, { window.contains(element(id).frame) }) { fail("\(what): \(id) at \(element(id).frame) isn't inside the window \(window)") }
    }
}
