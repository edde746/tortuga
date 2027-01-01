#if os(tvOS)
import SwiftUI

/// Debug builds started with `-holdPages <seconds>` (UserDefaults' argument domain): the tabs' pages take no input for
/// that long from the first one's appearance, while the tab bar does, as an Apple TV can hold a tab view's pages as an
/// app starts. The tvOS 26.5 simulator doesn't by itself.
struct HeldPages: ViewModifier {
    /// When the pages take input: nil without the launch argument.
    private static let end: ContinuousClock.Instant? = {
        let seconds = UserDefaults.standard.double(forKey: "holdPages")
        return seconds > 0 ? .now + .seconds(seconds) : nil
    }()

    @State private var held = Self.end.map { .now < $0 } ?? false

    func body(content: Content) -> some View {
        content
            .disabled(held)
            .task {
                guard held, let end = Self.end else { return }
                do { try await Task.sleep(until: end, clock: .continuous) } catch { return }
                held = false
            }
    }
}
#endif
