#if os(iOS)
import SwiftUI
import UIKit

/// Debug builds: each sideways movement of a route's screen since the launch (`PageMotionTracker`), in order, as
/// `<n> <root|page> <from>><to>[ gone]`: the screen's leading edge in window points where the movement started and where
/// it took the screen (`gone`: the screen left the window, or was drawn empty, first). A push slides the page in from
/// the trailing side and the root aside; a pop the other way. Screenshots taken from the tests catch a push or pop that
/// lasts a third of a second in two frames at best.
@MainActor
@Observable
final class PageMotionLog {
    static let shared = PageMotionLog()

    private(set) var entries: [String] = []

    func add(_ who: String, from: CGFloat, to: CGFloat, gone: Bool) {
        entries.append("\(entries.count + 1) \(who) \(Int(from.rounded()))>\(Int(to.rounded()))\(gone ? " gone" : "")")
    }
}

/// Debug builds: the movements (`PageMotionLog`), one per line (`none` before the first), as the label of an element the
/// UI tests read (`page.motion`).
struct PageMotionLogProbe: View {
    var body: some View {
        let entries = PageMotionLog.shared.entries
        Color.clear
            .frame(width: 1, height: 1)
            .accessibilityElement()
            .accessibilityLabel(Text(verbatim: entries.isEmpty ? "none" : entries.suffix(16).joined(separator: "\n")))
            .accessibilityIdentifier("page.motion")
            .allowsHitTesting(false)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
    }
}

/// Debug builds: follows the screen it is the background of while it is in a window, and logs each sideways movement
/// (`PageMotionLog`): one ends once the screen has stood where it was sent for six frames, or when it leaves the window.
/// Where a slide takes the screen is read from the layers, which hold it from the slide's start, not from where the
/// screen was last drawn: a busy simulator draws a slide in one frame, or in none. Being the screen's background, it
/// goes when the screen draws nothing.
struct PageMotionTracker: UIViewRepresentable {
    let isRoot: Bool

    func makeUIView(context: Context) -> TrackerView {
        let view = TrackerView()
        view.who = isRoot ? "root" : "page"
        return view
    }

    func updateUIView(_ view: TrackerView, context: Context) {}

    final class TrackerView: UIView {
        var who = "page"
        private var link: CADisplayLink?
        private var turns: CFRunLoopObserver?
        /// Where the screen last stood.
        private var rest: CGFloat = 0
        /// The movement under way: where it started and where it takes the screen.
        private var move: (from: CGFloat, to: CGFloat)?
        private var still = 0

        override init(frame: CGRect) {
            super.init(frame: frame)
            isUserInteractionEnabled = false
        }

        required init?(coder: NSCoder) { nil }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard let window, link == nil else { return }
            // A page pushed comes into the window beside its place, the screen under a page popped aside.
            rest = layer.convert(layer.bounds, to: window.layer).minX
            let link = CADisplayLink(target: self, selector: #selector(tick))
            link.add(to: .main, forMode: .common)
            self.link = link
            // After Core Animation's commit (its observer's order is 2,000,000), which starts the slides.
            turns = CFRunLoopObserverCreateWithHandler(nil, CFRunLoopActivity.beforeWaiting.rawValue, true, 2_000_001) { [weak self] _, _ in
                MainActor.assumeIsolated { self?.follow() }
            }
            CFRunLoopAddObserver(CFRunLoopGetMain(), turns, .commonModes)
        }

        override func willMove(toWindow newWindow: UIWindow?) {
            super.willMove(toWindow: newWindow)
            guard newWindow == nil, link != nil else { return }
            follow(leaving: true)
            finish(gone: true)
            link?.invalidate()
            link = nil
            CFRunLoopObserverInvalidate(turns)
            turns = nil
        }

        /// Reads where the screen is drawn and where its layers have it: apart while it slides. One that leaves on its
        /// way got as far as it is drawn (a page popped that draws nothing any more); a page whose slide out is over is
        /// back in its place as it leaves.
        private func follow(leaving: Bool = false) {
            guard let window, let presented = layer.presentation() else { return }
            let drawn = presented.convert(presented.bounds, to: nil).minX
            let place = layer.convert(layer.bounds, to: window.layer).minX
            let sliding = abs(drawn - place) > 0.5
            if sliding || !leaving && abs(place - (move?.to ?? rest)) > 0.5 {
                // One that came into the window in its place already slides in from where it is first drawn.
                move = (from: move?.from ?? (abs(rest - place) > 0.5 ? rest : drawn), to: leaving ? drawn : place)
            }
            if sliding { still = 0 }
        }

        @objc private func tick() {
            follow()
            guard move != nil else { return }
            still += 1
            if still > 6 { finish(gone: false) }
        }

        private func finish(gone: Bool) {
            guard let move else { return }
            if move.from != move.to { PageMotionLog.shared.add(who, from: move.from, to: move.to, gone: gone) }
            rest = move.to
            self.move = nil
            still = 0
        }
    }
}
#endif
