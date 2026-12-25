package com.edde746.tortuga.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.ui.adaptive.LocalWindowLayout
import com.edde746.tortuga.ui.adaptive.WidthClass
import com.edde746.tortuga.ui.adaptive.WindowLayout
import com.edde746.tortuga.ui.probe.layoutProbe
import com.edde746.tortuga.ui.theme.ColorsTheme
import com.edde746.tortuga.ui.theme.OnVideoTheme
import com.edde746.tortuga.ui.theme.TortugaColors
import com.edde746.tortuga.ui.theme.TvSafeVertical
import com.edde746.tortuga.ui.theme.contentDirection
import dev.edde746.focus.FocusHostBox
import dev.edde746.focus.FocusLayer
import dev.edde746.focus.focusEntry
import dev.edde746.focus.rememberFocusLayerState
import kotlinx.coroutines.launch

/**
 * Where dialogs ([ModalOverlay]) and sheets ([TortugaSheet]) are drawn: over the whole app (the navigation too), in the
 * app's own window, so the harness's probes and the TV's focus stay in one place. Lines that show whatever covers the
 * screens ([TopOverlay]) are drawn over them.
 */
internal class OverlayHost {
    val entries = mutableStateListOf<@Composable () -> Unit>()

    /** The [TopOverlay]s, drawn over [entries], newest on top. */
    val tops = mutableStateListOf<@Composable () -> Unit>()
}

internal val LocalOverlayHost = staticCompositionLocalOf<OverlayHost?> { null }

/**
 * [content] with its dialogs and sheets drawn over all of it, newest on top, and the [TopOverlay]s over those. Placed
 * once around the app ([com.edde746.tortuga.ui.app.TortugaFrame]). Each dialog and sheet is a modal [FocusLayer], which
 * keeps focus while it is the newest and gives it back as it closes to the control that had it, or, when that control is
 * gone, to the one nearest its place on its screen, never to the navigation; a screen reader reaches nothing under it.
 * Each [TopOverlay] is a layer that owns focus only while it has it. The content and the overlays share the window's
 * Back key press ([LocalBackPress]) and know the press key held down ([LocalHeldSelect]); on the desktop the mouse's
 * back button is Back as well ([mouseBack]).
 */
@Composable
internal fun OverlayHostBox(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val host = remember { OverlayHost() }
    val backPress = remember { BackPress() }
    val heldSelect = remember { HeldSelect() }
    CompositionLocalProvider(LocalOverlayHost provides host, LocalBackPress provides backPress, LocalHeldSelect provides heldSelect) {
        FocusHostBox(
            modifier.onPreviewKeyEvent(heldSelect::watch).mouseBack(),
            overlays = {
                for (entry in host.entries) key(entry) { entry() }
                for (top in host.tops) key(top) { top() }
            },
            content = content,
        )
    }
}

/**
 * On the desktop, the mouse's back button is the system's back ([SystemBackHandler]: the open dialog or sheet first,
 * else the screen), once per press, wherever the pointer is: heard before anything under the pointer takes the press.
 * Android turns the button into its own Back, and TV has no mouse.
 */
@Composable
private fun Modifier.mouseBack(): Modifier {
    if (LocalWindowLayout.current.formFactor != FormFactor.DESKTOP) return this
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher ?: return this
    val input = remember(dispatcher) { DirectNavigationEventInput() }
    DisposableEffect(dispatcher, input) {
        dispatcher.addInput(input)
        onDispose { dispatcher.removeInput(input) }
    }
    return pointerInput(input) {
        awaitPointerEventScope {
            var down = false
            while (true) {
                val pressed = awaitPointerEvent(PointerEventPass.Initial).buttons.isBackPressed
                if (pressed && !down) input.backCompleted()
                down = pressed
            }
        }
    }
}

/**
 * Draws [overlay] in the [LocalOverlayHost] while this is composed (in place when there is none: tests). [overlay] gets
 * the [OverlayPass] it runs its content with ([ForPass]). Composed on each pass of the screen that shows the overlay,
 * however little else changed: new values in the content are all that pass may bring. The host composes it at the app's
 * root, in the colours of where it opens ([ColorsTheme]: the player's sheets in [OnVideoTheme]'s white).
 */
