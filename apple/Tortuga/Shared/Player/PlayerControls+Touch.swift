import SwiftUI
import TortugaKit

#if os(iOS)
/// The iOS and iPadOS controls (see `PlayerOverlay`). An iPad's pointer resting on them keeps them up
/// (`controlRegion`).
struct TouchControls: View {
    let playback: PlayerModel
    let state: PlayerUiState
    /// The text size asked for: the bottom bar's title and times grow to it.
    let textSize: DynamicTypeSize
    /// An error, a guest's prompt or its search takes the middle (`PlayerOverlay`): no transport, no bottom bar.
    let centreAlone: Bool
    /// Picture in picture runs: close and its button alone, up all along; no menus, transport or bottom bar.
    let pictureInPicture: Bool
    let onControlsTop: (CGFloat) -> Void
    /// The trailing edge of the title lines and the top of the timeline in global coordinates, as they lay out: the
    /// corner goes between the two where it fits (`PlayerOverlay`).
    let onTitleTrailing: (CGFloat) -> Void
    let onTimelineTop: (CGFloat) -> Void
    /// How far the top bar's leading group of buttons reaches from the overlay's leading side, and its trailing group
    /// from the trailing side, as they lay out: the messages at the top go between the two where they fit
    /// (`PlayerOverlay`).
    let onTopRowLeading: (CGFloat) -> Void
    let onTopRowTrailing: (CGFloat) -> Void
    /// The centre transport's frame in global coordinates, as it lays out; nil once it is gone.
    let onTransport: (CGRect?) -> Void
    /// The top of the title lines in global coordinates, as they last laid out: how far the scrim's bottom edge reaches
    /// (`PlayerScrim`).
    @State private var titleTop: CGFloat?

    @Environment(\.verticalSizeClass) private var heightClass
    @Environment(\.cornerHousing) private var housing

    /// An iPhone on its side: the system's menus (options, speed, the tracks) run down from the top bar as far as the
    /// screen goes, over the timeline's capsule, which steps aside while one is open.
    private var menuOverTimeline: Bool {
        heightClass == .compact && state.menu?.isNativeMenu == true
    }

    var body: some View {
        let store = playback.store
        if state.controlsVisible || pictureInPicture {
            ZStack {
                PlayerScrim(titleTop: centreAlone || pictureInPicture ? nil : titleTop)
                VStack(spacing: 0) {
                    HStack(alignment: .top, spacing: 12) {
                        HStack(spacing: 0) {
                            PlayerIconButton(systemImage: "xmark", label: T.shared.nav.player.close, id: "player.back") {
                                store.dispatch(command: PlayerCommandClose.shared)
                            }
                            // Over the error, close alone (`showsPlaybackControls`): nothing to act on but the error.
                            if state.showsPlaybackControls {
                                PictureInPictureButton(pictureInPicture: playback.surface.pictureInPicture)
                            }
                        }
                        .playerGlass(in: Capsule())
                        .onGeometryChange(for: CGFloat?.self) { proxy in
                            proxy.bounds(of: .named(PlayerOverlay.space)).map { proxy.size.width - $0.minX }
                        } action: { if let reach = $0 { onTopRowLeading(reach) } }
                        Spacer(minLength: 0)
                        HStack(alignment: .top, spacing: 12) {
                            if state.showsPlaybackControls && !pictureInPicture {
                                if let indicator = state.watch?.indicator {
                                    PlayerWatchIndicator(indicator: indicator, store: store)
                                        .playerGlass(in: Capsule())
                                }
                                PlayerMenuBar(playback: playback, state: state)
                                    .playerGlass(in: Capsule())
                            }
                        }
                        .onGeometryChange(for: CGFloat?.self) { proxy in
                            proxy.bounds(of: .named(PlayerOverlay.space)).map(\.maxX)
                        } action: { if let reach = $0 { onTopRowTrailing(reach) } }
                    }
                    // The capsules' glass, one row of it.
                    .glassGroup(spacing: 12)
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("player.bar.top")
                    .controlRegion(store)
                    .padding(.leading, housing.topLeading)
                    .padding(.trailing, housing.topTrailing)
                    Spacer(minLength: 0)
                    if !centreAlone && !pictureInPicture {
                        VStack(alignment: .leading, spacing: 10) {
                            VStack(alignment: .leading, spacing: 10) {
                                if let locked = state.watch?.lockLine { PlayerControlsLockedLine(text: locked) }
                                PlayerTitle(state: state)
                            }
                            .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).maxX } action: { onTitleTrailing($0) }
                            .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).minY } action: { titleTop = $0 }
                            // Live without a window: the label where the timeline row starts, the row's height kept.
                            Group {
                                if !state.showsTimeline {
                                    LiveLabel(timeline: playback.timeline, window: false)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .frame(minHeight: 44)
                                } else {
                                    TimelineRow(state: state, timeline: playback.timeline, store: store, seek: playback.config.steps.seekSeconds)
                                        .padding(.horizontal, 18)
                                        .frame(minHeight: 44)
                                        .playerGlass(in: Capsule())
                                        .scrubBubbleGlass()
                                        .opacity(menuOverTimeline ? 0 : 1)
                                        .animation(.easeOut(duration: 0.2), value: menuOverTimeline)
                                }
                            }
                            .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).minY } action: { onTimelineTop($0) }
                        }
                        // The text size asked for, past the overlay's hold (`PlayerOverlay`): the title's lines and the
                        // timeline's times, the times above the timeline where they don't fit beside it (`TimelineRow`).
                        .dynamicTypeSize(textSize)
                        .accessibilityElement(children: .contain)
                        .accessibilityIdentifier("player.bar.bottom")
                        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).minY } action: { onControlsTop($0) }
                        .controlRegion(store)
                        .padding(.leading, housing.bottomLeading)
                        .padding(.trailing, housing.bottomTrailing)
                        // The timeline moves as the video plays: followed while this bar shows it.
                        .task { await playback.timeline.observe() }
                    }
                }
                .padding(.horizontal, PlayerMetrics.edge)
                .padding(.vertical, PlayerMetrics.barInset)
                if !centreAlone && !pictureInPicture {
                    CentreTransport(playback: playback, state: state, onFrame: onTransport)
                        .controlRegion(store)
                }
            }
            // The timeline's preview over the centre transport too.
            .scrubBubble()
            .transition(.opacity)
        }
    }
}

