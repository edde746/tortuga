import AVFoundation
import MediaAccessibility
import Network
import Observation
import os
import OSLog
import TortugaKit

#if os(tvOS)
import UIKit
#endif

private let log = Logger(subsystem: "com.edde746.tortuga", category: "app")

/// The process's start (the composition root): builds the shared core off the main thread, then the product's account
/// shell, or in DEBUG builds a `--dev` session (`LaunchOptions`).
@MainActor
@Observable
final class AppLaunch {
    enum Phase {
        /// The shared core is being built (the database opens), or a `--dev` session is being set up.
        case starting
        /// The product: the account shell decides the screens.
        case product(RootModel)
        #if DEBUG
        case dev(AppModel)
        #endif
        /// The product couldn't open its database (`StartupFailedException`): the startup failure screen, whose Retry is
        /// `retryStart` and whose Reset data is `resetData`.
        case startFailed(StartupFailure)
        /// The launch can't start (a `--dev` launch's arguments or session): the screen says so in the interface
        /// language (`app.launchFailed`), the log says why.
        case failed
    }

    /// Leaving `.starting` (the session up, or the launch failed) follows the link that arrived meanwhile.
    var phase: Phase = .starting {
        didSet {
            if case .starting = oldValue { followPendingLink() }
        }
    }

    /// The product's start, for the splash: begun once the launch has read its options, before the bootstrap; nil
    /// before then and for a `--dev` session.
    private(set) var startup: StoreObserver<StartupUiState>?

    @ObservationIgnored private var boot: AppBootstrap?
    /// The network's path: the shared core hears whether it's up and metered (`AppGraph.network`).
    @ObservationIgnored private let network = NWPathMonitor()
    /// A link the system handed the app while the core was starting: followed once the session is up.
    @ObservationIgnored private var pendingLink: String?
    /// Whether the scene is in the foreground, for the core that is still starting when the first phase arrives.
    @ObservationIgnored private var inForeground = false
    #if os(tvOS)
    /// The background task `settleAway` runs in.
    @ObservationIgnored private var saving = UIBackgroundTaskIdentifier.invalid
    #endif
    #if os(macOS)
    /// Whether the window can be seen, whichever app is frontmost, for the core that is still starting; nil before the
    /// first report.
    @ObservationIgnored private var windowVisible: Bool?
    #endif

    init() {
        // The shared core's log lines go to the unified log from the start, before the core exists.
        Log.shared.sink = UnifiedLogSink()
        // The system's settings the shared code follows, before anything reads them (`SystemInputs`): the user's
        // preferred languages, the interface's until the profile chooses one (the app's own first where the system's
        // per-app language setting is used); the Region setting, which streams' country lists are checked against and
        // a per-app language leaves as it is, and which dates, times and numbers follow with the 24-Hour Time switch;
        // the caption and audio-description settings, for the track choice; the caption style, for the subtitles' look.
        let media = Self.mediaAccessibility()
        let formats = Self.formats()
        SystemInputs.shared.report(
            languages: Locale.preferredLanguages,
            region: Locale.current.region?.identifier,
            captions: media.captions,
            audioDescriptions: media.audioDescriptions,
            formatRegion: formats.region,
            hours24: formats.hours24
        )
        SystemMediaAccessibility.shared.reportCaptionStyle(style: Self.captionStyle())
        followMediaAccessibility()
        _ = NotificationCenter.default.addObserver(forName: NSLocale.currentLocaleDidChangeNotification, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated {
                let formats = Self.formats()
                InterfaceLocale.shared.setSystemFormats(region: formats.region, hours24: formats.hours24)
            }
        }
        Task { await start() }
    }

    /// The region whose formats the system uses, and whether its clock has 24 hours: its hour pattern then has no day
    /// period (`a`, or `B` as in Traditional Chinese).
    private static func formats() -> (region: String?, hours24: KotlinBoolean) {
        let hour = DateFormatter.dateFormat(fromTemplate: "j", options: 0, locale: .current) ?? ""
        return (Locale.current.region?.identifier, KotlinBoolean(bool: !hour.contains("a") && !hour.contains("B")))
    }

    /// The caption, audio-description and caption style settings again whenever MediaAccessibility says one changed.
    private func followMediaAccessibility() {
        for name in [kMACaptionAppearanceSettingsChangedNotification, kMAAudibleMediaSettingsChangedNotification] {
            _ = NotificationCenter.default.addObserver(forName: Notification.Name(name as String), object: nil, queue: .main) { _ in
                MainActor.assumeIsolated {
                    let media = Self.mediaAccessibility()
                    SystemMediaAccessibility.shared.report(captions: media.captions, audioDescriptions: media.audioDescriptions)
                    SystemMediaAccessibility.shared.reportCaptionStyle(style: Self.captionStyle())
                }
            }
        }
    }

