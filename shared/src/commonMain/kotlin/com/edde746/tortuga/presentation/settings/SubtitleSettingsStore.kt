package com.edde746.tortuga.presentation.settings

import dev.edde746.mpv.engine.SubtitleStyle
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.data.settings.DeviceSettings
import com.edde746.tortuga.data.settings.DeviceSettingsRepository
import com.edde746.tortuga.data.settings.SubtitleAppearance
import com.edde746.tortuga.data.settings.SubtitleColor
import com.edde746.tortuga.data.settings.SubtitleOutline
import com.edde746.tortuga.playback.SystemCaptionStyle
import com.edde746.tortuga.playback.SystemMediaAccessibility
import com.edde746.tortuga.playback.of
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.onLanguageChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * This device's subtitle style screen: size, text colour and bold, outline and its colour, a box behind
 * the text, the height above the bottom, and whether styled subtitles take the style too ([SubtitleAppearance]); and
 * where the device has it, their brightness over HDR video ([DeviceSettings.hdrSubtitleBrightness]).
 * Values are never synced; every change is written at once, and the screen and a playing video ([SubtitleStyle])
 * follow the stored values. A step applies to the stored value, so quick steps add up. The preview draws a sample
 * line with the values the player gets: the system's caption style too, where it takes the place of the default look
 * ([SystemMediaAccessibility]), which the page then says. [notice] says when a change can't be stored.
 *
 * Call everything on the main thread; [release] ends it.
 */
class SubtitleSettingsStore internal constructor(
    private val settings: DeviceSettingsRepository,
    /** Subtitles over HDR video can be dimmed here ([DeviceFeatures.hdrSubtitleBrightness]). */
    private val dimsOverHdr: Boolean,
    parentScope: CoroutineScope,
    /** The stored values as already read, which the rows show from the start; null shows the defaults until they are. */
    initial: DeviceSettings? = null,
    /** The app's notice: a change wasn't saved. */
    private val notice: (String) -> Unit,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private var stored: DeviceSettings? = initial

    /** The system's caption style, while its captions are on. */
    private var system: SystemCaptionStyle? = null

    private val mutableState = MutableStateFlow(buildState())
    val state: StateFlow<SubtitleSettingsUiState> = mutableState.asStateFlow()

    init {
        scope.onLanguageChange(::publish)
        scope.launch {
            settings.observe().collect {
                stored = it
                publish()
            }
        }
        scope.launch {
            SystemMediaAccessibility.captionStyleInUse.collect {
                system = it
                publish()
            }
        }
    }

    /** One step up or down ([SettingStepperRow]: a stepper, D-pad left and right); nothing past the row's bounds. */
    fun stepNumber(field: SubtitleNumber, up: Boolean) {
        scope.save(notice) { settings.update(field.setting) { field.spec.stepped(it, up) } }
    }

    /**
     * Sets the choice row [key] ([SettingChoiceRow.id]) to its option [optionId], the stored value's name; an option the
     * row doesn't offer changes nothing.
     */
    fun choose(key: String, optionId: String) {
        when (key) {
            "textColor" -> color(optionId)?.let { write(DeviceSetting.SubtitleTextColor, it) }
            "outline" -> SubtitleOutline.entries.firstOrNull { it.name == optionId }?.let { write(DeviceSetting.SubtitleOutlineThickness, it) }
            "outlineColor" -> color(optionId)?.let { write(DeviceSetting.SubtitleOutlineColor, it) }
            else -> error("Subtitle settings have no choice row $key")
        }
    }

    /** Switches the row [key] ([SettingToggleRow.id]) on or off. */
    fun toggle(key: String, checked: Boolean) {
        val setting = when (key) {
            "bold" -> DeviceSetting.SubtitleBold
            "styledOverride" -> DeviceSetting.SubtitleStyledOverride
            else -> error("Subtitle settings have no switch $key")
        }
        write(setting, checked)
    }

    fun release() {
        scope.cancel()
    }

    private fun color(id: String): SubtitleColor? = SubtitleColor.entries.firstOrNull { it.name == id }

    private fun <T> write(setting: DeviceSetting<T>, value: T) {
        scope.save(notice) { settings.set(setting, value) }
    }

    private fun numberValue(field: SubtitleNumber, values: DeviceSettings): Int = when (field) {
        SubtitleNumber.SIZE -> values.subtitles.sizePercent
        SubtitleNumber.HDR_BRIGHTNESS -> values.hdrSubtitleBrightness
        SubtitleNumber.BACKGROUND -> values.subtitles.backgroundPercent
        SubtitleNumber.POSITION -> values.subtitles.liftPercent
    }

    private fun publish() {
        mutableState.value = buildState()
    }

    private fun buildState(): SubtitleSettingsUiState {
        val settings = stored ?: DeviceSettings.DEFAULT
        val values = settings.subtitles
        val text = T.settings.subtitles
        val style = SubtitleStyle.of(values, system)
        fun number(field: SubtitleNumber, title: String, subtitle: String?) = field.spec.row(title, subtitle, numberValue(field, settings))
        return SubtitleSettingsUiState(
            loading = stored == null,
            title = text.title,
            note = text.note,
            systemStyle = text.systemStyle.takeIf { style != SubtitleStyle.of(values) },
            preview = subtitlePreview(style),
            textHeader = text.textHeader,
            size = number(SubtitleNumber.SIZE, text.size, null),
            textColor = colorRow("textColor", text.textColor, values.textColor),
            hdrBrightness = if (dimsOverHdr) number(SubtitleNumber.HDR_BRIGHTNESS, text.hdrBrightness, text.hdrBrightnessHint) else null,
            bold = SettingToggleRow("bold", text.bold, null, values.bold),
            outlineHeader = text.outlineHeader,
            outline = choiceRow("outline", text.outline, SubtitleOutline.entries.map { it.name to it.label }, values.outline.name),
            outlineColor = if (values.outline == SubtitleOutline.NONE) null else colorRow("outlineColor", text.outlineColor, values.outlineColor),
            background = number(SubtitleNumber.BACKGROUND, text.background, text.backgroundHint),
            positionHeader = text.positionHeader,
            position = number(SubtitleNumber.POSITION, text.position, text.positionHint),
            styledHeader = text.styledHeader,
            styledOverride = SettingToggleRow("styledOverride", text.styledOverride, text.styledOverrideHint, values.styledOverride),
        )
    }

    private fun colorRow(id: String, title: String, selected: SubtitleColor) =
        choiceRow(id, title, SubtitleColor.entries.map { it.name to it.label }, selected.name)

    private fun choiceRow(id: String, title: String, options: List<Pair<String, String>>, selected: String) =
        SettingChoiceRow(id, title, null, options.map { (optionId, label) -> SettingChoiceOption(optionId, label, optionId == selected) })
}

