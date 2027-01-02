import AppKit
import SwiftUI
import TortugaKit

/// Whether the controls of a screen the arrow keys work on (`arrowKeys`) take the keyboard's focus. With the system's
/// Keyboard navigation on (System Settings → Keyboard; off by default) AppKit gives every control focus itself. With it
/// off they take focus while the arrows move it (`ArrowFocus`): from the first arrow until a click or Tab, which stays
/// the system's then, between the text fields and the lists.
@MainActor
@Observable
final class KeyFocus {
    static let shared = KeyFocus()

    /// The system's Keyboard navigation, read again with each arrow: ⌃F7 turns it on and off anywhere.
    fileprivate(set) var system = NSApp.isFullKeyboardAccessEnabled
    /// With it off, the arrows move focus.
    fileprivate(set) var arrows = false
    /// How many times the arrows have scrolled a focused view into sight (`ArrowFocus.reveal`).
    @ObservationIgnored fileprivate(set) var reveals = 0

    fileprivate func readSystem() {
        let now = NSApp.isFullKeyboardAccessEnabled
        if system != now { system = now }
    }
}

/// A control the arrows reach (`arrowFocusButton`, `arrowFocusable`): with the system's Keyboard navigation off it is
/// focusable itself while the arrows move focus, in the app's white ring (`ring`, its corner radius; nil where the
/// control's style shows focus), and Return and Space press it; with it on the system's focus and ring are the control's
/// own, Space presses it (Down opens a menu too), and Return does as well. `press` runs, or without one (a menu) the
/// control is clicked.
struct ArrowFocusable: ViewModifier {
    var ring: CGFloat?
    var press: (() -> Void)?

    @Environment(\.arrowKeys) private var arrowKeys
    @Environment(\.isEnabled) private var enabled
    @FocusState private var focused: Bool

    func body(content: Content) -> some View {
        if !arrowKeys {
            content
        } else if KeyFocus.shared.system {
            // Not focusable around the control, which would take the system's focus from it.
            content
                .onKeyPress(.return, phases: .down) { _ in pressed() }
                .focused($focused)
                .background { if focused { FocusedPlace() } }
        } else {
            content
                .environment(\.arrowFocused, focused)
                .overlay {
                    if let ring, focused { FocusRingShape(radius: ring) }
                }
                .focusable(KeyFocus.shared.arrows && enabled, interactions: .edit)
                .focusEffectDisabled()
                .onKeyPress(keys: [.return, .space], phases: .down) { _ in pressed() }
                .focused($focused)
                .background { if focused { FocusedPlace() } }
        }
    }

    private func pressed() -> KeyPress.Result {
        if let press { press() } else { ArrowFocus.shared.clickFocused() }
        return .handled
    }
}

/// Where the focused control lies, behind it: a page back from under another has its focus back before the window's key
/// view loop has its controls, and until then no view of the window's is the focused one (`ArrowFocus.focused(in:)`).
private struct FocusedPlace: NSViewRepresentable {
    func makeNSView(context: Context) -> PlaceView { PlaceView() }

    func updateNSView(_ view: PlaceView, context: Context) {}

    final class PlaceView: NSView {
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if window != nil { ArrowFocus.shared.place = self }
        }

        override func hitTest(_ point: NSPoint) -> NSView? { nil }
    }
}

/// `ArrowFocusable` on a button: set nearest the button, it leaves the button's look to the style set around it.
struct ArrowFocusButtonStyle: PrimitiveButtonStyle {
    let ring: CGFloat?

    func makeBody(configuration: Configuration) -> some View {
        Button(configuration).modifier(ArrowFocusable(ring: ring, press: configuration.trigger))
    }
}

/// The arrow keys between the window's focusable views: an arrow no view in the window took (a text field's caret, the
/// sidebar's selection, the player's seek) comes up the responder chain to this responder, after the window, which moves
/// the keyboard's focus to the focusable view nearest the focused one that way; with nothing focused, into the page
/// (`enterPage`), and past the page's side onto the sidebar. It picks among the views Tab goes through with the system's
/// Keyboard navigation on; with it off it has the page's controls take focus first (`KeyFocus`), and a click takes focus
/// off them. The view focus lands on scrolls into view.
@MainActor
final class ArrowFocus: NSResponder {
    static let shared = ArrowFocus()

    private var monitor: Any?
    /// The page's view that had focus last.
    private weak var last: NSView?
    fileprivate weak var place: NSView?
    private weak var window: NSWindow?

