#if os(macOS)
import AppKit
#endif
import Foundation
import Sentry
import TortugaKit

/// Crash reports to Sentry. The SDK runs while the shared gate has a DSN (`CrashReports.active`: this device's setting
/// is on, and the release build, or a dev session's setting, has one) and is closed while it has none. Closing removes
/// its crash handler too, so a crash while the setting is off leaves no report on disk for a later launch to send.
///
/// Kotlin exceptions nothing caught reach the same crash handler: the shared hook (`UncaughtKotlinExceptions.record`)
/// hands each over as an Objective-C exception whose return addresses are the Kotlin throw site's, and the handler
/// records it as it records an uncaught Objective-C exception, before Kotlin/Native ends the process. The report is
/// sent at the next launch with the setting on, its Kotlin frames symbolicated from the app's dSYM (TortugaKit is
/// linked into the app's binary).
///
/// The Kotlin exceptions the app survived (`CrashReports.failures`: a coroutine of the product that threw, which the
/// shared failure boundary logged and the app ran on after) go out at once as error events, their stacks the Kotlin
/// throw site's, symbolicated as a crash's.
///
/// Every event is scrubbed before it leaves (`scrubbed`): no user, no device id, no request, and every free text and
/// path through the shared `CrashReports.scrub` (addon and stream URLs keep only their origin, keys and ids go, the home
/// folder becomes `~`).
enum CrashReporting {
    /// Follows the gate for the rest of the process.
    @MainActor
    static func follow(_ crashReports: CrashReports) async {
        let gate = UncheckedBox(crashReports)
        #if os(macOS)
        pauseHangReportsInModalLoops()
        #endif
        Task { for await failure in gate.value.failures { report(failure) } }
        for await dsn in crashReports.active {
            if SentrySDK.isEnabled { SentrySDK.close() }
            if let dsn { start(dsn: dsn, crashReports: gate) }
        }
    }

    @MainActor
    private static func start(dsn: String, crashReports: UncheckedBox<CrashReports>) {
        SentrySDK.start { options in configure(options, dsn: dsn, crashReports: crashReports) }
        recordKotlinCrashes()
    }

    #if os(macOS)
    /// A modal loop ran, and hang reports are still to resume after it.
    @MainActor private static var resumePending = false

    /// No hang is reported while the main thread waits for the user in a modal run loop (an alert's or a file panel's
    /// `runModal`; Sparkle's alerts, "You're up to date!" among them). The hang tracker times a block it posts to the
    /// main queue, and a modal loop started from a block of that queue, as Sparkle starts its alerts, leaves the queue
    /// undrained however idle it is: every such modal left open past 2 s was reported as a hang. Every modal loop runs
    /// the main run loop in the modal panel mode, so reports pause each time it enters that mode. They resume once the
    /// loop is over, which the main run loop's next pass in its default mode tells, and the main queue has drained, the
    /// tracker's waiting blocks first. A hang inside a modal loop goes unreported; every other still is.
    ///
    /// Nothing is posted to the main queue before that. A modal loop enters and leaves its mode once for each event or
    /// block it handles, so a block posted as it leaves would start the next pass, which posts the next: the loop would
    /// never rest, at 100 % of a core for as long as an alert is open or a quit waits for the app's teardown.
    @MainActor
    private static func pauseHangReportsInModalLoops() {
        let observer = CFRunLoopObserverCreateWithHandler(nil, CFRunLoopActivity.entry.rawValue, true, 0) { _, _ in
            MainActor.assumeIsolated {
                SentrySDK.pauseAppHangTracking()
                guard !resumePending else { return }
                resumePending = true
                CFRunLoopPerformBlock(CFRunLoopGetMain(), CFRunLoopMode.defaultMode.rawValue) {
                    DispatchQueue.main.async {
                        MainActor.assumeIsolated {
                            resumePending = false
                            SentrySDK.resumeAppHangTracking()
                        }
                    }
                }
            }
        }
        CFRunLoopAddObserver(CFRunLoopGetMain(), observer, CFRunLoopMode(RunLoop.Mode.modalPanel.rawValue as CFString))
    }
    #endif

    /// Off the main actor: Sentry calls `beforeSend` on its own queues.
    nonisolated private static func configure(_ options: Options, dsn: String, crashReports: UncheckedBox<CrashReports>) {
        let gate = crashReports.value
        options.dsn = dsn
        options.releaseName = gate.releaseName
        options.environment = gate.environment
        options.dist = gate.distribution
        options.sendDefaultPii = false
        // Crashes, app hangs and the Kotlin exceptions the app survived only: no sessions, request breadcrumbs, failed
        // requests or client reports (tracing is off without a sample rate).
        options.enableAutoSessionTracking = false
        options.enableNetworkBreadcrumbs = false
        options.enableCaptureFailedRequests = false
        options.sendClientReports = false
        #if DEBUG
        // A Debug build's main thread stalls under the debugger and the UI tests: hangs are a release build's to report.
        options.enableAppHangTracking = false
        #endif
        let home = NSHomeDirectory()
        options.beforeSend = { event in
            // The setting turned off after the event was made: nothing leaves.
            guard crashReports.value.active.value != nil else { return nil }
            return scrubbed(event, home: home)
        }
    }

