package com.edde746.tortuga

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.Process
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.edde746.mpv.engine.BundledShaders
import dev.edde746.mpv.engine.HardwareDecoder
import dev.edde746.mpv.engine.PlayerEngine
import dev.edde746.mpv.engine.ShaderDirectories
import dev.edde746.mpv.engine.ShaderFiles
import dev.edde746.mpv.engine.ShaderRenderer
import dev.edde746.mpv.engine.android.AndroidEngineOptions
import dev.edde746.mpv.engine.android.MpvEngineEvents
import dev.edde746.mpv.engine.android.MpvPlayerEngine
import dev.edde746.mpv.engine.android.MpvVideoView
import com.edde746.tortuga.app.BundledText
import com.edde746.tortuga.app.PlatformPlayback
import com.edde746.tortuga.app.PlayerUnavailableException
import com.edde746.tortuga.app.SystemAppLanguage
import com.edde746.tortuga.input.InputProfile
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.log.appEngineLog
import com.edde746.tortuga.media.AndroidMediaControls
import com.edde746.tortuga.model.FormFactor
import com.edde746.tortuga.net.WebUrl
import com.edde746.tortuga.output.AndroidPlaybackOutput
import com.edde746.tortuga.output.DeviceOutput
import com.edde746.tortuga.playback.output.OwnMode
import com.edde746.tortuga.playback.output.PlaybackOutputHost
import com.edde746.tortuga.playback.output.VideoCapabilities
import com.edde746.tortuga.players.AndroidPlayerApps
import com.edde746.tortuga.presentation.player.DeviceLevels
import com.edde746.tortuga.presentation.player.MediaControlsHost
import com.edde746.tortuga.presentation.player.PlayerConfig
import com.edde746.tortuga.presentation.settings.DeviceFeatures
import com.edde746.tortuga.ui.app.SaveResult
import com.edde746.tortuga.ui.app.TortugaPlatform
import com.edde746.tortuga.watchnext.WatchNext
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The Compose app's platform on Android phones, tablets, Android TV and Fire TV, one per process
 * ([TortugaApplication]). The activity on screen attaches itself as [activity] for what needs one: launching other
 * apps, leaving, the display mode, and its [pictureInPicture]. Phones and tablets are both [FormFactor.HANDHELD]; the
 * window's size picks their layout.
 *
 * Every playback gets its own engine ([createPlayback]), shows in the media session ([mediaControls]) and follows the
 * output plan ([AndroidPlaybackOutput]).
 */
internal class AndroidPlatform(context: Context) : TortugaPlatform {
    private val context: Context = context.applicationContext

    /** The activity showing the app, while one does. */
    var activity: Activity? = null

    /** More mpv options for every engine, applied last. Only debug launches set them (test runs pass `ao=null`). */
    var mpvOptions: Map<String, String> = emptyMap()

    /** Every new engine's events ([AndroidEngineOptions.events]). Only a debug launch's perf marks set them. */
    var mpvEvents: MpvEngineEvents? = null

    override val formFactor: FormFactor = if (isTelevision(this.context)) FormFactor.TV else FormFactor.HANDHELD

    /** Coil's own folder in the app's cache, which only this app can read and the system may clear. */
    override val artworkCacheDirectory = File(this.context.cacheDir, "image_cache")

    val isTelevision: Boolean get() = formFactor == FormFactor.TV

    /** The activity's picture-in-picture, while an activity shows. */
    var pictureInPicture: PictureInPicture? = null

    /** The activity's player orientation (phones turn the player to landscape), while an activity shows. */
    var playerOrientation: PlayerOrientation? = null

    /** The activity is in picture-in-picture: the player shows only its video. Compose state. */
    override var inPictureInPicture: Boolean by mutableStateOf(false)

    /** The playback asks for the display to stay awake ([PlatformPlayback.keepDisplayAwake]). Compose state. */
    private var keepScreenOn by mutableStateOf(false)

    /**
     * An assistive technology that moves through the controls one at a time runs ([assistsThroughControls]): TalkBack's
     * touch exploration, or an accessibility tool such as Switch Access or Voice Access. The player keeps its controls up
     * meanwhile. Compose state, following the system's services.
     */
    override var assistiveTechnology: Boolean by mutableStateOf(false)
        private set

