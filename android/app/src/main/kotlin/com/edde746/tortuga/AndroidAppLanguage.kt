package com.edde746.tortuga

import android.app.LocaleManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.annotation.RequiresApi
import com.edde746.tortuga.app.SystemAppLanguage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Android 13+'s per-app language (the system's app settings → Language: [LocaleManager.getApplicationLocales]): its
 * first language, or null for the system's, read again at each configuration change, which a change there brings.
 */
@RequiresApi(33)
internal class AndroidAppLanguage(context: Context) : SystemAppLanguage {
    private val locales = context.getSystemService(LocaleManager::class.java)
    private val current = MutableStateFlow(read())
    override val picked: StateFlow<String?> = current.asStateFlow()

    init {
        context.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                current.value = read()
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {}
        })
    }

    override fun pick(tag: String?) {
        locales.applicationLocales = if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
    }

    private fun read(): String? = locales.applicationLocales.takeUnless { it.isEmpty }?.get(0)?.toLanguageTag()
}
