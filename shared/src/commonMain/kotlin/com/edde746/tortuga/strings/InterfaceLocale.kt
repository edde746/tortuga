package com.edde746.tortuga.strings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch

/**
 * Which language the interface is in, and the observable behind `T.locale`. The platform reports the system's
 * languages as it starts ([com.edde746.tortuga.app.SystemInputs.report]) and again when they change
 * ([setSystemLanguages]); the running profile's "Interface language" setting, when it isn't "System default", overrides
 * them ([setChosen]). Until a profile runs, the language the system's settings give this app alone ([setAppLanguage])
 * comes before the system's. Either way dates, times and numbers are in the system's formats ([formats], [timeFormat]).
 * The UI redraws itself when [tag] changes and lays out right to left when [isRightToLeft] says so. Main thread only.
 */
object InterfaceLocale {
    private var system: List<String> = emptyList()
    private var app: String? = null
    private var chosen: String? = null

    /** Whether a profile has said its language ([setChosen]) in this process; internal for the tests, which start a case without. */
    internal var profileRan = false

    /** The region whose formats the system uses, and its clock: 24 hours or 12, null for the region's own. */
    private var formatRegion: String? = null
    private var hours24: Boolean? = null

    private val shown = MutableStateFlow(T.locale)

    /**
     * `T.locale` as the UI should see it: a new value means every string changed. Every change of `T.locale` goes
     * through here ([apply], [showStrings]), so it never shows a language the strings have left. A language without a
     * region gets the system's ([withSystemRegion]), so dates and numbers keep the system's formats.
     */
    val tag: StateFlow<String> = shown.asStateFlow()

    /**
     * The languages this build has strings for (`shared/i18n/<tag>.i18n.json`), English first: those a profile can
     * choose.
     */
    val available: List<String> get() = Locales.available

    /**
     * The system's preferred languages as BCP 47 tags, most preferred first. With no chosen language, the interface
     * uses the first of them that has strings ([Locales.hasStrings]: English, any region, or a language of
     * [Locales.available]); if none does, English strings under the first tag's number formats.
     */
    fun setSystemLanguages(tags: List<String>) {
        if (tags == system) return
        system = tags
        apply()
    }

    /**
     * This app's own language in the system's settings (Android 13+), or null for none. It stands before the system's
     * languages only until a profile runs: a language the user picked there has become the running profile's by then
     * ([com.edde746.tortuga.app.AppSession]), and one picked in the app is another profile's, not this one's.
     */
    fun setAppLanguage(tag: String?) {
        if (tag == app) return
        app = tag
        apply()
    }

    /**
     * The locale of dates, times and numbers, as a BCP 47 tag: the language of the strings with the region whose formats
     * the system uses ([setSystemFormats]), as `en-SE` for American English on a system with Swedish formats; `T.locale`
     * itself where the system names no region, or the region would change the language's words (`zh-TW`). Of `T.locale`'s
     * Unicode extension it keeps the digits chosen in the system's settings (`ar-EG-u-nu-latn`, Android's).
     */
    val formats: String
        get() {
            val tag = T.locale.substringBefore(UNICODE_EXTENSION)
            val regional = formatRegion?.let { withRegion(tag, it) } ?: tag
            val digits = T.locale.substringAfter(UNICODE_EXTENSION, "").split('-').zipWithNext().firstOrNull { it.first == "nu" }?.second
            return if (digits == null) regional else "$regional${UNICODE_EXTENSION}nu-$digits"
        }

    /** The times of day's: in [formats], on the system's clock. */
    internal val timeFormat: TimeFormat get() = TimeFormat(formats, hours24)

    /**
     * The formats the system uses whatever its languages: their [region] (`SE`), null for the languages' own, and
     * whether its clock has 24 hours, null for the region's. What is shown takes them as it is next made.
     */
    fun setSystemFormats(region: String?, hours24: Boolean?) {
        formatRegion = region?.takeIf { it.isNotBlank() }?.uppercase()
        this.hours24 = hours24
    }

    /** The profile's interface language, or null for the system's. */
    fun setChosen(tag: String?) {
        if (tag == chosen && profileRan) return
        profileRan = true
        chosen = tag
        apply()
    }

    /** Whether the strings shown for [tag] (default: the current language) are in a right-to-left language. */
    fun isRightToLeft(tag: String = T.locale): Boolean {
        val shown = Locales.resolve(tag)
        return shown.substringBefore('-').lowercase() in RIGHT_TO_LEFT
    }

    /**
     * Shows the strings in [tag] as they stand, past the system's languages and the chosen one: the tests that go
     * through every language, then back to English.
     */
    internal fun showStrings(tag: String) {
        T.locale = tag
        shown.value = T.locale
    }

    private fun apply() {
        val languages = if (profileRan) system else listOfNotNull(app) + system
        showStrings(withSystemRegion(chosen ?: languages.firstOrNull { Locales.hasStrings(it) } ?: languages.firstOrNull() ?: Locales.available[0]))
    }

    /**
     * [tag] with the region of the system's first language that names one, where [tag] is a language (and script)
     * alone: English picked on a British system formats dates as British English does (`en-GB`), German in Switzerland
     * as Swiss German. Left as it is where the region would change the strings shown.
     */
    private fun withSystemRegion(tag: String): String {
        val subtags = tag.split('-')
        if (subtags.size > 2 || (subtags.size == 2 && subtags[1].length != 4)) return tag
        val region = system.firstNotNullOfOrNull(::regionOf) ?: return tag
        return withRegion(tag, region)
    }

    /** [tag]'s language and script with [region]; [tag] itself where that would change the strings shown. */
    private fun withRegion(tag: String, region: String): String {
        val subtags = tag.split('-')
        val language = subtags.take(if (subtags.getOrNull(1)?.length == 4) 2 else 1).joinToString("-")
        val regional = "$language-$region"
        return if (Locales.resolve(regional) == Locales.resolve(tag)) regional else tag
    }

    /** The region subtag of BCP 47 [tag] (`GB` in `en-GB`, `419` in `es-419`, `TW` in `zh-Hant-TW`), or null. */
    private fun regionOf(tag: String): String? = tag.trim().replace('_', '-').split('-').drop(1)
        .takeWhile { it.length > 1 }
        .firstOrNull { (it.length == 2 && it.all(Char::isLetter)) || (it.length == 3 && it.all(Char::isDigit)) }
        ?.uppercase()

    /** What starts a BCP 47 tag's Unicode extension: the calendar, digits and the like asked of the locale. */
    private const val UNICODE_EXTENSION = "-u-"

    // The scripts of the languages this build can show are Arabic only; the rest are for when a language is added.
    private val RIGHT_TO_LEFT = setOf("ar", "fa", "he", "ur", "ps", "sd", "ug", "yi", "dv")
}

/**
 * Runs [reword] in this scope whenever the interface language changes from now on: for a store whose state holds words
 * made in it. In a store's `init`, before its first state's language can have changed.
 */
internal fun CoroutineScope.onLanguageChange(reword: () -> Unit) {
    val worded = InterfaceLocale.tag.value
    launch { InterfaceLocale.tag.dropWhile { it == worded }.collect { reword() } }
}

/** How times of day are written: in [locale], with 24 hours or 12 ([hours24]; null: as the locale's region has it). */
internal data class TimeFormat(val locale: String, val hours24: Boolean?)
