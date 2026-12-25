package com.edde746.tortuga.ui.guide

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.model.MetaItemPreview
import com.edde746.tortuga.presentation.guide.GuideBody
import com.edde746.tortuga.presentation.guide.GuideCatalogChoice
import com.edde746.tortuga.presentation.guide.GuideChannel
import com.edde746.tortuga.presentation.guide.GuideDay
import com.edde746.tortuga.presentation.guide.GuideMark
import com.edde746.tortuga.presentation.guide.GuideProgramme
import com.edde746.tortuga.presentation.guide.GuideUiState
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.adaptive.AdaptiveLayout
import com.edde746.tortuga.ui.components.OverlayHostBox
import com.edde746.tortuga.ui.image.loadImages
import com.edde746.tortuga.ui.probe.FocusedProbe
import com.edde746.tortuga.ui.probe.LayoutProbe
import com.edde746.tortuga.ui.probe.LocalLayoutProbe
import com.edde746.tortuga.ui.theme.TortugaTheme
import dev.edde746.focus.arrowKeyFocus
import kotlinx.coroutines.awaitCancellation
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class GuideScreenTest {
    @AfterTest
    fun forgetTheImageLoader() = SingletonImageLoader.reset()

    /** Where each harness name was placed, in px. */
    private val placed = mutableMapOf<String, Rect>()

    /**
     * A guide at the day's end in a desktop window that then grows wider: the time shown comes back so the day's last
     * programme still ends at the grid's right edge, with no blank time past the day's end.
     */
    @Test
    fun theTimeShownStaysWithinTheDayAsTheWindowGrows() = runComposeUiTest {
        var width by mutableStateOf(700)
        setContent {
            val probe = LayoutProbe { name, bounds -> if (bounds != null) placed[name] = bounds else placed -= name }
            CompositionLocalProvider(LocalLayoutProbe provides probe) {
                TortugaTheme {
                    Box(Modifier.size(width.dp, 700.dp)) {
                        AdaptiveLayout(FormFactor.DESKTOP) {
                            GuideScreen(state, GuideIntents({}, {}, {}, {}, {}), onBack = null)
                        }
                    }
                }
            }
        }
        waitForIdle()
        assertEndsAtTheGridsEdge("at 700 dp")

        // Wider, within the test's 1024 px window.
        width = 1000
        waitForIdle()
        assertEndsAtTheGridsEdge("at 1000 dp")
    }

    /**
     * Upright on a tablet (700 dp wide) and on a phone's side (360 dp high) the details have no room over the channels:
     * a tap on a programme opens them in a sheet with Play, as on an upright phone, and plays nothing.
     */
    @Test
    fun whereTheDetailsHaveNoRoomOverTheChannelsATapOpensThemInASheet() {
        for ((width, height) in listOf(700 to 1000, 900 to 360)) runComposeUiTest {
            val played = mutableListOf<String>()
            placed.clear()
            setContent {
                val probe = LayoutProbe { name, bounds -> if (bounds != null) placed[name] = bounds else placed -= name }
                CompositionLocalProvider(LocalLayoutProbe provides probe) {
                    TortugaTheme {
                        Box(Modifier.size(width.dp, height.dp)) {
                            AdaptiveLayout(FormFactor.HANDHELD) {
                                OverlayHostBox {
                                    GuideScreen(twoChannels(secondHasProgrammes = true), GuideIntents({}, {}, { played += it }, {}, {}), onBack = null)
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            assertFalse("guide.details" in placed, "details over the channels at $width × $height dp")
            onAllNodesWithText("first 0").onFirst().performClick()
            waitForIdle()
            assertTrue("guide.sheet" in placed && "guide.play" in placed, "no sheet with Play at $width × $height dp")
            assertEquals(emptyList(), played)
        }
    }

    /**
     * On the desktop a channel without programmes picked on one day, then a day on which it has some: the details don't
     * call it empty; the first channel's programme the guide opens on stands in, picked, as for a programme the day
     * doesn't have.
     */
    @Test
    fun aChannelPickedWithoutProgrammesIsntShownEmptyOnADayWithSome() = runComposeUiTest {
        var shown by mutableStateOf(twoChannels(secondHasProgrammes = false))
        setContent {
            val probe = LayoutProbe { name, bounds -> if (bounds != null) placed[name] = bounds else placed -= name }
            CompositionLocalProvider(LocalLayoutProbe provides probe) {
                TortugaTheme {
                    Box(Modifier.size(1000.dp, 700.dp)) {
                        AdaptiveLayout(FormFactor.DESKTOP) {
                            GuideScreen(shown, GuideIntents({}, {}, {}, {}, {}), onBack = null)
                        }
                    }
                }
            }
        }
        onAllNodesWithText(T.guide.noProgrammes).onFirst().performClick()
        waitForIdle()
        assertEquals(placed["guide.empty.1"], placed["guide.selected"], "the empty channel isn't picked")

        shown = twoChannels(secondHasProgrammes = true)
        waitForIdle()
        onAllNodesWithText(T.guide.noProgrammes).assertCountEquals(0)
        assertEquals(placed["guide.programme.0.0"], placed["guide.selected"], "the opening programme isn't picked")
    }

    /**
     * A screen reader hears which programme is on now and which one is picked, also of one that is both (a state
     * description would replace TalkBack's "Selected"), and nothing of the others.
     */
    @Test
    fun aProgrammeSaysThatItIsOnNowAndThatItIsPicked() = runComposeUiTest {
        val guide = twoChannels(secondHasProgrammes = true)
        val grid = guide.body as GuideBody.Grid
        val first = grid.channels.first()
        val onAir = first.copy(programmes = first.programmes.mapIndexed { i, it -> if (i == 0) it.copy(onAir = true) else it })
        setContent {
            TortugaTheme {
                Box(Modifier.size(1000.dp, 700.dp)) {
                    AdaptiveLayout(FormFactor.DESKTOP) {
                        GuideScreen(guide.copy(body = grid.copy(channels = listOf(onAir) + grid.channels.drop(1))), GuideIntents({}, {}, {}, {}, {}), onBack = null)
                    }
                }
            }
        }
        onNode(isHeading() and hasText("first 0")).assertExists()
        onNode(hasClickAction() and hasText("first 0"))
            .assert(hasContentDescription(T.guide.onNow, substring = true))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            .assertIsSelected()
        onNode(hasClickAction() and hasText("second 0"))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
    }

    /** Another catalog's guide opens on its first channel, though it has the same channels; the same one's stays put. */
    @Test
    fun anotherCatalogOpensOnItsFirstChannel() = runComposeUiTest {
        fun catalogGuide(catalog: Int, channels: Int) = twoChannels(secondHasProgrammes = true).copy(
            catalogs = List(2) { GuideCatalogChoice("c$it", "Catalog $it", selected = it == catalog) },
            body = GuideBody.Grid(List(channels) { channel("channel $it", programmes = false) }),
        )
        // The channel with focus stays placed out of sight.
        fun shows(channel: Int) = placed["guide.channel.$channel"]?.isEmpty == false
        var shown by mutableStateOf(catalogGuide(catalog = 0, channels = 40))
        guide(FormFactor.DESKTOP) { shown }
        onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).performScrollToIndex(30)
        waitForIdle()
        assertTrue(shows(30) && !shows(0), "not scrolled")

        shown = catalogGuide(catalog = 0, channels = 60)
        waitForIdle()
        assertTrue(shows(30) && !shows(0), "more channels moved the list")

        shown = catalogGuide(catalog = 1, channels = 60)
        waitForIdle()
        assertTrue(shows(0) && !shows(30), "the other catalog didn't open at its top")
    }

    /** At the largest text size a programme's title and times, one over the other, and the ruler's times are whole, none over another. */
    @Test
    fun rowsAndTheRulerHoldTheirLinesAtTheLargestTextSize() = runComposeUiTest {
        val shown = twoChannels(secondHasProgrammes = false).copy(marks = listOf(GuideMark(0, "10:00 PM"), GuideMark(HOUR / 2, "10:30 PM"), GuideMark(HOUR, "11:00 PM")))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                TortugaTheme {
                    Box(Modifier.size(411.dp, 914.dp)) {
                        AdaptiveLayout(FormFactor.HANDHELD) { GuideScreen(shown, GuideIntents({}, {}, {}, {}, {}), onBack = null) }
                    }
                }
            }
        }
        // The time's own text, then the shorter one laid out only where it doesn't fit.
        val title = onAllNodesWithText("second", useUnmergedTree = true).onLast()
        val time = onAllNodesWithText(T.guide.noProgrammes, useUnmergedTree = true).onFirst()
        for (text in listOf(title, time, onNodeWithText("10:00 PM", useUnmergedTree = true))) {
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse(layouts.single().didOverflowHeight, "${layouts.single().layoutInput.text} is cut off")
        }
        val (above, under) = title.getUnclippedBoundsInRoot() to time.getUnclippedBoundsInRoot()
        assertTrue(under.top >= above.bottom, "the title ends at ${above.bottom}, the time starts at ${under.top}")
        onNodeWithText("10:30 PM", useUnmergedTree = true).assertIsNotDisplayed()
        onNodeWithText("11:00 PM", useUnmergedTree = true).assertIsDisplayed()
        val mark = onNodeWithText("10:00 PM", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val first = onNodeWithText("first 0", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(first.top >= mark.bottom, "the ruler's times end at ${mark.bottom}, the first title starts at ${first.top}")
    }

    /** On a phone a channel's name stands in its column while its logo loads: nothing else there names it. */
    @Test
    fun onAPhoneAChannelIsNamedWhileItsLogoLoads() = runComposeUiTest {
        loadImages { awaitCancellation() }
        val guide = twoChannels(secondHasProgrammes = true)
        val grid = guide.body as GuideBody.Grid
        val shown = guide.copy(body = grid.copy(channels = grid.channels.map { it.copy(logo = "https://logos.test/${it.id}.png") }))
        setContent {
            TortugaTheme {
                Box(Modifier.size(411.dp, 914.dp)) {
                    AdaptiveLayout(FormFactor.HANDHELD) { GuideScreen(shown, GuideIntents({}, {}, {}, {}, {}), onBack = null) }
                }
            }
        }
        for (channel in grid.channels) onNodeWithText(channel.name, useUnmergedTree = true).assertIsDisplayed()
    }

    /** On TV Down from the last channel reaches the Retry under a guide some of which failed to load. */
    @Test
    fun onTvDownFromTheLastChannelReachesRetry() = runComposeUiTest {
        guide(FormFactor.TV) { twoChannels(secondHasProgrammes = true).copy(partFailed = "Some of the guide is missing") }
        repeat(2) {
            onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
        onNode(hasText(T.nav.retry) and hasClickAction()).assertIsFocused()
    }

    /**
     * On TV Up and Down go through the channels one at a time and keep the time: from a film on now to the programme on
     * now beside it, never to one later in the evening, never past a channel showing something long. A time Right went to
     * is kept across a film too. A channel without programmes is a stop, and Up from the first channel reaches the days.
     */
    @Test
    fun onTvUpAndDownKeepTheTimeFromChannelToChannel() = runComposeUiTest {
        val probe = FocusedProbe()
        val evening = 18 * 60
        val halfHours = List(12) { evening + it * 30 to evening + it * 30 + 30 }
        val hours = List(6) { evening + it * 60 to evening + it * 60 + 60 }
        val film = listOf(evening to evening + 120, evening + 120 to evening + 300, evening + 300 to evening + 360)
        tvGuide(probe, evening + 130, film, halfHours, film, hours, emptyList(), halfHours)
        assertEquals("guide.programme.0.1", probe.focused, "the guide doesn't open on the film on now")

        fun walk(key: Key, vararg expected: String) = expected.forEach {
            press(key)
            assertEquals(it, probe.focused, "$key")
        }
        walk(Key.DirectionDown, "guide.programme.1.4", "guide.programme.2.1", "guide.programme.3.2", "guide.empty.4", "guide.programme.5.4")
        walk(Key.DirectionUp, "guide.empty.4", "guide.programme.3.2", "guide.programme.2.1", "guide.programme.1.4")
        // 21:00, two programmes on.
        walk(Key.DirectionRight, "guide.programme.1.5", "guide.programme.1.6")
        walk(Key.DirectionDown, "guide.programme.2.1", "guide.programme.3.3")
        walk(Key.DirectionUp, "guide.programme.2.1", "guide.programme.1.6", "guide.programme.0.1")
        press(Key.DirectionUp)
        assertEquals("guide.day.0", probe.focused, "Up from the first channel")
    }

    /** On TV a walk down yesterday's channels from one without programmes stays where the day opens, not at its end. */
    @Test
    fun onTvAnotherDayKeepsTheTimeItOpensAtPastAnEmptyChannel() = runComposeUiTest {
        val probe = FocusedProbe()
        val halfHours = List(48) { it * 30 to it * 30 + 30 }
        tvGuide(probe, 24 * 60 + 600, emptyList(), halfHours, halfHours)
        assertEquals("guide.empty.0", probe.focused)
        for (channel in 1..2) {
            press(Key.DirectionDown)
            assertEquals("guide.programme.$channel.0", probe.focused)
        }
    }

    /** On TV, where a channel's programmes overlap, Down lands on the one the guide marks as on now: the later to start. */
    @Test
    fun onTvDownLandsOnTheProgrammeOnNowOfTwoThatOverlap() = runComposeUiTest {
        val probe = FocusedProbe()
        tvGuide(probe, 1210, listOf(1200 to 1290), listOf(1140 to 1212, 1205 to 1300))
        press(Key.DirectionDown)
        assertEquals("guide.programme.1.1", probe.focused)
    }

    /** On TV a remote goes down to the last of more channels than the screen holds, and back up, one at a time. */
    @Test
    fun onTvUpAndDownReachEveryChannelOfALongList() = runComposeUiTest {
        val probe = FocusedProbe()
        // Every third channel's programmes ended long ago: none of them is near the time shown.
        val channels = Array(20) { if (it % 3 == 2) listOf(0 to 30, 30 to 60) else listOf(1200 to 1290, 1290 to 1320) }
        tvGuide(probe, 1210, *channels)
        fun expected(channel: Int) = "guide.programme.$channel.${if (channel % 3 == 2) 1 else 0}"
        assertEquals(expected(0), probe.focused)
        for (channel in 1..19) {
            press(Key.DirectionDown)
            assertEquals(expected(channel), probe.focused, "Down to channel $channel")
        }
        for (channel in 18 downTo 0) {
            press(Key.DirectionUp)
            assertEquals(expected(channel), probe.focused, "Up to channel $channel")
        }
    }

    /** On TV every one of a remote's quick presses counts, the channels past the screen's edge too. */
    @Test
    fun onTvQuickPressesGoOneChannelEach() = runComposeUiTest {
        val probe = FocusedProbe()
        tvGuide(probe, 1210, *Array(40) { listOf(1200 to 1290) })
        mainClock.autoAdvance = false
        fun pressQuickly(key: Key) = repeat(30) {
            onRoot().performKeyInput { pressKey(key, pressDurationMillis = 48) }
            mainClock.advanceTimeBy(48)
        }
        pressQuickly(Key.DirectionDown)
        assertEquals("guide.programme.30.0", probe.focused)
        pressQuickly(Key.DirectionUp)
        assertEquals("guide.programme.0.0", probe.focused)
    }

    /** On TV a programme hours from the time shown has focus within a few frames, whatever the screen's refresh rate. */
    @Test
    fun onTvAProgrammeHoursAwayTakesFocusAtOnce() = runComposeUiTest {
        val probe = FocusedProbe()
        tvGuide(probe, 1210, listOf(1200 to 1290), listOf(0 to 30, 30 to 60))
        mainClock.autoAdvance = false
        onRoot().performKeyInput { keyDown(Key.DirectionDown) }
        repeat(4) { mainClock.advanceTimeByFrame() }
        assertEquals("guide.programme.1.1", probe.focused)
    }

    /** Down goes to the channel after the focused one though the list was scrolled away from both. */
    @Test
    fun onTvDownComesBackToAListScrolledAway() = runComposeUiTest {
        val probe = FocusedProbe()
        tvGuide(probe, 1210, *Array(40) { listOf(1200 to 1290) })
        onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).performScrollToIndex(30)
        press(Key.DirectionDown)
        assertEquals("guide.programme.1.0", probe.focused)
    }

    /**
     * A day's guide on a TV at [now] (past the day's end: yesterday's, which opens at its start), each channel's
     * programmes given as their starts and ends (minutes into the day).
     */
    private fun ComposeUiTest.tvGuide(probe: FocusedProbe, now: Int, vararg channels: List<Pair<Int, Int>>) {
        fun millis(minutes: Int) = minutes * 60_000L
        val today = millis(now) < day
        val state = GuideUiState(
            days = listOf(GuideDay(0, "Day", selected = true, today = today)),
            dayStartMillis = 0,
            dayEndMillis = day,
            openingMillis = if (today) millis(now - 30) else 0,
            nowMillis = millis(now),
            nowInDay = today,
            body = GuideBody.Grid(
                channels.mapIndexed { index, times ->
                    val empty = channel("channel $index", programmes = false)
                    val onNow = times.indexOfLast { (start, end) -> now in start until end }
                    empty.copy(
                        programmes = times.mapIndexed { i, (start, end) ->
                            GuideProgramme(
                                id = "$index-$i", title = "$index-$i", startMillis = millis(start), endMillis = millis(end),
                                timeText = "", startText = "", cellTimeText = "", overview = null, thumbnail = null, infoText = null,
                                creditsText = null, onAir = i == onNow, past = end <= now, headline = "$index-$i",
                            )
                        },
                        startIndex = if (times.isEmpty()) null else onNow.coerceAtLeast(0),
                    )
                },
            ),
        )
        setContent {
            CompositionLocalProvider(LocalLayoutProbe provides probe) {
                TortugaTheme {
                    Box(Modifier.size(960.dp, 540.dp)) {
                        AdaptiveLayout(FormFactor.TV, Modifier.arrowKeyFocus()) {
                            GuideScreen(state, GuideIntents({}, {}, {}, {}, {}), onBack = null)
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.guide(formFactor: FormFactor, state: () -> GuideUiState) = setContent {
        val probe = LayoutProbe { name, bounds -> if (bounds != null) placed[name] = bounds else placed -= name }
        CompositionLocalProvider(LocalLayoutProbe provides probe) {
            TortugaTheme {
                Box(Modifier.size(960.dp, 540.dp)) {
                    AdaptiveLayout(formFactor, Modifier.arrowKeyFocus()) {
                        GuideScreen(state(), GuideIntents({}, {}, {}, {}, {}), onBack = null)
                    }
                }
            }
        }
    }

    /** Two channels of two-hour programmes, the second without any unless [secondHasProgrammes]. */
    private fun twoChannels(secondHasProgrammes: Boolean) = GuideUiState(
        days = listOf(GuideDay(0, "Today", selected = true, today = true)),
        dayStartMillis = 0,
        dayEndMillis = day,
        openingMillis = 0,
        body = GuideBody.Grid(
            listOf(channel("first", programmes = true), channel("second", programmes = secondHasProgrammes)),
        ),
    )

    private fun channel(id: String, programmes: Boolean) = GuideChannel(
        id = id,
        type = "tv",
        name = id,
        logo = null,
        programmes = if (!programmes) emptyList() else List(PROGRAMMES) { i ->
            GuideProgramme(
                id = "$id$i", title = "$id $i", startMillis = i * 2 * HOUR, endMillis = (i + 1) * 2 * HOUR,
                timeText = "", startText = "", cellTimeText = "", overview = null, thumbnail = null, infoText = null,
                creditsText = null, onAir = false, past = false, headline = "$id $i",
            )
        },
        onNow = null,
        next = null,
        startIndex = if (programmes) 0 else null,
        preview = MetaItemPreview(id, "tv", id),
    )

    private fun assertEndsAtTheGridsEdge(window: String) {
        val grid = placed.getValue("guide.grid")
        val last = placed.getValue("guide.programme.0.${PROGRAMMES - 1}")
        // The programmes' gap (4 dp) after the last one, at most.
        assertEquals(grid.right, last.right, 8f, "$window the day's last programme ends ${grid.right - last.right} px before the grid's edge")
    }

    private val day = 24 * HOUR

    /** A day of two-hour programmes on one channel, opened at the day's end. */
    private val state = GuideUiState(
        days = listOf(GuideDay(0, "Today", selected = true, today = true)),
        dayStartMillis = 0,
        dayEndMillis = day,
        openingMillis = day,
        body = GuideBody.Grid(
            listOf(
                GuideChannel(
                    id = "channel",
                    type = "tv",
                    name = "Channel",
                    logo = null,
                    programmes = List(PROGRAMMES) { i ->
                        GuideProgramme(
                            id = "p$i", title = "Programme $i", startMillis = i * 2 * HOUR, endMillis = (i + 1) * 2 * HOUR,
                            timeText = "", startText = "", cellTimeText = "", overview = null, thumbnail = null, infoText = null,
                            creditsText = null, onAir = false, past = false, headline = "Programme $i",
                        )
                    },
                    onNow = null,
                    next = null,
                    startIndex = 0,
                    preview = MetaItemPreview("channel", "tv", "Channel"),
                ),
            ),
        ),
    )

    private companion object {
        const val HOUR = 3_600_000L
        const val PROGRAMMES = 12
    }
}
