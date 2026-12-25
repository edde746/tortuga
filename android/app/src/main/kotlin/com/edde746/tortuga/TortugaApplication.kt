package com.edde746.tortuga

import android.app.Application
import android.app.LocaleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.text.format.DateFormat
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.CaptioningManager
import dev.edde746.mpv.engine.android.MpvPlayerEngine
import com.edde746.tortuga.app.AppBootstrap
import com.edde746.tortuga.app.AppSession
import com.edde746.tortuga.app.BuildFlavor
import com.edde746.tortuga.app.RootSession
import com.edde746.tortuga.app.SystemInputs
import com.edde746.tortuga.downloads.android.AndroidDownloads
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.media.PlaybackNotification
import com.edde746.tortuga.model.DeviceRegion
import com.edde746.tortuga.playback.CaptionEdge
import com.edde746.tortuga.playback.SystemCaptionStyle
import com.edde746.tortuga.playback.SystemMediaAccessibility
import com.edde746.tortuga.strings.InterfaceLocale
import com.edde746.tortuga.ui.probe.LayoutProbe
import com.edde746.tortuga.ui.probe.PerfProbe
import com.edde746.tortuga.ui.probe.StoreProbe

/**
 * The process: one [platform], and the product ([product], built when the first activity shows it, or when the
 * download worker needs its queue) or a debug build's [testLaunch]. Both outlive the activity, so a recreated or
 * relaunched activity shows the app as it was. The process hears the system's settings ([SystemInputs]) and the
 * default network ([network]) from its start, whatever starts it, and has one downloads host ([downloads]) for every
 * graph with downloads. A product whose start failed goes ([closeProduct]); the next [product] builds it again. Main
 * thread.
 */
class TortugaApplication : Application() {
    internal val platform: AndroidPlatform by lazy { AndroidPlatform(this) }

    internal val signIn: AndroidSignInPlatform by lazy { AndroidSignInPlatform(this) { platform.activity } }

