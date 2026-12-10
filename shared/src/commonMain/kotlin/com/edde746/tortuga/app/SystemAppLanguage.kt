package com.edde746.tortuga.app

import kotlinx.coroutines.flow.StateFlow

/**
 * The system's own setting of this app's interface language (Android 13+'s per-app language, in the system's app
 * settings): [picked] is its language, a BCP 47 tag, or null for the system's languages, as it is now and as the user
 * changes it there; [pick] sets it. The running profile's Interface language follows a change the user made there, and
 * a pick in the app's settings writes it ([AppSession]). Main thread only.
 */
interface SystemAppLanguage {
    val picked: StateFlow<String?>

    fun pick(tag: String?)
}
