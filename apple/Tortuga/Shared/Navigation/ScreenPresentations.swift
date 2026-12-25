import SwiftUI

#if !os(macOS)
import UIKit

/// What is presented over the screens (a sheet, a panel, an alert) as the player opens by itself, a guest's when the
/// host starts a film: the player's cover comes up only once nothing is, a window showing one presentation at a time.
@MainActor
enum ScreenPresentations {
    /// How many forms hold input that closing them would lose (`keepsUnsavedInput`).
    fileprivate static var unsaved = 0

    private static var root: UIViewController? {
        UIApplication.shared.connectedScenes.compactMap { ($0 as? UIWindowScene)?.keyWindow }.first?.rootViewController
    }

    static var isEmpty: Bool { root?.presentedViewController == nil }

    /// Closes what is presented and returns once it has gone. A form with unsaved input stays, with everything over and
    /// under it, until the user closes it.
    static func close() async {
        while !Task.isCancelled, let root, let presented = root.presentedViewController {
            if unsaved == 0, !presented.isBeingPresented, !presented.isBeingDismissed { root.dismiss(animated: true) }
            try? await Task.sleep(for: .milliseconds(100))
        }
    }
}
#endif

extension View {
    /// A form in a sheet, holding input its closing would lose while `unsaved`: the player opening by itself waits for
    /// the user to close it (`ScreenPresentations`). On the Mac the player opens under a sheet.
    func keepsUnsavedInput(_ unsaved: Bool) -> some View {
        #if os(macOS)
        self
        #else
        modifier(UnsavedInput(unsaved: unsaved))
        #endif
    }
}

#if !os(macOS)
private struct UnsavedInput: ViewModifier {
    let unsaved: Bool

    @State private var counted = false

    func body(content: Content) -> some View {
        content
            .onAppear { count(unsaved) }
            .onChange(of: unsaved) { _, unsaved in count(unsaved) }
            .onDisappear { count(false) }
    }

    private func count(_ unsaved: Bool) {
        guard unsaved != counted else { return }
        counted = unsaved
        ScreenPresentations.unsaved += unsaved ? 1 : -1
    }
}
#endif