    /** As shown in About. */
    internal val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "dev" }

    /**
     * Where this build is distributed: -Ptortuga.flavor (android/app/build.gradle.kts), whose
     * BuildConfig.OPENS_VIDEO_IN_OTHER_APPS must be the flavor's own: it decides what the APK holds.
     */
    internal val flavor: BuildFlavor = BuildFlavor.valueOf(BuildConfig.BUILD_FLAVOR).also {
        check(it.opensVideoInOtherApps == BuildConfig.OPENS_VIDEO_IN_OTHER_APPS) {
            "BuildConfig.OPENS_VIDEO_IN_OTHER_APPS is ${BuildConfig.OPENS_VIDEO_IN_OTHER_APPS}, $it's is ${it.opensVideoInOtherApps}"
        }
    }

    private var productApp: ProductApp? = null

    // A debug launch may slow the product's start; the download worker's product starts as the product does.
    internal val product: ProductApp
        get() = productApp ?: ProductApp(this, platform, signIn, version, flavor, network, downloads, testLaunch?.slowStartMillis ?: 0)
            .also { productApp = it }

    /** Ends the product, whose start failed: the next [product] builds it again, on the database as it is then. */
    internal fun closeProduct() {
        productApp?.close()
        productApp = null
    }

    /** The default network, for every shared core in the process (from [onCreate] on). */
    internal val network: ProcessNetwork by lazy {
        ProcessNetwork(this) { listOfNotNull(productApp?.boot, testLaunch?.boot) }
    }

    /** Downloads' platform and worker host; the worker builds the product through it when the process has no graph. */
    internal val downloads: AndroidDownloads by lazy {
        AndroidDownloads(this, platform.formFactor, network.vpn, { platform.activity }) { product }
    }

    /** The debug launch the activity shows, if any; each fresh launch replaces it. */
    internal var testLaunch: TestLaunch? = null

    override fun onCreate() {
        super.onCreate()
        Log.sink = Log.Sink { level, tag, message, error ->
            val priority = when (level) {
                Log.Level.DEBUG -> android.util.Log.DEBUG
                Log.Level.INFO -> android.util.Log.INFO
                Log.Level.WARN -> android.util.Log.WARN
                Log.Level.ERROR -> android.util.Log.ERROR
            }
            android.util.Log.println(priority, tag, if (error != null) "$message\n$error" else message)
        }
        // A paused playback's notification outlives the process: no playback is left for its Play.
        PlaybackNotification(this).cancel()
        reportSystemInputs()
        network.start()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The system's languages or region changed, or this app's language in the system settings (Android 13+).
        InterfaceLocale.setAppLanguage(appLanguage())
        InterfaceLocale.setSystemLanguages(languages(newConfig))
        reportFormats()
        DeviceRegion.setSystemRegion(systemRegion())
    }

    /** Android's memory pressure narrows every playing engine's demuxer cache ([MpvPlayerEngine.trimMemory]). */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MpvPlayerEngine.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        MpvPlayerEngine.trimMemory(TRIM_MEMORY_RUNNING_LOW)
    }

    /**
     * The system's settings the shared code follows ([SystemInputs]), as the process starts: the activity, or WorkManager
     * for the download worker without one. The languages, the region and the 24-hour clock again on each configuration
     * change, the clock also when its setting changes (which the system says as a change of the time); Caption
     * preferences' switch and, on Android 13+, Audio description (for the track choice) again whenever either changes,
     * and Caption size and style (for the subtitles' look) whenever it changes.
     */
    private fun reportSystemInputs() {
        val captioning = getSystemService(CaptioningManager::class.java)
        val accessibility = getSystemService(AccessibilityManager::class.java)
        fun audioDescriptions() = Build.VERSION.SDK_INT >= 33 && accessibility.isAudioDescriptionRequested
        InterfaceLocale.setAppLanguage(appLanguage())
        SystemInputs.report(languages(resources.configuration), systemRegion(), captioning.isEnabled, audioDescriptions())
        reportFormats()
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = reportFormats()
        }, IntentFilter(Intent.ACTION_TIME_CHANGED))
        SystemMediaAccessibility.reportCaptionStyle(captionStyle(captioning))
        fun reportMediaAccessibility() = SystemMediaAccessibility.report(captioning.isEnabled, audioDescriptions())
        captioning.addCaptioningChangeListener(object : CaptioningManager.CaptioningChangeListener() {
            override fun onEnabledChanged(enabled: Boolean) = reportMediaAccessibility()

            override fun onUserStyleChanged(userStyle: CaptioningManager.CaptionStyle) =
                SystemMediaAccessibility.reportCaptionStyle(captionStyle(captioning))

            override fun onFontScaleChanged(fontScale: Float) = SystemMediaAccessibility.reportCaptionStyle(captionStyle(captioning))
        })
        if (Build.VERSION.SDK_INT >= 33) accessibility.addAudioDescriptionRequestedChangeListener(mainExecutor) { reportMediaAccessibility() }
    }

    /**
     * Caption size and style: each part the user's style leaves unset stays null. Raised and depressed edges draw as a
     * shadow, as a drop shadow does. The typeface isn't followed: the player's subtitles draw only the fonts it bundles.
     */
    private fun captionStyle(captioning: CaptioningManager): SystemCaptionStyle {
        val style = captioning.userStyle
        return SystemCaptionStyle(
            textScale = captioning.fontScale.toDouble(),
            textColor = style.foregroundColor.takeIf { style.hasForegroundColor() },
            backgroundColor = style.backgroundColor.takeIf { style.hasBackgroundColor() },
            edge = if (!style.hasEdgeType()) {
                null
            } else {
                when (style.edgeType) {
                    CaptioningManager.CaptionStyle.EDGE_TYPE_NONE -> CaptionEdge.NONE
                    CaptioningManager.CaptionStyle.EDGE_TYPE_OUTLINE -> CaptionEdge.OUTLINE
                    else -> CaptionEdge.SHADOW
                }
            },
            edgeColor = style.edgeColor.takeIf { style.hasEdgeColor() },
        )
    }

    /** The system's languages, most preferred first: not [configuration]'s on Android 13+, which starts with this app's own. */
    private fun languages(configuration: Configuration): List<String> {
        val locales = if (Build.VERSION.SDK_INT >= 33) getSystemService(LocaleManager::class.java).systemLocales else configuration.locales
        return List(locales.size()) { locales[it].toLanguageTag() }
    }

    /** This app's own language in the system's settings (Android 13+), or null for none. */
    private fun appLanguage(): String? =
        if (Build.VERSION.SDK_INT >= 33) getSystemService(LocaleManager::class.java).applicationLocales.takeUnless { it.isEmpty }?.get(0)?.toLanguageTag() else null

    /** The languages name their formats' region; the clock's 24 hours or 12 is a setting of its own. */
    private fun reportFormats() = InterfaceLocale.setSystemFormats(region = null, hours24 = DateFormat.is24HourFormat(this))

    /**
     * The system's region, for streams' country lists: its first language's country. Not this process's locales, which
     * Android 13+ starts with the app's own language when the user picks one in the system settings.
     */
    private fun systemRegion(): String? {
        val locales = if (Build.VERSION.SDK_INT >= 33) getSystemService(LocaleManager::class.java).systemLocales else Resources.getSystem().configuration.locales
        return locales[0]?.country
    }
}

/**
 * What a debug build's launch intent asks for beyond the product (the test harness): a dev session instead of the
 * product, more mpv options, a test report, perf marks. `testLaunch(application, intent)` reads it from the extras
 * (src/debug); in release builds it returns null (src/release), so they contain none of it.
 */
internal interface TestLaunch {
    /** The launch runs no product: a dev session instead, or extras that can't run, which end the launch. */
    val dev: Boolean

    /** The dev session's shared core, once it is built; null for a launch of the product. */
    val boot: AppBootstrap?

    /** The dev session's app once it has started; null before. Compose state. */
    val devApp: AppSession?

    /** The product's start takes this many milliseconds longer at its account step (`--dev-slow-start`); 0 otherwise. */
    val slowStartMillis: Long

    /** Collects where the named controls are and which has focus, for the report; null without a report. */
    val probe: LayoutProbe?

    /** The account screens' stores on screen, for the report; null without a report. */
    val storeProbe: StoreProbe?

    /** Marks when the screens first draw their content, for the perf runs; null without `perf`. */
    val perfProbe: PerfProbe?

    /** The product runs: the report samples its account shell. */
    fun attachProduct(root: RootSession)

    /** An activity event (start, stop, a rotation), for the report. */
    fun event(name: String, detail: Map<String, Any?> = emptyMap())

    /** The launch is over (its activity finished): ends the dev session and the report. */
    fun close()
}
