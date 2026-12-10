package com.edde746.tortuga.playback

import dev.edde746.mpv.engine.SubtitleStyle
import com.edde746.tortuga.data.settings.DeviceSettings
import com.edde746.tortuga.data.settings.SubtitleAppearance
import com.edde746.tortuga.data.settings.SubtitleColor
import com.edde746.tortuga.data.settings.SubtitleOutline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleStyleTest {
    private val default = SubtitleAppearance.DEFAULT

    private fun properties(appearance: SubtitleAppearance) = SubtitleStyle.of(appearance).properties()

    @Test
    fun theDefaultsAreMpvsOwnLookAndLeaveStyledSubtitlesAlone() {
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.of(default))
    }

    @Test
    fun theSizeScalesTheTextItsOutlineAndTheBoxMarginTogether() {
        val large = SubtitleStyle.of(default.copy(sizePercent = 150, backgroundPercent = 50))
        assertEquals(57.0, large.fontSize)
        assertEquals(2.475, large.outlineSize)
        assertEquals(6.0, large.shadowOffset)
        val small = SubtitleStyle.of(default.copy(sizePercent = 50, outline = SubtitleOutline.THICK))
        assertEquals(19.0, small.fontSize)
        assertEquals(1.65, small.outlineSize)
        // Written as decimals mpv reads back unchanged, not as the doubles' long expansions.
        val odd = properties(default.copy(sizePercent = 110))
        assertEquals("41.8", odd["sub-font-size"])
        assertEquals("1.815", odd["sub-outline-size"])
        assertEquals("76", properties(default.copy(sizePercent = 200))["sub-font-size"])
    }

    @Test
    fun coloursAreOpaqueArgbAndTheOutlineIsNoneThinOrThick() {
        val styled = properties(default.copy(textColor = SubtitleColor.YELLOW, outlineColor = SubtitleColor.CYAN))
        assertEquals("#FFFFFF00", styled["sub-color"])
        assertEquals("#FF00FFFF", styled["sub-outline-color"])
        assertEquals(
            listOf("#FFFFFFFF", "#FFFFFF00", "#FF00FF00", "#FF00FFFF", "#FFA0A0A0", "#FF000000"),
            SubtitleColor.entries.map { SubtitleStyle.argb(it, 100) },
        )
        assertEquals(
            listOf("0", "1.65", "3.3"),
            SubtitleOutline.entries.map { properties(default.copy(outline = it))["sub-outline-size"] },
        )
    }

    @Test
    fun aBackgroundIsABlackBoxOfItsOpacityWithMpvsMarginAndNoneAtZero() {
        for ((percent, color) in listOf(25 to "#40000000", 50 to "#80000000", 75 to "#BF000000", 100 to "#FF000000")) {
            val box = properties(default.copy(backgroundPercent = percent))
            assertEquals("background-box", box["sub-border-style"], "$percent %")
            assertEquals(color, box["sub-back-color"], "$percent %")
            assertEquals("4", box["sub-shadow-offset"], "$percent %")
        }
        val none = properties(default.copy(backgroundPercent = 0))
        assertEquals("outline-and-shadow", none["sub-border-style"])
        assertEquals("0", none["sub-shadow-offset"], "no box and no shadow")
    }

    @Test
    fun theSystemsCaptionStyleTakesTheDefaultLooksPlace() {
        // Android's Caption size Large with its yellow-on-blue preset, an outline in red.
        val system = SystemCaptionStyle(
            textScale = 1.5,
            textColor = 0xFFFFFF00.toInt(),
            backgroundColor = 0x800000FF.toInt(),
            edge = CaptionEdge.OUTLINE,
            edgeColor = 0xFFFF0000.toInt(),
        )
        assertEquals(
            mapOf(
                "sub-ass-override" to "scale",
                "sub-font" to "sans-serif",
                "sub-font-size" to "57",
                "sub-color" to "#FFFFFF00",
                "sub-outline-size" to "2.475",
                "sub-outline-color" to "#FFFF0000",
                "sub-border-style" to "background-box",
                "sub-back-color" to "#800000FF",
                "sub-shadow-offset" to "6",
                "sub-bold" to "no",
                "sub-italic" to "no",
            ),
            SubtitleStyle.of(default, system).properties(),
        )
        // The lift and the styled override aren't the look: the system's style still applies.
        assertEquals("57", SubtitleStyle.of(default.copy(liftPercent = 10, styledOverride = true), system).properties()["sub-font-size"])
        // A look the user set is theirs.
        for (own in listOf(default.copy(sizePercent = 120), default.copy(textColor = SubtitleColor.CYAN), default.copy(backgroundPercent = 50))) {
            assertEquals(SubtitleStyle.of(own), SubtitleStyle.of(own, system), own.toString())
        }
    }

    @Test
    fun theSystemsEdgeIsAnOutlineAShadowOrNoneAndItsClearBackgroundNoBox() {
        val shadow = SubtitleStyle.of(default, SystemCaptionStyle(backgroundColor = 0x00000000, edge = CaptionEdge.SHADOW, edgeColor = 0xFF202020.toInt()))
        assertEquals("outline-and-shadow", shadow.borderStyle)
        assertEquals(0.0, shadow.outlineSize, "a shadow without an outline")
        assertEquals("#FF202020", shadow.backColor, "the shadow's colour")
        assertEquals(2.0, shadow.shadowOffset)

        val none = SubtitleStyle.of(default, SystemCaptionStyle(edge = CaptionEdge.NONE))
        assertEquals(0.0, none.outlineSize)
        assertEquals(0.0, none.shadowOffset)
        // A shadow can't fall behind a box: mpv's one back colour is the box's.
        val boxed = SubtitleStyle.of(default, SystemCaptionStyle(backgroundColor = 0xFF000000.toInt(), edge = CaptionEdge.SHADOW))
        assertEquals("background-box", boxed.borderStyle)
        assertEquals("#FF000000", boxed.backColor)
        assertEquals(0.0, boxed.outlineSize)
        // Nothing set: the app's own look.
        assertEquals(SubtitleStyle.DEFAULT, SubtitleStyle.of(default, SystemCaptionStyle()))
    }

    @Test
    fun aPlaybackFollowsTheSystemsStyleWhileItsCaptionsAreOnAsEitherChanges() = runTest {
        val settings = MutableStateFlow(DeviceSettings.DEFAULT)
        val styles = mutableListOf<SubtitleStyle>()
        val following = launch(UnconfinedTestDispatcher(testScheduler)) { SubtitleStyle.follow(settings).collect { styles += it } }
        try {
            SystemMediaAccessibility.reportCaptionStyle(SystemCaptionStyle(textScale = 2.0))
            assertEquals(38.0, styles.last().fontSize, "the system's captions are off")
            SystemMediaAccessibility.report(captions = true, audioDescriptions = false)
            assertEquals(76.0, styles.last().fontSize)
            SystemMediaAccessibility.reportCaptionStyle(SystemCaptionStyle(textScale = 1.5))
            assertEquals(57.0, styles.last().fontSize, "a change of the system's style, during playback")
            settings.value = DeviceSettings.DEFAULT.copy(subtitles = default.copy(sizePercent = 120))
            assertEquals(45.6, styles.last().fontSize, "the user's own size")
        } finally {
            following.cancel()
            SystemMediaAccessibility.report(captions = false, audioDescriptions = false)
            SystemMediaAccessibility.reportCaptionStyle(null)
        }
    }

    @Test
    fun boldTheStyledOverrideAndTheLiftMapToTheirSettings() {
        assertEquals("yes", properties(default.copy(bold = true))["sub-bold"])
        assertEquals("force", properties(default.copy(styledOverride = true))["sub-ass-override"])
        assertEquals(0.1, SubtitleStyle.of(default.copy(liftPercent = 10)).lift)
    }
}