    /**
     * The user's Time to take action for controls, or what an enabled service asks for, zero when neither does: the
     * player's controls stay at least that long. Compose state, following the system's services.
     */
    override var controlsTimeout: Duration by mutableStateOf(Duration.ZERO)
        private set

    init {
        val accessibility = this.context.getSystemService(AccessibilityManager::class.java)
        fun readAccessibility() {
            assistiveTechnology = assistsThroughControls(
                accessibility.isTouchExplorationEnabled,
                accessibility.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map {
                    AssistiveService(
                        tool = if (Build.VERSION.SDK_INT >= 31) it.isAccessibilityTool else null,
                        speaks = it.feedbackType and SPOKEN_FEEDBACK != 0,
                        followsContent = it.eventTypes and CONTENT_EVENTS != 0,
                    )
                },
            )
            controlsTimeout = if (Build.VERSION.SDK_INT >= 29) {
                accessibility.getRecommendedTimeoutMillis(0, AccessibilityManager.FLAG_CONTENT_CONTROLS).milliseconds
            } else {
                Duration.ZERO
            }
        }
        readAccessibility()
        accessibility.addAccessibilityStateChangeListener { readAccessibility() }
        accessibility.addTouchExplorationStateChangeListener { readAccessibility() }
        // The enabled services and the time to take action change together here; before Android 13 only the switches
        // above tell.
        if (Build.VERSION.SDK_INT >= 33) accessibility.addAccessibilityServicesStateChangeListener { readAccessibility() }
    }

    override val playerConfig: PlayerConfig = PlayerConfig.defaults(
        if (formFactor == FormFactor.TV) InputProfile.TV else InputProfile.TOUCH,
        ViewConfiguration.getDoubleTapTimeout().toLong(),
    )

    /** A phone's or tablet's brightness and media volume, for the player's swipes; a TV has no swipes. */
    override val deviceLevels: DeviceLevels? = if (isTelevision) null else AndroidDeviceLevels(this.context) { activity?.window }

    /** Android 13+'s per-app language ([AndroidAppLanguage]); none before. */
    override val appLanguage: SystemAppLanguage? = if (Build.VERSION.SDK_INT >= 33) AndroidAppLanguage(this.context) else null

    /** The media session every playback shows in (notification, lock screen, media keys). */
    val mediaControls: AndroidMediaControls by lazy { AndroidMediaControls(this.context, playerConfig.steps.seekSeconds) }

    private val ownDisplayMode = OwnMode()

    /** The playback [createPlayback] made last, until it is released; null between playbacks. */
    var playback: PlatformPlayback? = null
        private set

    /**
     * A playback on an engine of its own. Libmpv missing from the install (an APK for another ABI, a split missing) or
     * not loading fails with [PlayerUnavailableException].
     */
    override fun createPlayback(): PlatformPlayback {
        // mpv's TLS trusts the engine's default roots: those of the app's network security config, as its HTTP client.
        val mpv = try {
            MpvPlayerEngine(
                context,
                AndroidEngineOptions {
                    extraOptions = mpvOptions
                    tv = isTelevision
                    events = mpvEvents
                    log = appEngineLog
                },
            )
        } catch (e: LinkageError) {
            // The engine's classes load libmpv as they initialise: the library missing or broken, they stay failed.
            throw PlayerUnavailableException(e)
        }
        val playback = object : PlatformPlayback {
            override val engine: PlayerEngine = mpv
            override val hardwareDecoder = HardwareDecoder.ANDROID
            override val mediaControls: MediaControlsHost = this@AndroidPlatform.mediaControls
            override val output: PlaybackOutputHost = AndroidPlaybackOutput(context, mpv, isTelevision, { activity?.window }, ownDisplayMode) {
                this@AndroidPlatform.mediaControls.displaySwitching = it
            }

            override fun setHdrSubtitleBrightness(percent: Int) = mpv.setHdrSubtitleBrightness(percent)

            override fun keepDisplayAwake(awake: Boolean) {
                keepScreenOn = awake
            }

            override fun release() {
                if (this@AndroidPlatform.playback === this) this@AndroidPlatform.playback = null
            }
        }
        this.playback = playback
        return playback
    }

    override fun deviceFeatures(): DeviceFeatures = DeviceOutput.features(context, isTelevision)