    /// The player covers the window, whose keys are its own. Gone, it leaves them with the window's content, where the
    /// arrows have nothing to go from: with nothing focused, the next goes back to what had focus.
    var covered = false {
        didSet {
            if covered {
                endArrows(in: window)
            } else if oldValue {
                window?.makeFirstResponder(nil)
            }
        }
    }

    /// Takes the keys `window` and its views leave, from now on.
    static func follow(_ window: NSWindow) {
        guard shared.window == nil else { return }
        shared.window = window
        shared.nextResponder = window.nextResponder
        window.nextResponder = shared
        shared.monitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown]) { event in
            // On the main thread, before the event goes to its window.
            nonisolated(unsafe) let event = event
            MainActor.assumeIsolated {
                if event.type == .leftMouseDown {
                    shared.clicked(event)
                } else if event.keyCode == 48, event.modifierFlags.isDisjoint(with: [.command, .control, .option]) {
                    // Tab: the system's from here.
                    shared.endArrows(in: event.window)
                }
            }
            return event
        }
    }

    override func keyDown(with event: NSEvent) {
        guard !covered, let arrow = Arrow(event), let window = event.window, move(arrow, in: window) else {
            return super.keyDown(with: event)
        }
    }

    // MARK: - Moving

    /// Focus into the key window's page, from the sidebar, from Search's field or from nowhere: onto the view that had it
    /// last, else onto the first of the leading column (a page's Play before its episodes), a text link only where there is
    /// nothing else, among those on screen in what the page scrolls (its filters are above). False where the page has
    /// none.
    func enterPage() -> Bool {
        guard !covered, let window = NSApp.keyWindow, let content = window.contentView else { return false }
        beginArrows(in: window)
        let sidebar = Self.sidebar(in: content)
        let all = Self.focusable(in: content).filter { view in !(sidebar.map(view.isDescendant) ?? false) }
        let scrolled = all.filter { $0.enclosingScrollView != nil }
        let page = Self.page(in: content, beside: sidebar)
        let shown = (scrolled.isEmpty ? all : scrolled).map { (view: $0, frame: Self.frame(of: $0, beside: sidebar)) }
            .filter { $0.frame.intersects(page) }
        let whole = shown.filter { page.contains($0.frame) }
        let mirrored = InterfaceLocale.shared.isRightToLeft(tag: InterfaceLocale.shared.tag.value as String)
        let choices = whole.isEmpty ? shown : whole
        // A link is a line of text, shorter than any button (a title's IMDb rating over its Play).
        let buttons = choices.filter { $0.frame.height > HitTarget.side - 1 }
        let first = (buttons.isEmpty ? choices : buttons).min { a, b in
            let (near, far) = mirrored ? (b.frame.maxX, a.frame.maxX) : (a.frame.minX, b.frame.minX)
            return abs(near - far) > 1 ? near < far : a.frame.minY < b.frame.minY
        }
        guard let target = shown.first(where: { $0.view === last }) ?? first else { return false }
        return focus(target.view, in: window)
    }

    /// Focus onto the view nearest the focused one toward `arrow`; false where there is none. A view out of sight in a
    /// scrolled row or page counts.
    private func move(_ arrow: Arrow, in window: NSWindow) -> Bool {
        guard let content = window.contentView else { return false }
        beginArrows(in: window)
        guard let focused = focused(in: window) else { return enterPage() }
        let sidebar = Self.sidebar(in: content)
        let inSidebar = { (view: NSView) in sidebar.map(view.isDescendant) ?? false }
        let from = Self.frame(of: focused, beside: sidebar)
        let toward = Self.focusable(in: content).compactMap { view -> (view: NSView, frame: CGRect, distance: CGFloat)? in
            guard view !== focused, inSidebar(view) == inSidebar(focused) else { return nil }
            let to = Self.frame(of: view, beside: sidebar)
            guard !to.isEmpty, let distance = arrow.distance(from: from, to: to) else { return nil }
            return (view, to, distance)
        }
        guard arrow.isSideways, !inSidebar(focused) else {
            // In the focused view's column (a series' episodes, or its details), or to and from what doesn't scroll (the
            // filters).
            let column = Self.column(of: focused)
            return toward.filter { view in
                guard let column, let other = Self.column(of: view.view) else { return true }
                return column.overlaps(other)
            }.min { $0.distance < $1.distance }.map { focus($0.view, in: window) } ?? false
        }
        // Along the row, else to a column beside this one (a series' episodes and its Play), else, on its side, into the
        // sidebar.
        let page = Self.page(in: content, beside: sidebar)
        let nearest = toward.filter { $0.frame.minY < from.maxY && $0.frame.maxY > from.minY }.min { $0.distance < $1.distance }
            ?? toward.filter { page.contains($0.frame) }.min { $0.distance < $1.distance }
        if let nearest { return focus(nearest.view, in: window) }
        guard let sidebar, (page.minX > 0) == (arrow == .left), let list = Self.focusable(in: sidebar).first else { return false }
        return focus(list, in: window)
    }

    /// The focused view: the window's first responder, or while that is SwiftUI's own view, which takes no focus, the one
    /// over the focused control's place. Nil with nothing focused.
    private func focused(in window: NSWindow) -> NSView? {
        if let view = window.firstResponder as? NSView, view.canBecomeKeyView { return view }
        guard let place, place.window === window, let content = window.contentView else { return nil }
        let sidebar = Self.sidebar(in: content), middle = Self.frame(of: place, beside: nil)
        return Self.focusable(in: content).first { Self.frame(of: $0, beside: sidebar).contains(CGPoint(x: middle.midX, y: middle.midY)) }
    }

    private func focus(_ view: NSView, in window: NSWindow) -> Bool {
        guard window.makeFirstResponder(view) else { return false }
        Self.reveal(view, in: window)
        if let content = window.contentView, !(Self.sidebar(in: content).map(view.isDescendant) ?? false) { last = view }
        return true
    }

    // MARK: - Starting and ending

    /// The controls made since the last key join the window's key view loop; with the system's Keyboard navigation off
    /// they take focus from here on.
    private func beginArrows(in window: NSWindow) {
        KeyFocus.shared.readSystem()
        if !KeyFocus.shared.system, !KeyFocus.shared.arrows {
            KeyFocus.shared.arrows = true
            window.contentView?.layoutSubtreeIfNeeded()
        }
        window.recalculateKeyViewLoop()
    }

    /// A sheet comes up over `window`, its controls the system's to focus.
    func sheetBegins(over window: NSWindow) {
        endArrows(in: window)
    }

    /// The controls take no focus from here on, before an event at hand reaches `window`.
    private func endArrows(in window: NSWindow?) {
        guard KeyFocus.shared.arrows else { return }
        KeyFocus.shared.arrows = false
        window?.contentView?.layoutSubtreeIfNeeded()
    }

    /// A click takes the arrows' focus off the control that had it; one on the page takes the sidebar's too, where the
    /// page (a text field) takes none itself: the next arrow moves on the page.
    private func clicked(_ event: NSEvent) {
        guard !covered, let window = event.window, window === self.window, let content = window.contentView else { return }
        if KeyFocus.shared.arrows {
            if window.firstResponder is NSView, !(window.firstResponder is NSText) { window.makeFirstResponder(nil) }
            endArrows(in: window)
        } else if let sidebar = Self.sidebar(in: content), !sidebar.bounds.contains(sidebar.convert(event.locationInWindow, from: nil)) {
            DispatchQueue.main.async {
                guard let focused = window.firstResponder as? NSView, focused.isDescendant(of: sidebar) else { return }
                window.makeFirstResponder(nil)
            }
        }
    }

    // MARK: - Pressing

    /// Clicks the control under the focused view, as the mouse does, past the event monitors (`clicked`): once the key
    /// press is over, as a menu keeps the click until it closes, and from the run loop, not the main queue, which would
    /// stand still until then.
    func clickFocused() {
        guard let window = NSApp.keyWindow, let focused = focused(in: window) else { return }
        RunLoop.main.perform {
            MainActor.assumeIsolated {
                if NSApp.keyWindow === window, self.focused(in: window) === focused { Self.click(focused, in: window) }
            }
        }
    }

    private static func click(_ view: NSView, in window: NSWindow) {
        guard let content = window.contentView else { return }
        let place = frame(of: view, beside: sidebar(in: content))
        let middle = NSPoint(x: place.midX, y: content.bounds.height - place.midY)
        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            let event = NSEvent.mouseEvent(
                with: type, location: middle, modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime,
                windowNumber: window.windowNumber, context: nil, eventNumber: 0, clickCount: 1, pressure: 1
            )
            if let event { window.sendEvent(event) }
        }
    }

    // MARK: - The window's views

    private static func focusable(in view: NSView) -> [NSView] {
        view.isHidden ? [] : (view.canBecomeKeyView ? [view] : []) + view.subviews.flatMap(focusable)
    }

    /// The sidebar beside the page, while it shows.
    private static func sidebar(in view: NSView) -> NSView? {
        let items = ((view as? NSSplitView)?.delegate as? NSSplitViewController)?.splitViewItems ?? []
        if let item = items.first(where: { $0.behavior == .sidebar }) { return item.isCollapsed ? nil : item.viewController.view }
        return view.subviews.lazy.compactMap(sidebar).first
    }

    /// The window beside the sidebar, its y down from the top.
    private static func page(in content: NSView, beside sidebar: NSView?) -> CGRect {
        guard let sidebar else { return content.bounds }
        let side = frame(of: sidebar, beside: nil)
        let (start, end) = side.midX < content.bounds.midX ? (side.maxX, content.bounds.maxX) : (0, side.minX)
        return CGRect(x: start, y: 0, width: end - start, height: content.bounds.height)
    }

    /// From where to where across the window the outermost scroll view holding `view` reaches; nil where none does.
    private static func column(of view: NSView) -> Range<CGFloat>? {
        guard let scroll = sequence(first: view, next: \.enclosingScrollView).dropFirst().reversed().first else { return nil }
        let frame = scroll.convert(scroll.bounds, to: nil)
        return frame.minX..<max(frame.maxX, frame.minX)
    }

    /// The view's frame in the window, its y down from the top. A page's scroll view that reaches under the sidebar with
    /// no inset for it lays its content beside the sidebar, but SwiftUI's focusable views in it as though it started
    /// under it: these are moved over as far.
    private static func frame(of view: NSView, beside sidebar: NSView?) -> CGRect {
        var rect = view.convert(view.bounds, to: nil)
        let window = view.window?.contentView?.bounds ?? .zero
        if let sidebar, !view.isDescendant(of: sidebar), let clip = view.superview as? NSClipView, clip.contentInsets.left == 0 {
            let side = sidebar.convert(sidebar.bounds, to: nil)
            let start = clip.convert(clip.bounds, to: nil).minX
            if side.midX < window.midX, start < side.maxX { rect.origin.x += side.maxX - start }
        }
        return CGRect(x: rect.minX, y: window.height - rect.maxY, width: rect.width, height: rect.height)
    }

    /// Scrolls every scroll view that holds the view (a row of cards, then the page) to show it whole with room around it:
    /// its own width to each side and `revealMargin` above and below, as lazy rows make the next card, and the next row,
    /// only once it comes into view, and the arrows reach only what is made.
    private static func reveal(_ view: NSView, in window: NSWindow) {
        guard let content = window.contentView else { return }
        let rect = view.convert(view.bounds, to: nil)
        KeyFocus.shared.reveals += 1
        for scroll in scrollViews(in: content) {
            guard let document = scroll.documentView else { continue }
            let place = document.convert(rect, from: nil)
            guard document.bounds.contains(place) else { continue }
            let room = place.insetBy(dx: -(place.width + revealMargin), dy: -revealMargin)
            document.scrollToVisible(room.intersection(document.bounds))
        }
    }

    /// A card's caption, the gap under it and the next shelf's heading.
    private static let revealMargin: CGFloat = 120

    private static func scrollViews(in view: NSView) -> [NSScrollView] {
        ((view as? NSScrollView).map { [$0] } ?? []) + view.subviews.filter { !$0.isHidden }.flatMap(scrollViews)
    }
}

/// An arrow key without ⌘, ⌃, ⌥ or ⇧.
private enum Arrow {
    case up, down, left, right

    init?(_ event: NSEvent) {
        guard event.modifierFlags.isDisjoint(with: [.command, .control, .option, .shift]) else { return nil }
        switch event.keyCode {
        case 126: self = .up
        case 125: self = .down
        case 123: self = .left
        case 124: self = .right
        default: return nil
        }
    }

    var isSideways: Bool { self == .left || self == .right }

    /// How far `to` is from `from` this way: the distance along the arrow plus twice the distance across it; nil when `to`
    /// isn't this way.
    func distance(from: CGRect, to: CGRect) -> CGFloat? {
        let (along, across): (CGFloat, CGFloat) = switch self {
        case .up: (from.minY - to.maxY, abs(to.midX - from.midX))
        case .down: (to.minY - from.maxY, abs(to.midX - from.midX))
        case .left: (from.minX - to.maxX, abs(to.midY - from.midY))
        case .right: (to.minX - from.maxX, abs(to.midY - from.midY))
        }
        return along > -1 ? max(along, 0) + 2 * across : nil
    }
}
