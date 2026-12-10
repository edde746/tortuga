package com.edde746.tortuga.playback

import dev.edde746.mpv.engine.SubtitleStyle
import dev.edde746.mpv.engine.SubtitleStyle.Companion.ASS_FORCE
import dev.edde746.mpv.engine.SubtitleStyle.Companion.ASS_KEEP
import dev.edde746.mpv.engine.SubtitleStyle.Companion.BACKGROUND_BOX
import dev.edde746.mpv.engine.SubtitleStyle.Companion.BOX_MARGIN
import dev.edde746.mpv.engine.SubtitleStyle.Companion.DEFAULT_BACK_COLOR
import dev.edde746.mpv.engine.SubtitleStyle.Companion.FONT_SIZE
import dev.edde746.mpv.engine.SubtitleStyle.Companion.OUTLINE
import dev.edde746.mpv.engine.SubtitleStyle.Companion.THIN_OUTLINE
import com.edde746.tortuga.data.settings.DeviceSettings
import com.edde746.tortuga.data.settings.SubtitleAppearance
import com.edde746.tortuga.data.settings.SubtitleColor
import com.edde746.tortuga.data.settings.SubtitleOutline
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlin.math.round
import kotlin.math.roundToInt

// The engine's subtitle style ([SubtitleStyle], mpv's `sub-*` values) decided for every platform from this device's
// subtitle settings and the system's caption style ([of]). The playback session hands it to the engine as it starts and
// again whenever either changes ([follow], `PlayerEngine.setSubtitleStyle`), so a change shows at once, on the file
// playing too. The outline and the box's margin grow with the text, so a larger size keeps the same look.

/** How far a system caption style's shadow falls ([CaptionEdge.SHADOW]), at the default size. */
private const val SUBTITLE_SHADOW_OFFSET = 2.0

/**
 * The style of [appearance]: the subtitle settings as mpv values. While the settings keep their default look
 * ([SubtitleAppearance.defaultLook]), each part [system] sets takes its place: the size, scaled from the default, the
 * text and background colours, and the edge. [SubtitleAppearance.DEFAULT] is mpv's own look ([SubtitleStyle.DEFAULT]):
 * [SubtitleAppearance.sizePercent] 100 is mpv's [FONT_SIZE], [SubtitleOutline.THIN] its [THIN_OUTLINE] and
 * [SubtitleOutline.THICK] twice it.
 */
fun SubtitleStyle.Companion.of(appearance: SubtitleAppearance, system: SystemCaptionStyle? = null): SubtitleStyle {
    val own = own(appearance)
    return if (system != null && appearance.defaultLook) own.drawnAs(system) else own
}

/**
 * The style of the device's subtitle settings ([of]), again whenever they, the system's captions or its caption style
 * change ([SystemMediaAccessibility]): the system's style applies while its captions are on, the switch Android's and
 * Apple's own players follow it by.
 */
fun SubtitleStyle.Companion.follow(settings: Flow<DeviceSettings>): Flow<SubtitleStyle> =
    combine(settings, SystemMediaAccessibility.preferences, SystemMediaAccessibility.captionStyle) { device, media, system ->
        of(device.subtitles, system.takeIf { media.captions })
    }

/** [color] at [opacityPercent] (0–100) as mpv's `#AARRGGBB`. */
fun SubtitleStyle.Companion.argb(color: SubtitleColor, opacityPercent: Int): String {
    val alpha = (opacityPercent.coerceIn(0, 100) * 255 / 100.0).roundToInt()
    return "#" + hex(alpha, 2) + hex(color.rgb, 6)
}

private fun own(appearance: SubtitleAppearance): SubtitleStyle {
    val scale = appearance.sizePercent / 100.0
    val box = appearance.backgroundPercent > 0
    val outline = when (appearance.outline) {
        SubtitleOutline.NONE -> 0.0
        SubtitleOutline.THIN -> THIN_OUTLINE
        SubtitleOutline.THICK -> 2 * THIN_OUTLINE
    }
    return SubtitleStyle(
        fontSize = rounded(FONT_SIZE * scale),
        color = SubtitleStyle.argb(appearance.textColor, 100),
        outlineSize = rounded(outline * scale),
        outlineColor = SubtitleStyle.argb(appearance.outlineColor, 100),
        borderStyle = if (box) BACKGROUND_BOX else OUTLINE,
        backColor = if (box) SubtitleStyle.argb(SubtitleColor.BLACK, appearance.backgroundPercent) else DEFAULT_BACK_COLOR,
        shadowOffset = if (box) rounded(BOX_MARGIN * scale) else 0.0,
        bold = appearance.bold,
        lift = appearance.liftPercent / 100.0,
        assOverride = if (appearance.styledOverride) ASS_FORCE else ASS_KEEP,
    )
}

/**
 * This style with [system]'s parts. A background of alpha 0 draws no box. An outline keeps this style's; a shadow falls
 * [SUBTITLE_SHADOW_OFFSET] in the edge's colour, without an outline, and only without a box, whose colour mpv's one back
 * colour then is.
 */
private fun SubtitleStyle.drawnAs(system: SystemCaptionStyle): SubtitleStyle {
    val scale = system.textScale
    val background = system.backgroundColor
    val box = if (background == null) borderStyle == BACKGROUND_BOX else background ushr 24 != 0
    val boxColor = background?.let(::argb) ?: backColor
    val edgeColor = system.edgeColor?.let(::argb) ?: outlineColor
    val shadow = system.edge == CaptionEdge.SHADOW && !box
    return copy(
        fontSize = rounded(fontSize * scale),
        color = system.textColor?.let(::argb) ?: color,
        outlineSize = if (system.edge == null || system.edge == CaptionEdge.OUTLINE) rounded(outlineSize * scale) else 0.0,
        outlineColor = edgeColor,
        borderStyle = if (box) BACKGROUND_BOX else OUTLINE,
        backColor = when {
            box -> boxColor
            shadow -> edgeColor
            else -> DEFAULT_BACK_COLOR
        },
        shadowOffset = when {
            box -> rounded(BOX_MARGIN * fontSize * scale / FONT_SIZE)
            shadow -> rounded(SUBTITLE_SHADOW_OFFSET * fontSize * scale / FONT_SIZE)
            else -> 0.0
        },
    )
}

/** An ARGB colour, alpha in the top byte, as mpv's `#AARRGGBB`. */
private fun argb(value: Int) = "#" + value.toUInt().toString(16).uppercase().padStart(8, '0')

private fun hex(value: Int, digits: Int) = value.toString(16).uppercase().padStart(digits, '0')

/** To 3 decimals, so the values read as written ("41.8", not "41.800000000000004"). */
private fun rounded(value: Double) = round(value * 1000) / 1000
