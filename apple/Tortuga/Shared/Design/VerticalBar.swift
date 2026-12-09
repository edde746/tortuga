import SwiftUI

extension EnvironmentValues {
    /// The side iOS 27.1's vertical bar shows at beside the view, nil without one: the system places one in its window
    /// (`verticalBarEnvironment`, the iPhone Duo's screens) and its presentation keeps it (`verticalBarDisabled`). A
    /// navigation bar's items go in the bar's column there, with the tab bar, which folds the tabs into the selected one
    /// when they don't all fit (25 Oct: Addons' Install, on the cover turned), so a screen's actions go in its header row
    /// (`screenHeader`); and a page's content starts at that side's safe area, without the screen padding
    /// (`screenSides`).
    @Entry var verticalBarEdge: HorizontalEdge?
}

extension View {
    /// While `disabled`, the presentation this view is in (a sheet, a cover; else its window) has no vertical bar, as
    /// where nothing of it goes in the bar: SwiftUI's `toolbarVerticalBehavior`, which the presentation or window
    /// resolves. iOS 27.1 puts the status bar, the back button and the tab bar in a column along one side of the iPhone
    /// Duo's screens and adds the column's width to that side's safe area alone: under a sheet's navigation bar too, and
    /// in a cover that hides the status bar, which left their content off-centre beside an empty strip. Without the bar
    /// the sides' safe areas are the same and the status bar runs along the top, as on an iPhone. For the player's
    /// cover, sheets (`sheetFrame`) and the screens before the app's shell where the user acts (sign-in, the profiles),
    /// whose column would hold the status bar alone. The splash keeps the bar, its column holding the status bar as the
    /// launch screen's does, so the status bar stays in the column from the launch on rather than move to a row along
    /// the top and back as the shell comes.
    @ViewBuilder
    func verticalBarDisabled(_ disabled: Bool = true) -> some View {
        #if os(iOS)
        if #available(iOS 27.1, *) {
            toolbarVerticalBehavior(disabled ? .disabled : .automatic)
                .transformEnvironment(\.verticalBarEdge) { if disabled { $0 = nil } }
        } else {
            self
        }
        #else
        self
        #endif
    }

    /// Sets `verticalBarEdge` for everything below from the window's traits (`UITraitCollection.verticalBarEdge`: set
    /// where the system places the bar), kept as they change (a fold). The window's own, which a presentation turning the
    /// bar off leaves alone: under sign-in or the profiles, which turn it off at the window's root, a view's trait stays
    /// unset for a few frames after the shell's first, which laid the shell out without the bar and then again with it.
    @ViewBuilder
    func verticalBarEnvironment() -> some View {
        #if os(iOS)
        if #available(iOS 27.1, *) {
            modifier(VerticalBarEnvironment())
        } else {
            self
        }
        #else
        self
        #endif
    }

    /// A view that scrolls sideways (a shelf, Home's shortcuts, a folder's tabs, Detail's season chips, the guide's
    /// chips) ends at the safe area beside iOS 27.1's vertical bar (`verticalBarEdge`) and draws nothing past it there:
    /// a scroll view reaches into the safe area along the axis it scrolls, so its content ran on under the bar's column,
    /// its clock and its buttons. At its other sides it draws as before, past its bounds where it doesn't clip its content
    /// (`scrollClipDisabled`: a card's lift and focus ring). Without the bar the view as it is.
    func clearOfVerticalBar() -> some View {
        modifier(ClearOfVerticalBar())
    }
}

/// `clearOfVerticalBar`: the view's frame ends that side's safe area short of the bar's edge (the view inset by the safe
/// area there and laid out over it, so none of it is left inside the view to reach into), its drawing cut there; `room`
/// past its other sides for what it draws outside them.
private struct ClearOfVerticalBar: ViewModifier {
    @Environment(\.verticalBarEdge) private var bar
    @State private var inset: CGFloat = 0

    private let room: CGFloat = 200

    func body(content: Content) -> some View {
        if let bar {
            let edge: Edge.Set = bar == .leading ? .leading : .trailing
            content
                .mask {
                    Rectangle().padding(EdgeInsets(
                        top: -room, leading: bar == .leading ? 0 : -room, bottom: -room, trailing: bar == .trailing ? 0 : -room
                    ))
                }
                .padding(edge, inset)
                .ignoresSafeArea(.container, edges: edge)
                .onGeometryChange(for: CGFloat.self) { proxy in
                    bar == .leading ? proxy.safeAreaInsets.leading : proxy.safeAreaInsets.trailing
                } action: { inset = $0 }
        } else {
            content
        }
    }
}

#if os(iOS)
@available(iOS 27.1, *)
private struct VerticalBarEnvironment: ViewModifier {
    @State private var edge: HorizontalEdge?

    func body(content: Content) -> some View {
        content
            .environment(\.verticalBarEdge, edge)
            .background { VerticalBarEdge(edge: $edge) }
    }
}

/// Reports the side the system places the vertical bar at in the window it is in, nil where it places none.
@available(iOS 27.1, *)
private struct VerticalBarEdge: UIViewRepresentable {
    @Binding var edge: HorizontalEdge?

    func makeUIView(context: Context) -> EdgeView { EdgeView() }

    func updateUIView(_ view: EdgeView, context: Context) {
        view.report = { edge = $0 }
        view.update()
    }

    final class EdgeView: UIView {
        var report: ((HorizontalEdge?) -> Void)?
        private var reported: HorizontalEdge??
        /// The window watched for its traits' changes.
        private var watched: (window: UIWindow, registration: any UITraitChangeRegistration)?

        override init(frame: CGRect) {
            super.init(frame: frame)
            isUserInteractionEnabled = false
        }

        required init?(coder: NSCoder) { nil }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if let watched, watched.window !== window {
                watched.window.unregisterForTraitChanges(watched.registration)
                self.watched = nil
            }
            if let window, watched == nil {
                let registration = window.registerForTraitChanges(UITraitCollection.systemTraitsAffectingVerticalBarEdge) {
                    [weak self] (_: UIWindow, _: UITraitCollection) in self?.update()
                }
                watched = (window, registration)
            }
            update()
        }

        func update() {
            guard let window else { return }
            // The trait's sides are the layout direction's, as SwiftUI's are.
            let edge: HorizontalEdge? = switch window.traitCollection.verticalBarEdge {
            case .leading: .leading
            case .trailing: .trailing
            default: nil
            }
            guard reported != .some(edge), let report else { return }
            reported = edge
            // After the update under way: SwiftUI's state changes in the next one.
            DispatchQueue.main.async { report(edge) }
        }
    }
}
#endif