@NonSkippableComposable
@Composable
private fun HostedOverlay(overlay: @Composable (pass: OverlayPass) -> Unit) {
    val host = LocalOverlayHost.current
    if (host == null) {
        overlay(InPlacePass)
        return
    }
    val current = rememberUpdatedState(overlay)
    val colors = rememberUpdatedState(MaterialTheme.colorScheme)
    val pass = rememberOverlayPass()
    DisposableEffect(host) {
        val entry: @Composable () -> Unit = { ColorsTheme(colors.value) { current.value(pass.value) } }
        host.entries += entry
        onDispose { host.entries -= entry }
    }
}

/**
 * One pass of the screen that shows an overlay ([HostedOverlay], [TopOverlay]): a new one each time the screen composes
 * the overlay, which the host hands to the overlay to run its content with ([ForPass]).
 *
 * The host composes the content in its own composition, often not the screen's (a section laid out by its width has
 * one of its own), and Compose runs a content lambda there again only where it tracked it running. That is lost when
 * the screen composes again in the frame the host first composes the content (its store answering as the overlay
 * opens: the players found as the Player page shows): the content's invalidation reaches the host before that first
 * composition is applied and is dropped, and the overlay keeps the screen's earlier values. Run for each pass, the
 * content follows the screen whatever was tracked.
 */
@Stable
private class OverlayPass

/** The pass of an overlay drawn in place (no host): the screen's own composition runs its content again. */
private val InPlacePass = OverlayPass()

/**
 * The [OverlayPass] of the overlay composed here, read by the host: a new one after each pass of the screen, written
 * once that pass is applied, so the host reads it in a composition of its own after its first one is applied.
 */
@Composable
private fun rememberOverlayPass(): State<OverlayPass> {
    val pass = remember { mutableStateOf(OverlayPass()) }
    SideEffect { pass.value = OverlayPass() }
    return pass
}

/** The pass an overlay's content is run for ([ForPass]); read by nothing. */
private val LocalOverlayPass = staticCompositionLocalOf<OverlayPass?> { null }

/**
 * Runs [content] for [pass], and again for each new one: a new value of a static composition local
 * ([LocalOverlayPass]) runs everything it is provided to again, whatever [content] reads or is handed.
 */
@Composable
private fun ForPass(pass: OverlayPass, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalOverlayPass provides pass, content = content)
}

/**
 * Draws [content] over every dialog and sheet of the [LocalOverlayHost] while this is composed (in place when there is
 * none: tests): a line that shows whatever covers the screens (a player app's hand-off). Unlike them it neither takes
 * focus on its own nor keeps it: each time [focus] turns non-null focus moves there, and while focus is in it Back (Esc,
 * the remote's Back) runs [onBack]. Gone while it has focus, it gives focus back to where it came from ([FocusLayer]).
 */
@NonSkippableComposable
@Composable
internal fun TopOverlay(focus: FocusRequester?, onBack: () -> Unit, content: @Composable () -> Unit) {
    val host = LocalOverlayHost.current
    val layer = rememberFocusLayerState(modal = false)
    val press = LocalBackPress.current
    val back by rememberUpdatedState(onBack)
    val line: @Composable (pass: OverlayPass) -> Unit = { pass ->
        // Registered as focus arrives, so it is the newest handler: the system's Back (Android 13 on) comes here.
        if (layer.hasFocus) SystemBackHandler { back() }
        FocusLayer(layer, Modifier.onKeyEvent { event -> layer.hasFocus && press.handle(event, back) }) { ForPass(pass, content) }
    }
    if (host == null) {
        line(InPlacePass)
    } else {
        val current = rememberUpdatedState(line)
        val pass = rememberOverlayPass()
        DisposableEffect(host) {
            val entry: @Composable () -> Unit = { current.value(pass.value) }
            host.tops += entry
            onDispose { host.tops -= entry }
        }
    }
    LaunchedEffect(focus) {
        if (focus == null) return@LaunchedEffect
        withFrameNanos { }
        focus.requestFocus()
    }
}