/// A sensor housing in a corner of the screen that the safe area gives as a whole edge: iOS 27.1 gives the camera in a
/// corner of the iPhone Duo's cover, its vertical bar off for the player (`verticalBarDisabled`), as an 82 pt safe area
/// across the top or bottom edge, whichever the corner is on. The bar along that edge stays where it is without the
/// housing (`PlayerScreen`) and keeps clear of it at the corner's side instead, by the corner's width; the other bar
/// doesn't move. Each width is that of a corner (`containerCornerInsets`) reaching as far in as its edge's safe area,
/// zero elsewhere: the rounded corners of an iPad's screen reach less far than its safe area, an iPhone's none.
struct CornerHousing: Equatable {
    var topLeading: CGFloat = 0
    var topTrailing: CGFloat = 0
    var bottomLeading: CGFloat = 0
    var bottomTrailing: CGFloat = 0

    var onBottom: Bool { bottomLeading > 0 || bottomTrailing > 0 }

    init() {}

    init(_ proxy: GeometryProxy) {
        guard #available(iOS 26.0, *) else { return }
        let safeArea = proxy.safeAreaInsets
        let corners = proxy.containerCornerInsets
        func width(_ corner: CGSize, edge: CGFloat) -> CGFloat { edge > 0 && corner.height >= edge ? corner.width : 0 }
        topLeading = width(corners.topLeading, edge: safeArea.top)
        topTrailing = width(corners.topTrailing, edge: safeArea.top)
        bottomLeading = width(corners.bottomLeading, edge: safeArea.bottom)
        bottomTrailing = width(corners.bottomTrailing, edge: safeArea.bottom)
    }
}

extension EnvironmentValues {
    /// The player's corner housing (`CornerHousing`), as `PlayerScreen` last measured it.
    @Entry var cornerHousing = CornerHousing()
}

/// The transport (`PlayerTransport`) in the middle of the video, as the system player has it, each button on its own
/// glass, the episode buttons a size smaller than the seek buttons. While the store loads, the spinner is in
/// play/pause, where it would otherwise sit behind the button.
private struct CentreTransport: View {
    let playback: PlayerModel
    let state: PlayerUiState
    /// The row's frame in global coordinates, as it lays out, nil once it is gone: the up-next card and the messages at
    /// the top keep clear of it.
    let onFrame: (CGRect?) -> Void

    @Environment(\.horizontalSizeClass) private var widthClass
    @Environment(\.verticalSizeClass) private var heightClass

    var body: some View {
        PlayerTransport(playback: playback, state: state, spacing: spacing, loading: state.centre is PlayerCentreLoading)
            // The buttons' glass, one row of it.
            .glassGroup(spacing: spacing)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("player.transport")
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { onFrame($0) }
            .onDisappear { onFrame(nil) }
    }

    /// The system player's 36 pt between three buttons, and between five on an iPad's full screen (regular width and
    /// height); 16 pt between five elsewhere: 336 pt in all, within the 16 pt margins of a 375 pt iPhone in portrait,
    /// and in landscape leaving up next room beside them.
    private var spacing: CGFloat {
        state.episodes == nil || (widthClass == .regular && heightClass == .regular) ? 36 : 16
    }
}
#endif
