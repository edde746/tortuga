import XCTest

/// A fling with the keyboard up, which the fling puts away, carries Search's results under the finger as the same
/// fling with the keyboard down does, and on from where the finger let go, never jumping back. The app's frames
/// (`-scrollTraceFile`, the Debug build's scroll trace: the main scroll view's offset and state each frame) tell how
/// each fling went. An iPad runs it on its side: in portrait its screen holds every result, so the page has nothing to
/// scroll.
final class ScrollFlingTests: TortugaUITestCase {
    private let trace = (
        (ProcessInfo.processInfo.environment["TORTUGA_EXCHANGE"].flatMap { $0.isEmpty ? nil : $0 } ?? NSTemporaryDirectory()) as NSString
    ).appendingPathComponent("scroll-\(UUID().uuidString).trace")

    func testSearchFlingWithTheKeyboardUp() throws {
        if isPad {
            addTeardownBlock { TortugaUITestCase.quitAndTurn(to: .portrait) }
            Self.quitAndTurn(to: .landscapeLeft)
        }
        try launchDev(addon: true, arguments: ["-scrollTraceFile", trace])
        activate(navItem("nav.search", "Search is a destination"))
        let field = require("search.field", "Search shows its field")
        activate(field)
        field.typeText("matrix")
        requireCard("search.group.0.item.0", timeout: 30, "typing matrix lists results")
        compareFlings("Search's results")
    }

    /// A fling up with the keyboard as it is, the page back at its top, the same fling again with the keyboard gone:
    /// the first carries the page under the finger as the second does, and the page goes on from where the finger let
    /// it go, never back behind it, but where the finger carried it past its end (the farthest either fling comes to
    /// rest), from where it springs back to that end. How far each went in all is reported, not compared: a drag held
    /// up while the keyboard goes leaves slower whenever the hold falls in its last moments.
    private func compareFlings(_ page: String) {
        sleep(2)
        if !app.keyboards.firstMatch.exists { return fail("\(page): the keyboard isn't up before the first fling") }
        shot("keyboard up")
        fling()
        shot("after the first fling")
        for _ in 0..<4 { app.swipeDown(velocity: .fast) }
        sleep(2)
        fling()
        // The trace's last frames written.
        sleep(1)
        let flings = flingsUp()
        guard flings.count == 2, let end = flings.map(\.rest).max() else { return fail("\(page): the trace holds \(flings.count) flings up, not 2") }
        let back = flings.map { max(0, min($0.released, end) - $0.lowest) }
        let (first, second) = (flings[0], flings[1])
        let line = "\(page), keyboard up then down: under the finger \(Int(first.carried)) and \(Int(second.carried)) pt, "
            + "back behind the finger \(Int(back[0])) and \(Int(back[1])) pt, in all \(Int(first.travel)) and \(Int(second.travel)) pt"
        let report = XCTAttachment(string: line)
        report.name = "flings"
        report.lifetime = .keepAlways
        add(report)
        if first.carried < second.carried * 0.6 { fail("\(page): the page didn't follow the finger with the keyboard up (\(line))") }
        if back[0] >= 1 { fail("\(page): the page went back behind the finger with the keyboard up (\(line))") }
    }

    /// A fast fling up from the window's middle, above the keyboard (a drag over its keys types): a third of the
    /// window's height at three windows' heights a second. XCUITest waits for the page to come to rest.
    private func fling() {
        let window = app.windows.firstMatch.frame
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        start.press(
            forDuration: 0.03, thenDragTo: start.withOffset(CGVector(dx: 0, dy: -window.height / 3)),
            withVelocity: XCUIGestureVelocity(window.height * 3), thenHoldForDuration: 0
        )
        sleep(4)
    }

    /// The trace's flings up (the offset growing): how far the page went under the finger (to the first frame of its
    /// deceleration, the offset `released` there), the lowest offset while decelerating, how far it went in all and
    /// the offset it came to rest at.
    private func flingsUp() -> [(carried: Double, released: Double, lowest: Double, travel: Double, rest: Double)] {
        guard let data = FileManager.default.contents(atPath: trace) else { return [] }
        let values = data.withUnsafeBytes { Array($0.bindMemory(to: Double.self)) }
        let frames = stride(from: 0, to: values.count - 2, by: 3).map { (y: values[$0 + 1], state: values[$0 + 2]) }
        var flings: [(carried: Double, released: Double, lowest: Double, travel: Double, rest: Double)] = []
        var index = 1
        while index < frames.count {
            guard frames[index].state == 1, frames[index - 1].state != 1 else {
                index += 1
                continue
            }
            let start = frames[index - 1].y
            var end = index
            while end < frames.count, frames[end].state == 1 { end += 1 }
            let released = frames[min(end, frames.count - 1)].y
            var lowest = released
            while end < frames.count, frames[end].state == 2 {
                lowest = min(lowest, frames[end].y)
                end += 1
            }
            let rest = frames[min(end, frames.count - 1)].y
            if rest > start {
                flings.append((carried: released - start, released: released, lowest: lowest, travel: rest - start, rest: rest))
            }
            index = end
        }
        return flings
    }
}