    /**
     * Half the device's memory: Android names no limit for an app's native memory, and the system and its other apps
     * hold about as much. A 32-bit process has half its 4 GB of addresses at most.
     */
    override val appMemoryBytes: Long by lazy {
        val memory = ActivityManager.MemoryInfo().also(this.context.getSystemService(ActivityManager::class.java)::getMemoryInfo)
        val half = memory.totalMem / 2
        if (Process.is64Bit()) half else half.coerceAtMost(2L shl 30)
    }

    override fun videoCapabilities(): VideoCapabilities = DeviceOutput.videoCapabilities(context)

    /**
     * Player apps: every app that plays video, started with its intent extras; results come back to [MainActivity].
     * None in a build that opens no video in other apps, whose APK leaves [AndroidPlayerApps] out (R8).
     */
    override val playerApps: AndroidPlayerApps? = if (BuildConfig.OPENS_VIDEO_IN_OTHER_APPS) AndroidPlayerApps(this.context) else null

    /** An installed player app's launcher icon; nothing for the chooser and custom players. */
    @Composable
    override fun PlayerAppIcon(playerId: String, modifier: Modifier) {
        playerApps?.Icon(playerId, modifier)
    }

    /**
     * mpv's video and subtitle planes ([MpvVideoView]) under the player's controls, one view per engine. The view stays
     * bound to its engine after the playback releases it, so a late `surfaceDestroyed` waits for the engine's teardown
     * to move mpv off the Surface.
     * While it is shown the system bars are hidden (immersive, back by a swipe): the player always fills the screen,
     * and the view reaches under the display cutout the app's content keeps clear of (PlayerScreen lays the video out
     * to the display's edges). The window behind it turns black meanwhile, as the video's own letterbox is, instead of
     * showing the app's background where the view doesn't cover it yet (the player fading in). The view keeps the screen
     * on while the playback asks ([keepScreenOn]): its window has `FLAG_KEEP_SCREEN_ON` only while the view is attached
     * and shown, in picture in picture too, so leaving the player or the app lets the display sleep as well. A phone
     * turns to landscape while it is shown, but for a video taller than wide ([PlayerOrientation]).
     */
    @Composable
    override fun VideoSurface(engine: PlayerEngine, modifier: Modifier) {
        val activity = LocalActivity.current
        DisposableEffect(activity) {
            val window = activity?.window
            val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            val background = window?.decorView?.background
            window?.decorView?.setBackgroundColor(Color.BLACK)
            val orientation = playerOrientation
            orientation?.playerShown()
            onDispose {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                window?.decorView?.background = background
                orientation?.playerHidden()
            }
        }
        key(engine) {
            AndroidView(
                factory = {
                    MpvVideoView(it).apply {
                        setEngine(engine as MpvPlayerEngine)
                        onPictureChanged = { width, height -> pictureInPicture?.onPicture(this, width, height) }
                        onTallChanged = { tall -> playerOrientation?.videoShown(tall) }
                    }
                },
                modifier = modifier,
                update = { it.keepScreenOn = keepScreenOn },
            )
        }
    }

    /** The player always fills the screen on Android; the store never asks. */
    override fun setFullscreen(fullscreen: Boolean) = Unit