    /// Each Kotlin exception nothing caught goes to the uncaught exception handler, the crash handler's while the SDK
    /// runs, with the Kotlin throw site's return addresses as its stack.
    nonisolated private static func recordKotlinCrashes() {
        UncaughtKotlinExceptions.shared.record { uncaught in
            NSGetUncaughtExceptionHandler()?(KotlinException(uncaught))
        }
    }

    /// A Kotlin exception the app survived, as an error event whose stack is the Kotlin throw site's (oldest frame
    /// first, as Sentry orders them); the SDK drops it while it isn't running.
    nonisolated private static func report(_ failure: KotlinThrowable) {
        let report = KotlinExceptionReport.companion.of(throwable: failure)
        let frames = report.returnAddresses.reversed().map { address in
            let frame = Frame()
            frame.instructionAddress = String(format: "0x%016llx", UInt64(bitPattern: address.int64Value))
            return frame
        }
        let stacktrace = SentryStacktrace(frames: frames, registers: [:])
        let thread = SentryThread(threadId: NSNumber(value: 0))
        thread.stacktrace = stacktrace
        thread.current = NSNumber(value: true)
        let mechanism = Mechanism(type: "coroutine")
        mechanism.handled = NSNumber(value: true)
        let exception = Exception(value: report.reason, type: report.name)
        exception.mechanism = mechanism
        exception.stacktrace = stacktrace
        exception.threadId = thread.threadId
        let event = Event(level: .error)
        event.exceptions = [exception]
        // The thread names the binary images the frames are in, so the event carries them for symbolication.
        event.threads = [thread]
        SentrySDK.capture(event: event)
    }

    /// The event as it may leave the device.
    nonisolated static func scrubbed(_ event: Event, home: String) -> Event {
        func scrub(_ text: String) -> String { CrashReports.companion.scrub(text: text, home: home) }
        event.user = nil
        event.serverName = nil
        event.request = nil
        if let message = event.message {
            let clean = SentryMessage(formatted: scrub(message.formatted))
            clean.message = message.message.map(scrub)
            clean.params = message.params?.map(scrub)
            event.message = clean
        }
        for exception in event.exceptions ?? [] {
            exception.value = exception.value.map(scrub)
            exception.mechanism?.desc = exception.mechanism?.desc.map(scrub)
            scrubFrames(exception.stacktrace, scrub)
        }
        for thread in event.threads ?? [] {
            thread.name = thread.name.map(scrub)
            scrubFrames(thread.stacktrace, scrub)
        }
        scrubFrames(event.stacktrace, scrub)
        for image in event.debugMeta ?? [] {
            image.codeFile = image.codeFile.map(scrub)
        }
        for breadcrumb in event.breadcrumbs ?? [] {
            breadcrumb.message = breadcrumb.message.map(scrub)
            for (key, value) in breadcrumb.data ?? [:] {
                if let text = value as? String { breadcrumb.setData(value: scrub(text), key: key) }
            }
            if breadcrumb.type?.hasPrefix("http") == true || breadcrumb.category.hasPrefix("http") {
                for key in ["url", "http.query", "http.fragment"] { breadcrumb.setData(value: nil, key: key) }
            }
        }
        event.tags = event.tags?.mapValues(scrub)
        event.extra = event.extra?.mapValues { ($0 as? String).map(scrub) ?? $0 }
        // The trace context's description and data (which may name the thread).
        if var trace = event.context?["trace"] {
            trace["description"] = (trace["description"] as? String).map(scrub)
            trace["data"] = (trace["data"] as? [String: Any])?.mapValues { ($0 as? String).map(scrub) ?? $0 }
            event.context?["trace"] = trace
        }
        // A hash of the device's id and the app's, the device's id and its name.
        event.context?["app"]?["device_app_hash"] = nil
        event.context?["device"]?["id"] = nil
        event.context?["device"]?["name"] = nil
        return event
    }

    nonisolated private static func scrubFrames(_ stacktrace: SentryStacktrace?, _ scrub: (String) -> String) {
        for frame in stacktrace?.frames ?? [] {
            frame.package = frame.package.map(scrub)
            frame.fileName = frame.fileName.map(scrub)
        }
    }
}

/// A Kotlin exception nothing caught, as the uncaught exception handler takes it: the Kotlin class as its name, the
/// message (and causes) as its reason, and the Kotlin throw site's return addresses as its stack, which the crash
/// handler records instead of the current thread's.
private final class KotlinException: NSException, @unchecked Sendable {
    private let addresses: [NSNumber]

    init(_ uncaught: KotlinExceptionReport) {
        addresses = uncaught.returnAddresses.map { NSNumber(value: UInt64(bitPattern: $0.int64Value)) }
        super.init(name: NSExceptionName(uncaught.name), reason: uncaught.reason, userInfo: nil)
    }

    required init?(coder: NSCoder) { nil }

    override var callStackReturnAddresses: [NSNumber] { addresses }
}
