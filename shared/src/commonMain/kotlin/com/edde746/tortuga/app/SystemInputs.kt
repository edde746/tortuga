package com.edde746.tortuga.app

import com.edde746.tortuga.model.DeviceRegion
import com.edde746.tortuga.playback.SystemMediaAccessibility
import com.edde746.tortuga.strings.InterfaceLocale
import kotlin.concurrent.Volatile

/**
 * The system's settings the shared code follows, which only the platform can read: its languages and formats ([InterfaceLocale]),
 * its region ([DeviceRegion]) and its caption and audio-description settings ([SystemMediaAccessibility]). Each
 * platform reports them all at once ([report]) where its process starts, before anything reads them: Android's
 * Application (a process WorkManager starts for the download worker has no activity), the desktop's `main`, Apple's
 * app launch. Their later changes go to each one's own setter. Building the shared core ([AppBootstrap]) before the
 * report is an error: without it the interface would be in English, every stream's country list ignored and the
 * captions off, whatever the system says.
 */
object SystemInputs {
    /** Whether [report] ran in this process; internal for the tests, which start a case unreported. */
    @Volatile
    internal var reported = false

    /**
     * @param languages the system's preferred languages as BCP 47 tags, most preferred first. Apple's per-app language
     *   comes first among them; Android's goes to [InterfaceLocale.setAppLanguage] instead.
     * @param region the system's region as ISO 3166-1 alpha-2 (`US`, any case); null when the system names none.
     * @param captions captions whenever there is speech; off where the system has no such setting.
     * @param audioDescriptions an audio description of the picture; off where the system has no such setting.
     * @param formatRegion the region whose date, time and number formats the system uses; null where its languages say it.
     * @param hours24 the system's clock has 24 hours, or 12; null where the format region says it.
     */
    fun report(
        languages: List<String>,
        region: String?,
        captions: Boolean,
        audioDescriptions: Boolean,
        formatRegion: String? = null,
        hours24: Boolean? = null,
    ) {
        InterfaceLocale.setSystemLanguages(languages)
        InterfaceLocale.setSystemFormats(formatRegion, hours24)
        DeviceRegion.setSystemRegion(region)
        SystemMediaAccessibility.report(captions, audioDescriptions)
        reported = true
    }

    /** Throws unless the platform has reported: the shared core is about to read the settings. */
    internal fun requireReported() = check(reported) {
        "The platform builds the shared core before it reported the system's settings (SystemInputs.report): " +
            "it would show English, ignore streams' country lists and leave captions off whatever the system says"
    }
}