    /**
     * Opens the web link [url] in the app that handles it: YouTube links in the YouTube app where it claims them, the
     * rest in the browser ([opens]). A TV without a browser may still have YouTube, which takes `vnd.youtube:` links,
     * but for a build that opens no video in other apps; with no app at all it returns false, and the app shows the link
     * as a QR code for a phone. Anything but an `http`/`https` link is refused ([WebUrl.isWeb]).
     */
    override fun openUrl(url: String): Boolean {
        if (!WebUrl.isWeb(url)) {
            Log.w(TAG) { "Not opening a link with scheme ${WebUrl.scheme(url)}" }
            return false
        }
        val activity = activity ?: return false
        if (opens(activity, Intent(Intent.ACTION_VIEW, Uri.parse(url)))) return true
        if (BuildConfig.OPENS_VIDEO_IN_OTHER_APPS) {
            val youTube = youTubeId(url)
            if (youTube != null && start(activity, Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$youTube")))) return true
        }
        // The URL itself may carry an addon's key: log only where it points.
        Log.w(TAG) { "No app opens ${Uri.parse(url).scheme}://${Uri.parse(url).host}" }
        return false
    }

    override fun setClipboardText(text: String, sensitive: Boolean) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(null, text)
        // Android 13+ shows a copy's preview unless it is marked sensitive.
        if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        clipboard.setPrimaryClip(clip)
    }

    /** Phones and tablets have the system's share sheet; TVs have none to speak of (the room's QR code serves there). */
    override val canShare: Boolean get() = !isTelevision

    override fun share(text: String) {
        val activity = activity ?: return
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        start(activity, Intent.createChooser(send, null))
    }

    /** The document picker (Settings → Export and import); its answers come back to [MainActivity]. */
    val files: AndroidFiles = AndroidFiles(this.context)

    /**
     * Phones and tablets. Not a TV: of the boxes checked (2026-10-11), Fire TV has no document picker, Google TV only the
     * framework's stub ("You don't have an app that can do this"), and the SHIELD's DocumentsUI can't reach its name
     * field or Save with a remote.
     */
    override val hasFileDialogs: Boolean get() = !isTelevision

    /** Android TV's Watch Next row, where the running profile's Continue Watching shows; none on phones, tablets and Fire TV ([WatchNext.create]). */
    override val homeScreen: WatchNext? = WatchNext.create(this.context)

    override fun saveFile(fileName: String, text: String, done: (SaveResult) -> Unit) = files.save(fileName, text, done)

    /**
     * The files under [folder] in the APK's assets, at any depth: an asset folder lists its entries, a file (or a path
     * that isn't there) none.
     */
    override fun bundledTexts(folder: String): List<BundledText> {
        val assets = context.assets
        fun under(path: String, relative: String): List<BundledText> {
            val entries = assets.list(path).orEmpty()
            if (entries.isEmpty()) return listOf(BundledText(relative, assets.open(path).use { it.readBytes().decodeToString() }))
            return entries.flatMap { under("$path/$it", "$relative/$it") }
        }
        return assets.list(folder).orEmpty().flatMap { under("$folder/$it", it) }.sortedBy { it.path }
    }

    override fun openFile(opened: (name: String, text: String) -> Unit, failed: () -> Unit) = files.open(opened, failed)

    /**
     * The player's shaders, run by mpv's GL vo on OpenGL ES ([ShaderRenderer.OPENGL_ES]). mpv reads files, not the APK's
     * assets, so each shipped one ([SHADER_ASSETS]) is copied out (checked against the APK's) before it first runs,
     * off the main thread; the imported ones are kept with the app's files. Earlier versions kept the copies in a
     * folder per version code there, which the first copy deletes.
     */
    override val shaderFiles: ShaderFiles = File(this.context.noBackupFilesDir, SHADER_ASSETS).let { copies ->
        val earlierCopies = lazy { copies.listFiles { file -> file.isDirectory && file.name.all(Char::isDigit) }?.forEach { it.deleteRecursively() } }
        ShaderDirectories(
            ShaderRenderer.OPENGL_ES,
            BundledShaders.Packaged { path ->
                earlierCopies.value
                context.assets.open("$SHADER_ASSETS/$path").use { it.readBytes() }
            },
            cacheDirectory = copies.path,
            customDirectory = File(this.context.filesDir, SHADER_ASSETS).path,
        )
    }

    override fun exit() {
        activity?.finish()
    }

    /**
     * Starts [intent]; false when no app takes it, or when the system refuses it (`FileUriExposedException`,
     * `SecurityException`), which is logged by its class only: its message can carry the link.
     */
    private fun start(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (e: RuntimeException) {
        Log.w(TAG) { "The system refused to start ${intent.action}: ${e::class.simpleName}" }
        false
    }

    /**
     * Starts [view] in the app that takes it, unless only Android TV's framework stubs would ([isTvStub]). From
     * Android 11 an app that claims the link itself comes first (the system tells it from the browsers, which alone are
     * in this app's sight), then a browser where there is one; before Android 11 every app is in sight.
     */
    private fun opens(activity: Activity, view: Intent): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        start(activity, Intent(view).addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)) || (hasBrowser(activity) && start(activity, view))
    } else {
        activity.packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).any { !isTvStub(it.activityInfo.packageName) } &&
            start(activity, view)
    }

    private companion object {
        const val TAG = "AndroidPlatform"

        /** The asset folder of the shaders the app ships, by preset (`nvscaler/`, `artcnn/`, `anime4k/`). */
        const val SHADER_ASSETS = "shaders"

        /** The video id of a `youtube.com/watch?v=` or `youtu.be/` link. */
        fun youTubeId(url: String): String? {
            val uri = Uri.parse(url)
            val host = uri.host?.removePrefix("www.")?.removePrefix("m.") ?: return null
            return when (host) {
                "youtube.com" -> uri.getQueryParameter("v")
                "youtu.be" -> uri.lastPathSegment
                else -> null
            }?.takeIf { it.isNotBlank() }
        }
    }
}

