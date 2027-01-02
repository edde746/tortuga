import AppKit

/// The answer to AppKit's question whether the app may quit: later, once the app's teardown is done.
///
/// AppKit may ask twice in one quit. The windows go as the teardown starts, and with the last one gone AppKit quits the
/// app once more itself (`applicationShouldTerminateAfterLastWindowClosed`); where that meets the first quit as it goes
/// through, AppKit asks again. The reply has been given by then and no second one comes, so the answer is yes at once:
/// a later would leave the app waiting for ever, without a window.
@MainActor
final class QuitTeardown {
    /// The app's teardown (`AppLaunch.shutdown`), set once the window is up; nil again once it is done.
    var shutdown: (() async -> Void)?
    private var running = false

    nonisolated init() {}

    /// Starts the teardown the first time it is asked; `reply` runs once, as the teardown is done.
    func answer(reply: @escaping @MainActor () -> Void) -> NSApplication.TerminateReply {
        guard let shutdown else { return .terminateNow }
        if running { return .terminateLater }
        running = true
        Task {
            await shutdown()
            self.shutdown = nil
            reply()
        }
        return .terminateLater
    }
}