/**
 * A dialog: a scrim that dismisses on click, a card that keeps keyboard and D-pad focus inside it, and Back (Esc,
 * the remote's Back) dismissing it. Focus moves to [initialFocus], else to the card's first control, and goes there
 * again when the focused control is disabled or leaves (a step that replaces the dialog's controls), or when the dialog
 * is on top again without it; once the dialog is gone it returns to the control that had it before, else to the one
 * nearest its place ([FocusLayer]). [content] follows each pass of the composable that shows the dialog
 * ([OverlayPass]). A screen reader announces the card as a pane titled [title] and reaches nothing else meanwhile.
 *
 * The card is as tall as its content up to the window; content that can grow scrolls itself (a `weight(1f, false)`
 * list or scrolling column). In a window too short for the rest (a phone in landscape with the keyboard up, a short
 * desktop window) the whole card scrolls instead ([CardFit]).
 */
@NonSkippableComposable
@Composable
fun ModalOverlay(
    title: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    initialFocus: FocusRequester? = null,
    maxWidth: Dp = 560.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val layer = rememberFocusLayerState(modal = true, initialFocus = initialFocus)
    HostedOverlay { pass -> FocusLayer(layer) { OverlayCard(title, onDismiss, modifier, maxWidth, pass, content) } }
}

/**
 * [content] as a page over the whole app, the navigation too (the profile editor, adding a sign-in method:
 * [com.edde746.tortuga.ui.app.AppContent]): it keeps focus as a dialog does, and gives it back as one once it closes
 * ([FocusLayer]).
 */
@Composable
internal fun OverlayPage(content: @Composable () -> Unit) {
    FocusLayer(modal = true) { content() }
}

@Composable
private fun OverlayCard(
    title: String?,
    onDismiss: () -> Unit,
    modifier: Modifier,
    maxWidth: Dp,
    pass: OverlayPass,
    content: @Composable ColumnScope.() -> Unit,
) {
    val fit = remember { CardFit() }
    SystemBackHandler(onBack = onDismiss)
    Box(
        Modifier
            .fillMaxSize()
            .background(TortugaColors.Scrim)
            .pointerInput(onDismiss) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = maxWidth)
                .fillMaxWidth()
                .then(modifier)
                .semantics {
                    if (title != null) paneTitle = title
                    isTraversalGroup = true
                }
                // Clicks on the card stay on it.
                .pointerInput(Unit) { detectTapGestures { } }
                .background(TortugaColors.Surface, MaterialTheme.shapes.extraLarge)
                .then(fit.modifier),
            verticalArrangement = fit.arrangement,
        ) {
            if (title != null) Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            ForPass(pass) { content() }
        }
    }
}

/**
 * A [ModalOverlay] card that scrolls as a whole in a window too short for it: the card stays within the window and its
 * title, fields and buttons scroll inside it at their own height, a focused field brought into view. While the content
 * fits, the card is as tall as its content, and a `weight(1f, false)` child takes what the window leaves (a long list
 * scrolling itself); with no room left it gets none.
 */
private class CardFit {
    private val scroll = ScrollState(0)

    /** The window's height for the card, measured as the card is. */
    private var viewport = Constraints.Infinity

    /** The content's height in the last measure: its children and the space between them. */
    private var content = 0

    /** The card's children 16 dp apart, their height kept as the column lays them out ([content]). */
    val arrangement = object : Arrangement.Vertical {
        private val spaced = Arrangement.spacedBy(16.dp)
        override val spacing = spaced.spacing

        override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
            with(spaced) { arrange(totalSize, sizes, outPositions) }
            content = if (sizes.isEmpty()) 0 else outPositions.last() + sizes.last()
        }
    }

    /**
     * The card's 24 dp padding in a scrolling viewport; the column at least the viewport tall, so weighted children share
     * what the rest leaves (a column without a bounded height shares its least), but reporting its content's height. A
     * card held taller than that (a picker as tall as the window) keeps its content at its top.
     */
    val modifier: Modifier = Modifier
        .layout { measurable, constraints ->
            viewport = constraints.maxHeight
            val placeable = measurable.measure(constraints.copy(minHeight = 0))
            layout(placeable.width, maxOf(placeable.height, constraints.minHeight)) { placeable.place(0, 0) }
        }
        .verticalScroll(scroll)
        .padding(CardPadding)
        .layout { measurable, constraints ->
            val min = if (viewport == Constraints.Infinity) 0 else (viewport - (CardPadding * 2).roundToPx()).coerceAtLeast(0)
            val placeable = measurable.measure(constraints.copy(minHeight = min))
            layout(placeable.width, minOf(placeable.height, content)) { placeable.place(0, 0) }
        }
}