/**
 * Android TV and Fire TV: the television UI mode, or a TV's system feature where a box or projector runs in the normal
 * UI mode ([isTelevision] of its features).
 */
internal fun isTelevision(context: Context): Boolean {
    val packages = context.packageManager
    return isTelevision(
        televisionUiMode = context.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION,
        features = (TV_FEATURES + PackageManager.FEATURE_AUTOMOTIVE).filterTo(mutableSetOf(), packages::hasSystemFeature),
    )
}

/**
 * A TV: the television UI mode, or one of [TV_FEATURES] among the system's [features]; never a car
 * ([PackageManager.FEATURE_AUTOMOTIVE]), whose image can carry a stray leanback flag. A missing touchscreen alone says
 * nothing: desktops and other remote-less hardware have none either.
 */
internal fun isTelevision(televisionUiMode: Boolean, features: Set<String>): Boolean =
    PackageManager.FEATURE_AUTOMOTIVE !in features && (televisionUiMode || TV_FEATURES.any { it in features })

/** The system features only a TV declares: Android TV's leanback, the television type, Amazon's Fire TV. */
@Suppress("DEPRECATION")
private val TV_FEATURES = listOf(PackageManager.FEATURE_LEANBACK, PackageManager.FEATURE_TELEVISION, "amazon.hardware.fire_tv")

/** A browser is installed (TVs often have none): an app other than Android TV's framework stubs ([isTvStub]) opens [BROWSER_PROBE]. */
internal fun hasBrowser(context: Context): Boolean =
    context.packageManager.queryIntentActivities(BROWSER_PROBE, PackageManager.MATCH_DEFAULT_ONLY).any { !isTvStub(it.activityInfo.packageName) }

/**
 * A web link as a browser takes it (the manifest's `<queries>` put the browsers in sight); made on first use, so
 * nothing here touches the framework before a browser is looked for.
 */
private val BROWSER_PROBE: Intent by lazy { Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE) }

/**
 * [packageName] is Android TV's stand-in for the apps a TV may lack (`Stubs$BrowserStub` for the browser), which takes
 * a browser's links on a TV without one only to say that no app opens them: AOSP's
 * `com.android.tv.frameworkpackagestubs`, or the `com.google.android.tv.` one some Google builds of Android TV ship.
 */
internal fun isTvStub(packageName: String): Boolean = packageName.endsWith(".frameworkpackagestubs")

/**
 * An enabled accessibility service as [assistsThroughControls] weighs it: whether it is marked an accessibility tool
 * ([tool]; null before Android 12, which has no such mark), whether it speaks or gives braille ([speaks]), whether it
 * follows the screen's content as it scrolls or changes ([followsContent]).
 */
internal class AssistiveService(val tool: Boolean?, val speaks: Boolean, val followsContent: Boolean)

/**
 * Whether someone moves through the controls one at a time, at their own pace: touch exploration is on (TalkBack), or
 * an accessibility tool speaks the screen or follows its content (Switch Access, Voice Access scan or label what is on
 * screen). A password manager, launcher or button remapper that watches the screen is no accessibility tool. Before
 * Android 12 nothing tells such an app from a tool, so only a service that speaks counts there.
 */
internal fun assistsThroughControls(touchExploration: Boolean, services: List<AssistiveService>): Boolean =
    touchExploration || services.any {
        when (it.tool) {
            null -> it.speaks
            true -> it.speaks || it.followsContent
            false -> false
        }
    }

private const val SPOKEN_FEEDBACK = AccessibilityServiceInfo.FEEDBACK_SPOKEN or AccessibilityServiceInfo.FEEDBACK_BRAILLE

private const val CONTENT_EVENTS = AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