    /// Closed Captions + SDH is the `alwaysOn` display type; Audio Descriptions puts "describes video" among the
    /// preferred characteristics of audible media.
    private static func mediaAccessibility() -> (captions: Bool, audioDescriptions: Bool) {
        let audible = MAAudibleMediaCopyPreferredCharacteristics().takeRetainedValue() as? [String] ?? []
        return (
            MACaptionAppearanceGetDisplayType(.user) == .alwaysOn,
            audible.contains(AVMediaCharacteristic.describesVideoForAccessibility.rawValue)
        )
    }

    /// The Subtitles & Captioning style: its text size, its text and background colours at their opacities, and its
    /// edge. Raised, depressed and drop shadow edges draw as a shadow; the style has no edge colour. The font isn't
    /// followed: the subtitles keep the player's own.
    private static func captionStyle() -> SystemCaptionStyle {
        let edge: CaptionEdge? = switch MACaptionAppearanceGetTextEdgeStyle(.user, nil) {
        case .none: CaptionEdge.none
        case .uniform: CaptionEdge.outline
        case .raised, .depressed, .dropShadow: CaptionEdge.shadow
        default: nil
        }
        return SystemCaptionStyle(
            textScale: Double(MACaptionAppearanceGetRelativeCharacterSize(.user, nil)),
            textColor: argb(
                MACaptionAppearanceCopyForegroundColor(.user, nil).takeRetainedValue(),
                opacity: MACaptionAppearanceGetForegroundOpacity(.user, nil)
            ),
            backgroundColor: argb(
                MACaptionAppearanceCopyBackgroundColor(.user, nil).takeRetainedValue(),
                opacity: MACaptionAppearanceGetBackgroundOpacity(.user, nil)
            ),
            edge: edge,
            edgeColor: nil
        )
    }

    /// `color` in sRGB at `opacity` as ARGB, alpha in the top byte; nil for a colour sRGB can't hold.
    private static func argb(_ color: CGColor, opacity: CGFloat) -> KotlinInt? {
        guard let sRGB = CGColorSpace(name: CGColorSpace.sRGB),
              let converted = color.converted(to: sRGB, intent: .defaultIntent, options: nil),
              let parts = converted.components, parts.count >= 3 else { return nil }
        func byte(_ value: CGFloat) -> UInt32 { UInt32((min(max(value, 0), 1) * 255).rounded()) }
        let value = byte(opacity * converted.alpha) << 24 | byte(parts[0]) << 16 | byte(parts[1]) << 8 | byte(parts[2])
        return KotlinInt(int: Int32(bitPattern: value))
    }

    /// The app came to the foreground: sync, and the trackers' queued writes, catch up.
    func onForeground() {
        inForeground = true
        boot?.onForeground()
    }

    /// The app went to the background (or, on the Mac, another app is frontmost): sync stops its periodic pulls, and on
    /// iPhone and iPad the next downloads go to the system before it suspends the app.
    func onBackground() {
        inForeground = false
        boot?.onBackground()
        #if os(iOS)
        DownloadHandOver.hold()
        #elseif os(tvOS)
        settleAway()
        #endif
    }

    #if os(tvOS)
    /// Off the screen the system suspends the app, and may end it unasked: what the playback owes as `ApplePlayback`
    /// pauses it (its progress, sync's push, the trackers' reports) goes out first, in the time of a background task.
    private func settleAway() {
        if saving == .invalid {
            saving = UIApplication.shared.beginBackgroundTask(withName: "Saving the playback") { [weak self] in self?.endSaving() }
        }
        Task {
            do {
                switch phase {
                case .product(let root):
                    try await Self.settleAway(UncheckedBox(root.root))
                #if DEBUG
                case .dev(let app):
                    try await Self.settleAway(UncheckedBox(app.session))
                #endif
                case .starting, .startFailed, .failed:
                    break
                }
            } catch {
                log.error("Saving the playback off the screen failed: \(error.localizedDescription)")
            }
            endSaving()
        }
    }

    private func endSaving() {
        guard saving != .invalid else { return }
        UIApplication.shared.endBackgroundTask(saving)
        saving = .invalid
    }

    nonisolated private static func settleAway(_ root: UncheckedBox<RootSession>) async throws {
        try await root.value.settleAway()
    }

    #if DEBUG
    nonisolated private static func settleAway(_ app: UncheckedBox<AppSession>) async throws {
        try await app.value.settleAway()
    }
    #endif
    #endif

