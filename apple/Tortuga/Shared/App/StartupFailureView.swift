import SwiftUI
import TortugaKit

/// The start failed (`StartupFailure`): what failed, Retry (`onRetry`, which starts again) and, on iPhone, iPad and Mac,
/// Copy details (`StartupFailure.details`, for a bug report; an Apple TV has nowhere to paste them). When the saved data
/// is what failed (`fault`) the screen says so and what a reset removes, and offers Reset data, which asks first: before
/// Retry and focused for data the app can't read, after it for data a later version wrote (updating the app opens it).
/// `onReset` resets the data and starts again; a reset that fails says so here.
///
/// Accessibility identifiers, the Compose UI's probe names: `startup.failure`, `startup.retry`, `startup.reset`,
/// `startup.resetConfirm`, `startup.resetCancel`, `startup.copy`.
struct StartupFailureView: View {
    let failure: StartupFailure
    let onRetry: () -> Void
    let onReset: () async throws -> Void

    private enum Focus { case retry, reset }

    /// What a reset removes: with the list of downloads their files too, but on Apple TV, which has none.
    private var explanation: String {
        #if os(tvOS)
        T.shared.app.startupFailure.resetExplanation
        #else
        T.shared.app.startupFailure.resetExplanationDownloads
        #endif
    }

    @FocusState private var focus: Focus?
    @State private var confirming: Confirmation?
    @State private var resetting = false
    @State private var resetFailed = false
    @Environment(\.tortugaDimens) private var dimens

    var body: some View {
        // The whole text shows: taller than the screen, it scrolls (on tvOS with the focus, down to the buttons).
        GeometryReader { screen in
            ScrollView {
                content
                    .frame(maxWidth: 560)
                    .padding(dimens.screenPadding)
                    .frame(maxWidth: .infinity, minHeight: screen.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .background(Palette.background)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("startup.failure")
        .onAppear { focus = failure.fault == .unreadable ? .reset : .retry }
        .confirmation(confirming, onConfirm: reset, onCancel: { confirming = nil })
    }

    private var content: some View {
        VStack(spacing: 12) {
            Image(systemName: "exclamationmark.circle")
                .font(.system(size: 44))
                .foregroundStyle(Palette.onSurfaceVariant)
                .accessibilityHidden(true)
            Text(title)
                .font(.title2.weight(.semibold))
                .multilineTextAlignment(.center)
                .accessibilityAddTraits(.isHeader)
            Text(message)
                .font(.body)
                .foregroundStyle(Palette.onSurfaceVariant)
                .multilineTextAlignment(.center)
            if failure.fault != nil {
                Text(explanation)
                    .font(.callout)
                    .foregroundStyle(Palette.onSurfaceVariant)
                    .multilineTextAlignment(.center)
            }
            Text(failure.error)
                .font(.caption.monospaced())
                .foregroundStyle(Palette.onSurfaceVariant)
                .multilineTextAlignment(.center)
            VStack(spacing: 12) {
                if failure.fault == .unreadable { resetButton(.primary) }
                ActionButton(
                    title: T.shared.nav.retry,
                    id: "startup.retry",
                    prominence: failure.fault == .unreadable ? .secondary : .primary,
                    systemImage: "arrow.clockwise",
                    enabled: !resetting,
                    action: onRetry
                )
                .focused($focus, equals: .retry)
                if failure.fault == .newer { resetButton(.secondary) }
                #if !os(tvOS)
                ActionButton(title: T.shared.app.startupFailure.copyDetails, id: "startup.copy", systemImage: "doc.on.doc") {
                    Pasteboard.copy(failure.details)
                }
                #endif
            }
            .padding(.top, 8)
            if resetFailed { ErrorLine(text: T.shared.app.startupFailure.resetFailed) }
        }
    }

    private var title: String {
        switch failure.fault {
        case .unreadable: T.shared.app.startupFailure.unreadableTitle
        case .newer: T.shared.app.startupFailure.newerTitle
        default: T.shared.app.startupFailure.failedTitle
        }
    }

    private var message: String {
        switch failure.fault {
        case .unreadable: T.shared.app.startupFailure.unreadableBody
        case .newer: T.shared.app.startupFailure.newerBody
        default: T.shared.app.startupFailure.failedBody
        }
    }

    private func resetButton(_ prominence: ButtonProminence) -> some View {
        ActionButton(title: T.shared.app.startupFailure.reset, id: "startup.reset", prominence: prominence, systemImage: "trash", enabled: !resetting) {
            confirming = Confirmation(
                title: T.shared.app.startupFailure.resetConfirm,
                message: explanation,
                confirmLabel: T.shared.app.startupFailure.reset,
                cancelLabel: T.shared.app.startupFailure.cancel,
                confirmId: "startup.resetConfirm",
                cancelId: "startup.resetCancel"
            )
        }
        .focused($focus, equals: .reset)
    }

    /// The confirmed reset: `onReset` starts the app again; a failure is said here.
    private func reset() {
        confirming = nil
        resetting = true
        resetFailed = false
        Task {
            defer { resetting = false }
            do {
                try await onReset()
            } catch {
                resetFailed = true
            }
        }
    }
}