/** The room between a [ModalOverlay] card's edge and its content. */
private val CardPadding = 24.dp

/**
 * The buttons along the bottom of a [ModalOverlay], end-aligned and wrapping on narrow windows. They are one focus group
 * as wide as the card: a move into them (Down from a field) lands on the button that had focus in them last, else on
 * [primary] (the dialog's main action, last), whatever the labels' widths and wrap ([focusEntry]). A dialog with
 * nothing focusable above its buttons needs no [primary].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OverlayActions(modifier: Modifier = Modifier, primary: FocusRequester? = null, content: @Composable () -> Unit) {
    FlowRow(
        modifier.fillMaxWidth().focusEntry(primary),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

/**
 * The app's one sheet (streams, an addon's install preview, the player's track, speed and delay menus, TV item menus):
 * on phones, tablets and desktop a modal bottom sheet (drag handle, surface fill, 28 dp top corners, at most 640 dp wide
 * and centred on wide windows; dragging it down dismisses it); on TV a panel along the right edge (40 % of the width,
 * at least 480 dp, full height), or with [bottom] (a media item's menu) the bottom sheet without its handle, [title] on
 * one line. Either way over a scrim that dismisses on click, with keyboard, D-pad and remote focus
 * kept inside it and Back (Esc, the remote's Back, the system's back) running [onBack]: [onDismiss], unless the sheet
 * holds a page that Back leaves for the one before it (the player's options). Focus moves to [initialFocus], else to the
 * sheet's first control, else (nothing in it can take focus yet: a list still loading) to the sheet itself. Focus it
 * has goes back as it starts closing to the control that had it before, else to the one nearest its place
 * ([FocusLayer]).
 *
 * While it is open and on top of the other overlays the sheet holds focus, so keys and Back always reach the sheet and
 * never the screen under it.
 *
 * Close it by no longer composing it, or with [visible] = false (it slides away first). The sheet doesn't scroll:
 * [content] that can grow scrolls itself (a list with `Modifier.weight(1f, fill = false)`, vertical content padding of
 * `focusReach`); the sheet's own padding leaves room for focus to grow sideways. [content] follows each pass of the
 * composable that shows the sheet ([OverlayPass]). [probe] names the sheet for the harness. A screen reader announces
 * the sheet as a pane titled [label] ([title], or what heads the sheet when it shows no title of its own) and reaches
 * nothing else meanwhile. [contentTitle]: whether [title] is content text (an addon's or a person's), which takes its
 * direction from its first letter ([contentDirection]).
 */
@NonSkippableComposable
@Composable
fun TortugaSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    visible: Boolean = true,
    initialFocus: FocusRequester? = null,
    probe: String? = null,
    onBack: () -> Unit = onDismiss,
    bottom: Boolean = false,
    label: String? = title,
    contentTitle: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shown = remember { MutableTransitionState(false) }
    val layer = rememberFocusLayerState(modal = true, open = visible, initialFocus = initialFocus)
    shown.targetState = visible
    if (!visible && !shown.currentState && shown.isIdle) return
    val back by rememberUpdatedState(onBack)
    val press = LocalBackPress.current
    HostedOverlay { pass ->
        // The layer hears the keys also while it holds focus itself (a list still loading).
        FocusLayer(layer, Modifier.ignoreHeldSelect().onKeyEvent { event -> shown.targetState && press.handle(event, back) }) {
            SheetFrame(shown, onDismiss, { back() }, modifier, title, contentTitle, label, probe, bottom, pass, content)
        }
    }
}