    #if os(macOS)
    /// The window can be seen, or no longer can (minimized, hidden, covered whole), whichever app is frontmost and whether
    /// or not the app is active: watch together's player follows the room while it can.
    func onWindowVisibleChanged(_ visible: Bool) {
        windowVisible = visible
        boot?.onWindowVisibleChanged(visible: visible)
    }
    #endif

    /// A quit: what it owes first, the playback's last progress and the trackers' stop, each bounded
    /// (`RootSession.shutdown`, `AppSession.shutdown`, which run on the main thread), then the running app closes.
    func shutdown() async {
        do {
            switch phase {
            case .product(let root):
                try await Self.shutdown(UncheckedBox(root.root))
            #if DEBUG
            case .dev(let app):
                try await Self.shutdown(UncheckedBox(app.session))
            #endif
            case .starting, .startFailed, .failed:
                break
            }
        } catch {
            log.error("The quit's teardown failed: \(error.localizedDescription)")
        }
    }

    nonisolated private static func shutdown(_ root: UncheckedBox<RootSession>) async throws {
        try await root.value.shutdown()
    }

    #if DEBUG
    nonisolated private static func shutdown(_ app: UncheckedBox<AppSession>) async throws {
        try await app.value.shutdown()
    }
    #endif

    #if !os(macOS)
    /// The system ends the process (`UIApplication.willTerminateNotification`: the app swiped away while it ran, playing
    /// in the background for one): `shutdown`, with the main run loop turning for it in slices, since the process ends
    /// as this returns. The system allows about five seconds; this waits four at most.
    func onTerminate() {
        let done = TerminateDone()
        Task { @MainActor in
            await shutdown()
            done.value = true
        }
        let deadline = Date(timeIntervalSinceNow: 4)
        while !done.value, Date() < deadline {
            RunLoop.main.run(mode: .default, before: min(deadline, Date(timeIntervalSinceNow: 0.05)))
        }
    }
    #endif

    /// Follows a link the system handed the app (a watch-together invite, `tortuga://watch?code=…&relay=…`, or a
    /// `stremio:` link: an addon's install, a title, a catalog): the product's account shell takes it
    /// (`RootSession.openUrl`, which keeps it until a profile runs); while the core starts, it waits. In DEBUG builds a
    /// dev session's app follows it at once (`AppModel.followDevLink`).
    func openLink(_ url: String) {
        switch phase {
        case .product(let root):
            root.root.openUrl(url: url)
        #if DEBUG
        case .dev(let app): app.followDevLink(url)
        #endif
        case .starting, .startFailed:
            pendingLink = url
        case .failed:
            break
        }
    }

    /// The link that arrived while the core was starting, now that the session is up.
    private func followPendingLink() {
        guard let link = pendingLink else { return }
        pendingLink = nil
        openLink(link)
    }

    private func start() async {
        let options: LaunchOptions
        do {
            options = try LaunchOptions.current()
        } catch {
            return fail(error.message)
        }
        #if DEBUG
        if let dev = options.dev, dev.dev { return await startDev(dev) }
        #endif
        let version = ApplePlatform.appVersion
        let device = UncheckedBox(ApplePlatform.device)
        // The product's start begins before the core, so the splash can name its steps.
        let startup = Startup(slowStartMillis: options.devSlowStartMillis)
        self.startup = StoreObserver(startup.state)
        let productStart = UncheckedBox(startup)
        let caches = Self.caches.path(percentEncoded: false)
        // A Debug build's core ends the app when one of its coroutines throws; a release build's reports it and runs on.
        #if DEBUG
        let development = true
        #else
        let development = false
        #endif
        // The graph opens the database: off the main thread. One it can't open is the startup failure screen.
        let boot: AppBootstrap
        do {
            boot = try await Task.detached(priority: .userInitiated) {
                UncheckedBox(try AppBootstrap.companion.product(
                    database: DatabaseFactory(),
                    secrets: KeychainSecretStore(),
                    flavor: .apple,
                    appVersion: version,
                    device: device.value,
                    cacheDirectory: caches,
                    startup: productStart.value,
                    development: development
                ))
            }.value.value
        } catch {
            // The only exception the product declares (`@Throws`); any other ends the process.
            let failure = ((error as NSError).userInfo["KotlinException"] as! StartupFailedException).failure
            log.error("the start failed: \(failure.error, privacy: .public)")
            phase = .startFailed(failure)
            return
        }
        // Crash reports to this build's endpoint (a release build's; others have none) while this device's switch is on.
        attach(boot, crashReports: boot.crashReports(
            dsn: BuildCrashReportConfig.shared.config.dsn, environment: CrashReports.companion.PRODUCTION
        ))
        guard let account = boot.account, let sync = boot.sync else {
            return fail("the product's graph has no account")
        }
        phase = .product(RootModel(
            boot: boot, account: account, sync: sync, platform: AppleAppPlatform(), signInServer: options.devSignInServer, startup: startup
        ))
    }

