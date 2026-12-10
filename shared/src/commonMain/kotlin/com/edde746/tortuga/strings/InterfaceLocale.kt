package com.edde746.tortuga.strings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Which language the interface is in, and the observable behind `T.locale`. The platform reports the system's
 * languages as it starts ([com.edde746.tortuga.app.SystemInputs.report]) and again when they change
 * ([setSystemLanguages]); the running profile's "Interface language" setting, when it isn't "System default", overrides
 * them ([setChosen]). Either way dates, times and numbers follow the system's region ([tag]). The UI redraws itself when
 * [tag] changes and lays out right to left when [isRightToLeft] says so. Main thread only.
 */
object InterfaceLocale {
    private var system: List<String> = emptyList()
    private var chosen: String? = null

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

    /** The profile's interface language, or null for the system's. */
    fun setChosen(tag: String?) {
        if (tag == chosen) return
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
        showStrings(withSystemRegion(chosen ?: system.firstOrNull { Locales.hasStrings(it) } ?: system.firstOrNull() ?: Locales.available[0]))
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
        val regional = "$tag-$region"
        return if (Locales.resolve(regional) == Locales.resolve(tag)) regional else tag
    }

    /** The region subtag of BCP 47 [tag] (`GB` in `en-GB`, `419` in `es-419`, `TW` in `zh-Hant-TW`), or null. */
    private fun regionOf(tag: String): String? = tag.trim().replace('_', '-').split('-').drop(1)
        .takeWhile { it.length > 1 }
        .firstOrNull { (it.length == 2 && it.all(Char::isLetter)) || (it.length == 3 && it.all(Char::isDigit)) }
        ?.uppercase()

    // The scripts of the languages this build can show are Arabic only; the rest are for when a language is added.
    private val RIGHT_TO_LEFT = setOf("ar", "fa", "he", "ur", "ps", "sd", "ug", "yi", "dv")
}