/** The sample line drawn in [style], its lengths as shares of the picture's height. */
private fun subtitlePreview(style: SubtitleStyle): SubtitlePreview {
    val height = SubtitleStyle.SCALED_HEIGHT
    val box = style.borderStyle == SubtitleStyle.BACKGROUND_BOX
    return SubtitlePreview(
        text = T.settings.subtitles.previewText,
        fontSize = style.fontSize / height,
        bold = style.bold,
        textColor = argb(style.color),
        outlineColor = argb(style.outlineColor),
        outlineWidth = style.outlineSize / height,
        boxColor = argb(style.backColor).takeIf { box },
        boxPadding = if (box) style.shadowOffset / height else 0.0,
        shadowColor = argb(style.backColor).takeIf { !box && style.shadowOffset > 0 },
        shadowOffset = if (box) 0.0 else style.shadowOffset / height,
        bottom = SubtitleStyle.MARGIN_Y / height + style.lift,
    )
}

/** mpv's `#AARRGGBB` as a number. */
private fun argb(color: String): Long = color.removePrefix("#").toLong(16)

private val SubtitleColor.label: String
    get() = T.settings.subtitles.colors.let {
        when (this) {
            SubtitleColor.WHITE -> it.white
            SubtitleColor.YELLOW -> it.yellow
            SubtitleColor.GREEN -> it.green
            SubtitleColor.CYAN -> it.cyan
            SubtitleColor.GRAY -> it.gray
            SubtitleColor.BLACK -> it.black
        }
    }

private val SubtitleOutline.label: String
    get() = T.settings.subtitles.outlines.let {
        when (this) {
            SubtitleOutline.NONE -> it.none
            SubtitleOutline.THIN -> it.thin
            SubtitleOutline.THICK -> it.thick
        }
    }

private val SubtitleNumber.setting: DeviceSetting<Int>
    get() = when (this) {
        SubtitleNumber.SIZE -> DeviceSetting.SubtitleSize
        SubtitleNumber.HDR_BRIGHTNESS -> DeviceSetting.HdrSubtitleBrightness
        SubtitleNumber.BACKGROUND -> DeviceSetting.SubtitleBackground
        SubtitleNumber.POSITION -> DeviceSetting.SubtitleLift
    }

private val SubtitleNumber.spec: StepperSpec
    get() = when (this) {
        SubtitleNumber.SIZE -> SIZE_SPEC
        SubtitleNumber.HDR_BRIGHTNESS -> HDR_BRIGHTNESS_SPEC
        SubtitleNumber.BACKGROUND -> BACKGROUND_SPEC
        SubtitleNumber.POSITION -> POSITION_SPEC
    }

// The steppers cover the settings' stored ranges (DeviceSetting).

private val SIZE_SPEC = StepperSpec(min = 50, max = 200, step = 10) { T.settings.value.percent(it.toString()) }

private val HDR_BRIGHTNESS_SPEC = StepperSpec(min = 0, max = 100, step = 5) { T.settings.value.percent(it.toString()) }

private val BACKGROUND_SPEC = StepperSpec(min = 0, max = 100, step = 25) {
    if (it == 0) T.settings.subtitles.backgroundOff else T.settings.value.percent(it.toString())
}

private val POSITION_SPEC = StepperSpec(min = 0, max = 50, step = 5) {
    if (it == 0) T.settings.subtitles.positionBottom else T.settings.value.percent(it.toString())
}