    /// The startup failure screen's Retry: the product, if one was built (its gate couldn't open the database), closes,
    /// and the start runs again behind the splash; a link that came meanwhile waits for it.
    func retryStart() {
        if case .product(let root) = phase { root.root.close() }
        boot?.close()
        boot = nil
        phase = .starting
        Task { await start() }
    }

    /// The startup failure screen's Reset data, once the user confirmed it: the product closes, the database is set aside
    /// (`AppBootstrap.resetData`; a failure throws, and the screen says so), and the start runs again (`retryStart`).
    func resetData() async throws {
        if case .product(let root) = phase { root.root.close() }
        boot?.close()
        boot = nil
        try await Task.detached { try AppBootstrap.companion.resetData(database: DatabaseFactory()) }.value
        retryStart()
    }

    /// Files the app can download again (the trackers' anime datasets): the Caches directory, on the Mac (whose Caches
    /// every app shares) the app's own folder there.
    static var caches: URL {
        var url = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(filePath: NSTemporaryDirectory(), directoryHint: .isDirectory)
        #if os(macOS)
        url.append(path: Bundle.main.bundleIdentifier ?? "com.edde746.tortuga", directoryHint: .isDirectory)
        #endif
        return url
    }

    /// The built core, product or dev: it hears the scene's state so far and the network, offline downloads start, and
    /// `crashReports` (the launch's endpoint) follow this device's switch.
    func attach(_ boot: AppBootstrap, crashReports: CrashReports) {
        self.boot = boot
        if inForeground { boot.onForeground() }
        #if os(macOS)
        if let windowVisible { boot.onWindowVisibleChanged(visible: windowVisible) }
        #endif
        #if !os(tvOS)
        // Offline downloads (none on Apple TV), product and dev alike: the queue picks up where the last process left it,
        // the background session's transfers reattached (the session itself exists since the app finished launching).
        // A dev session's core has no account.
        let platform = boot.account == nil ? AppleDownloadPlatform(folder: "Dev Downloads") : AppleDownloadPlatform()
        let downloads = boot.graph.installDownloads(platform: platform)
        #if os(iOS)
        DownloadHandOver.downloads = downloads
        #endif
        #endif
        watchNetwork()
        Task { await CrashReporting.follow(crashReports) }
    }

    /// Tells the shared core how the network is (online, and whether the path is expensive or constrained) as it changes:
    /// the core the launch has now, so a start that runs again keeps the one monitor.
    private func watchNetwork() {
        guard network.pathUpdateHandler == nil else { return }
        network.pathUpdateHandler = { [weak self] path in
            let satisfied = path.status == .satisfied
            let metered = path.isExpensive || path.isConstrained
            Task { @MainActor in
                self?.boot?.onNetworkChanged(online: satisfied, metered: metered)
            }
        }
        network.start(queue: .main)
    }

    /// The launch can't start: `reason` (English, a developer's text) goes to the log alone.
    func fail(_ reason: String) {
        log.error("launch failed: \(reason, privacy: .public)")
        phase = .failed
    }
}

/// The shared core's log (`Log`) in the unified log beside the app's own lines: subsystem com.edde746.tortuga, the
/// shared tag (`SyncEngine`) as the category. Info goes in as notice, the level the system keeps (as the app's own
/// lines), where `log show` and a sysdiagnose find it. The shared `Redactor` has already taken the secrets out, so the
/// text is public.
private final class UnifiedLogSink: NSObject, LogSink {
    private let loggers = OSAllocatedUnfairLock(initialState: [String: Logger]())

    func write(level: Log.Level, tag: String, message: String, error: String?) {
        let logger = loggers.withLock { loggers in
            if let logger = loggers[tag] { return logger }
            let logger = Logger(subsystem: "com.edde746.tortuga", category: tag)
            loggers[tag] = logger
            return logger
        }
        let text = error.map { "\(message)\n\($0)" } ?? message
        switch level {
        case .debug: logger.debug("\(text, privacy: .public)")
        case .info: logger.notice("\(text, privacy: .public)")
        case .warn: logger.warning("\(text, privacy: .public)")
        default: logger.error("\(text, privacy: .public)")
        }
    }
}

#if !os(macOS)
/// Whether the teardown `AppLaunch.onTerminate` waits for is done; set and read on the main thread.
@MainActor
private final class TerminateDone {
    var value = false
}
#endif