@Composable
private fun SheetFrame(
    shown: MutableTransitionState<Boolean>,
    onDismiss: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
    title: String?,
    contentTitle: Boolean,
    label: String?,
    probe: String?,
    bottom: Boolean,
    pass: OverlayPass,
    content: @Composable ColumnScope.() -> Unit,
) {
    val layout = LocalWindowLayout.current
    val tv = layout.formFactor == FormFactor.TV
    val side = tv && !bottom
    val (start, end) = layout.sheetSides(bottom)
    if (shown.targetState) SystemBackHandler(onBack = onBack)
    // One transition for the scrim and the sheet, so the sheet counts as gone once both are.
    val transition = rememberTransition(shown, label = "sheet")
    BoxWithConstraints(Modifier.fillMaxSize()) {
        transition.AnimatedVisibility(visible = { it }, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
            Box(Modifier.fillMaxSize().background(TortugaColors.Scrim).pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
        }
        val sheet = Modifier
            // Clicks on the sheet stay on it.
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics {
                if (label != null) paneTitle = label
                isTraversalGroup = true
            }
            .then(if (probe != null) Modifier.layoutProbe(probe, reportsFocus = false) else Modifier)
        if (side) {
            // The panel's edge is the screen's left one in a right-to-left layout; a slide's offset isn't mirrored.
            val outward = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
            transition.AnimatedVisibility(
                visible = { it },
                modifier = Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally(tween(240)) { it * outward } + fadeIn(tween(240)),
                exit = slideOutHorizontally(tween(200)) { it * outward } + fadeOut(tween(200)),
            ) {
                Column(
                    modifier
                        .width((maxWidth * 0.4f).coerceAtLeast(480.dp).coerceAtMost(maxWidth))
                        .fillMaxHeight()
                        .then(sheet)
                        .background(TortugaColors.Surface)
                        .padding(start = start, end = end, top = 32.dp, bottom = TvSafeVertical),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (title != null) {
                        val style = MaterialTheme.typography.headlineSmall
                        Text(title, Modifier.semantics { heading() }, style = if (contentTitle) style.contentDirection() else style)
                    }
                    ForPass(pass) { content() }
                }
            }
        } else {
            val limit = maxHeight * 0.9f
            transition.AnimatedVisibility(
                visible = { it },
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically(tween(260)) { it } + fadeIn(tween(160)),
                exit = slideOutVertically(tween(200)) { it } + fadeOut(tween(200)),
            ) {
                BottomSheetBody(
                    onDismiss = onDismiss,
                    open = { shown.targetState },
                    modifier = modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .heightIn(max = limit)
                        .then(sheet),
                    title = title,
                    contentTitle = contentTitle,
                    padding = start,
                    tv = tv,
                    pass = pass,
                    content = content,
                )
            }
        }
    }
}

/**
 * The window's Back key press (Escape's too), shared by the layers that take it (the player, a sheet, a [TopOverlay]):
 * one press acts once, on its release. Its press is only taken, so it doesn't move focus out (Compose's default for an
 * unhandled Back) and never reaches the screen under the layer. Its release is its key-up, to where focus is then; from
 * Android 13 (predictive back) a remote's release comes first as the system's back event, to the newest back handler
 * ([SystemBackHandler], which ends the press), then as the key-up. The press, the system's back and the key-up needn't
 * reach the same layer: a Back pressed as a player menu opens, before its sheet has taken focus, reaches the player,
 * the system's back closes the sheet, and the key-up, to the player again, must not hide the controls as well.
 */
internal class BackPress {
    private var down = false

    /** Takes a Back or Escape key [event]: notes its press; its release runs [onBack] unless the press has ended. */
    fun handle(event: KeyEvent, onBack: () -> Unit): Boolean {
        if (event.key != Key.Back && event.key != Key.Escape) return false
        when (event.type) {
            KeyEventType.KeyDown -> down = true
            KeyEventType.KeyUp -> if (down) {
                down = false
                onBack()
            }
        }
        return true
    }

    /** The system's back event released the press: its key-up does nothing. */
    fun end() {
        down = false
    }
}

/** The window's [BackPress], one per [OverlayHostBox]. */
internal val LocalBackPress = staticCompositionLocalOf { BackPress() }

/**
 * The system's back ([NavigationBackHandler]: Android's back gesture and Back, a remote's Back from Android 13, Esc on
 * desktop) runs [onBack] while this is composed and [enabled]; the newest one composed gets it. It ends the window's
 * Back key press ([BackPress]): the key-up that follows does nothing.
 */
@Composable
internal fun SystemBackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val press = LocalBackPress.current
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = enabled,
        onBackCompleted = {
            press.end()
            onBack()
        },
    )
}

/**
 * A bottom sheet's body: the drag handle, [title] and [content]; dragging it (or a list in it, from its top) down
 * dismisses it. A list's scroll moves the sheet only while a finger or the pointer is down on it: a scroll that focus
 * asks of a list (bringing an entry into view) the list can't take, or the mouse wheel's, never pulls the sheet down. A
 * sheet still [open] after a drag dismissed it (it asks something first) slides back into place. On
 * [tv], where nothing drags, no handle, [title] on one line, and the sheet stays put.
 */
@Composable
private fun BottomSheetBody(
    onDismiss: () -> Unit,
    open: () -> Boolean,
    modifier: Modifier,
    title: String?,
    contentTitle: Boolean,
    padding: Dp,
    tv: Boolean,
    pass: OverlayPass,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    var offset by remember { mutableFloatStateOf(0f) }
    val height = remember { floatArrayOf(0f) }
    val dismiss by rememberUpdatedState(onDismiss)
    fun settle(velocity: Float) {
        val dismissed = offset > height[0] * 0.3f || velocity > 1200f
        if (dismissed) dismiss()
        scope.launch {
            // A dismissal closes the sheet with its caller's next pass.
            if (dismissed) repeat(DISMISS_FRAMES) { withFrameNanos { } }
            if (open()) animate(offset, 0f, animationSpec = tween(180)) { value, _ -> offset = value }
        }
    }
    val drag = rememberDraggableState { delta -> offset = (offset + delta).coerceAtLeast(0f) }
    // Whether a finger or the pointer is down on the sheet: only its drag pulls the sheet with a list's leftover scroll.
    val pressed = remember { booleanArrayOf(false) }
    // A list inside: pulling down at its top moves the sheet; pushing up first takes the sheet back.
    val nested = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y >= 0f || offset <= 0f) return Offset.Zero
                val used = maxOf(available.y, -offset)
                offset += used
                return Offset(0f, used)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f || !pressed[0]) return Offset.Zero
                offset += available.y
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (offset <= 0f) return Velocity.Zero
                settle(available.y)
                return available
            }
        }
    }
    Column(
        modifier
            .onSizeChanged { height[0] = it.height.toFloat() }
            .then(
                if (tv) {
                    Modifier
                } else {
                    Modifier
                        .graphicsLayer { translationY = offset }
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) pressed[0] = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
                            }
                        }
                        .nestedScroll(nested)
                        .draggable(drag, Orientation.Vertical, onDragStopped = { velocity -> settle(velocity) })
                },
            )
            .background(TortugaColors.Surface, SheetShape)
            .padding(start = padding, end = padding, bottom = if (tv) TvSafeVertical else 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (tv) {
            Spacer(Modifier.height(12.dp))
        } else {
            Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(width = 32.dp, height = 4.dp).background(TortugaColors.TextFaint, CircleShape))
            }
        }
        if (title != null) {
            val style = MaterialTheme.typography.titleLarge
            Text(
                title,
                Modifier.semantics { heading() },
                style = if (contentTitle) style.contentDirection() else style,
                maxLines = if (tv) 1 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ForPass(pass) { content() }
    }
}

/** The frames a dismissed sheet has to close before it slides back into place. */
private const val DISMISS_FRAMES = 3

private val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

/**
 * A sheet's room between its sides and its content, start then end ([TortugaSheet]): TV's side panel's, else the bottom
 * sheet's ([bottom]: a TV media item's menu). A row that scrolls sideways reaches across it to the sheet's edges (the
 * Streams list's row of addons), its first element still at the content's start.
 */
internal fun WindowLayout.sheetSides(bottom: Boolean = false): Pair<Dp, Dp> = when {
    formFactor == FormFactor.TV && !bottom -> 32.dp to 48.dp
    widthClass == WidthClass.COMPACT -> 16.dp to 16.dp
    formFactor == FormFactor.TV -> 32.dp to 32.dp
    else -> 24.dp to 24.dp
}
