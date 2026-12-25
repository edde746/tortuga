package com.edde746.tortuga.presentation.profiles

import com.edde746.tortuga.data.profile.Profile
import com.edde746.tortuga.data.profile.ProfileRepository
import com.edde746.tortuga.presentation.account.AccountGate
import com.edde746.tortuga.presentation.account.nextTickMillis
import com.edde746.tortuga.presentation.account.remainingText
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.strings.isolate
import com.edde746.tortuga.strings.onLanguageChange
import com.edde746.tortuga.sync.account.AccountException
import com.edde746.tortuga.sync.account.message
import com.edde746.tortuga.sync.engine.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * One profile on the picker.
 *
 * @param initial the name's first letter, drawn on the [avatar] tile.
 * @param locked the profile has a PIN.
 * @param current the profile this process runs as (when the picker was opened to switch).
 * @param badge the mark on the avatar's corner; null for none.
 * @param stateText what the tile says after its name to assistive technologies, each that holds: "Edit profile" while
 *   managing, "Locked with a PIN", "Current profile"; null for none.
 */
data class ProfileTile(
    val id: String,
    val name: String,
    val initial: String,
    val avatar: ProfileAvatar,
    val locked: Boolean,
    val current: Boolean,
    val badge: ProfileBadge?,
    val stateText: String?,
)

/** A [ProfileTile]'s corner mark: the first that holds, in this order. */
enum class ProfileBadge {
    /** The picker is managing profiles: choosing the tile edits it (a pencil). */
    EDIT,

    /** The profile has a PIN (a lock). */
    LOCK,

    /** The profile this process runs as (a check). */
    CURRENT,
}

/**
 * The PIN pad over the picker: a profile's, or a parent's.
 *
 * @param profileId the profile whose PIN is asked; null for a parent's, with no [initial] and [avatar] then.
 * @param title "Enter the PIN for Alice", or "Enter a parent's PIN".
 * @param entered how many digits are in (the pad shows that many dots of [length]).
 * @param error "Wrong PIN. Try again." after a wrong PIN.
 * @param lockedOutText "Too many attempts. Try again in 0:30.", counting down while entry is locked.
 * @param acceptsInput digits can be entered: not locked out and not checking.
 */
data class PinPromptUiState(
    val profileId: String?,
    val title: String,
    val initial: String?,
    val avatar: ProfileAvatar?,
    val entered: Int,
    val length: Int,
    val error: String?,
    val lockedOutText: String?,
    val acceptsInput: Boolean,
) {
    /** The pad's dots, spoken ([pinEnteredText]). */
    val enteredText: String
        get() = pinEnteredText(entered, length)
}

/** A PIN pad's dots as assistive technologies say them: "2 of 4 digits entered". */
internal fun pinEnteredText(entered: Int, length: Int): String = T.profiles.pin.entered(entered.toString(), length.toString())

/**
 * The profile picker ("Who's watching?"). Static labels (Add profile, Manage profiles, Done) come from
 * `T.profiles`.
 *
 * @param title "Who's watching?", or "Manage profiles" while [managing].
 * @param body the profiles, or why there are none ([ProfilePickerBody]).
 * @param managing choosing a profile opens it for editing instead of entering it.
 * @param canClose the picker was opened from the app and can go back to the running profile.
 * @param pinPrompt the PIN pad, while a locked profile is being opened, or a parent's PIN is asked to manage profiles.
 * @param syncStatus the sync status line.
 */
data class ProfilePickerUiState(
    val title: String,
    val body: ProfilePickerBody,
    val managing: Boolean,
    val canClose: Boolean,
    val pinPrompt: PinPromptUiState?,
    val syncStatus: String,
)

/**
 * The picker under its title, the first that applies: a spinner while the account's profiles are still arriving (the
 * first sync after linking a device) ([Loading]), or that they couldn't be loaded ([Failed]); the prompt to create one
 * while the account has none ([Empty]); else the profiles' tiles ([Tiles]). Add profile shows with [Empty] and [Tiles].
 */
sealed interface ProfilePickerBody {
    data object Loading : ProfilePickerBody

    /**
     * [text]: the profiles couldn't be loaded, and the sync status with the reason. [ProfilePickerStore.retry] tries
     * again; [ProfilePickerStore.signOut], unless one runs already ([canSignOut]), leaves an account whose server
     * doesn't come back.
     */
    data class Failed(val text: String, val canSignOut: Boolean) : ProfilePickerBody

    /** [text]: the prompt to create a profile. */
    data class Empty(val text: String) : ProfilePickerBody

    /** [profiles]: the account's profiles, never none. */
    data class Tiles(val profiles: List<ProfileTile>) : ProfilePickerBody
}

/** Where the profile picker goes; called on the main thread. */
interface ProfilePickerHost {
    /** Open the editor for a new profile ([ProfileEditorStore] with no profile id). */
    fun createProfile()

    /** Open the editor for [profileId] (its PIN, or a parent's, was entered where one is asked). */
    fun editProfile(profileId: String)
}

/**
 * The profile picker's store: the account's profiles with their avatars, entering one (its PIN first if it has one,
 * with wrong attempts throttled: [PinThrottle]), and managing them (a locked profile asks for its PIN before its
 * editor opens). Once the account has a kids profile and a profile that isn't one has a PIN, managing is a parent's:
 * adding a profile, and editing a kids profile or one without a PIN, take a parent's PIN ([ParentPins]), or a child could
 * lift its own limits here. Entering a profile makes it the device's profile at the next launch
 * ([com.edde746.tortuga.data.settings.DeviceSetting.ActiveProfileId]); the [AccountGate] then shows the app.
 *
 * Call everything on the main thread; [release] ends it.
 */
class ProfilePickerStore internal constructor(
    private val profiles: ProfileRepository,
    private val gate: AccountGate,
    private val host: ProfilePickerHost,
    parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private var list: List<Profile>? = null
    private var managing = false

    /** The first sync failed and wasn't retried by the user since: the picker says so while the engine goes on trying. */
    private var loadFailed = false

    /** This device knows everything the account had once: without profiles here, the account has none. */
    private var pulled = false
    private var signingOut = false
    private var signOutError: String? = null

    /** An open pad: for [profileId]'s PIN, a parent's when null; a right one runs [unlocked]. */
    private class PinPrompt(val profileId: String?, val unlocked: () -> Unit)

    private val parentPins = ParentPins(profiles, gate.pinThrottle)

    /** The open pad: a check finishing for an earlier one leaves it alone. */
    private var prompt: PinPrompt? = null
    private var digits = ""
    private var pinError: String? = null
    private var checking = false
    private var lockoutJob: Job? = null

    /** When the open pad's lockout ends, while it is locked out. */
    private var lockedUntil: Long? = null

    private val mutableState = MutableStateFlow(buildState())
    val state: StateFlow<ProfilePickerUiState> = mutableState.asStateFlow()

    init {
        scope.onLanguageChange(::publish)
        gate.takeLockedProfile()?.let { id -> openPrompt(id) { gate.enterProfile(id) } }
        scope.launch {
            combine(profiles.observeProfiles(), gate.account.pulled, ::Pair).collect { (profiles, pulled) ->
                list = profiles
                this@ProfilePickerStore.pulled = pulled
                prompt?.let { if (!stands(it)) closePrompt() }
                publish()
                // A brand-new account has no profiles to choose from: straight to creating the first.
                if (profiles.isEmpty() && gate.takeNewAccount()) host.createProfile()
            }
        }
        scope.launch { gate.syncStatus.collect(::onStatus) }
    }

    private fun onStatus(status: SyncStatus) {
        if (status.kind.needsAttention) loadFailed = true
        publish()
    }

    /** A profile tile was chosen: enter it, or edit it while managing, after its PIN or a parent's where one is asked. */
    fun select(profileId: String) {
        if (prompt != null) return
        val profile = list?.firstOrNull { it.id == profileId } ?: return
        val open: () -> Unit = if (managing) ({ host.editProfile(profileId) }) else ({ gate.enterProfile(profileId) })
        when {
            managing && guarded() && (profile.kids || !profile.hasPin) -> openPrompt(null, open)
            profile.hasPin -> openPrompt(profileId, open)
            else -> open()
        }
    }

    fun addProfile() {
        if (prompt != null) return
        if (guarded()) openPrompt(null, host::createProfile) else host.createProfile()
    }

    /** Tries again to load the account's profiles ([ProfilePickerBody.Failed]). */
    fun retry() {
        if (signingOut) return
        loadFailed = false
        signOutError = null
        publish()
        scope.launch { onStatus(gate.syncNow()) }
    }

    /**
     * Signs this device out while the account's profiles can't be loaded ([ProfilePickerBody.Failed]): nothing of the
     * account is here to lose.
     */
    fun signOut() {
        if (signingOut || mutableState.value.body !is ProfilePickerBody.Failed) return
        signingOut = true
        signOutError = null
        publish()
        scope.launch {
            try {
                gate.account.signOut(discardUnsynced = true)
            } catch (e: AccountException) {
                signOutError = e.error.message
            }
            signingOut = false
            publish()
        }
    }

    fun manage() {
        managing = true
        publish()
    }

    fun doneManaging() {
        managing = false
        publish()
    }

    /** Back to the running profile ([ProfilePickerUiState.canClose]). */
    fun close() {
        closePrompt()
        gate.cancelSwitch()
        publish()
    }

    // ---- PIN pad ----------------------------------------------------------------------------------------------------

    /** A digit (0–9) on the pad or the keyboard; the fourth checks the PIN. */
    fun pinDigit(digit: Int) {
        if (digit !in 0..9 || !acceptsInput()) return
        digits += digit.toString()
        pinError = null
        if (digits.length == PIN_LENGTH) check() else publish()
    }

    fun pinBackspace() {
        if (!acceptsInput() || digits.isEmpty()) return
        digits = digits.dropLast(1)
        publish()
    }

    fun cancelPin() {
        closePrompt()
        publish()
    }

    fun release() {
        scope.cancel()
    }

    // ---- Internals --------------------------------------------------------------------------------------------------

    /** Managing profiles takes a parent's PIN: there is a kids profile to guard, and a profile with such a PIN. */
    private fun guarded(): Boolean = list.orEmpty().let { all -> all.any { it.kids } && all.any { !it.kids && it.hasPin } }

    /** Whether what [prompt] asks for is still there: its profile, or for a parent's PIN something to guard. */
    private fun stands(prompt: PinPrompt): Boolean =
        if (prompt.profileId == null) guarded() else list.orEmpty().any { it.id == prompt.profileId }

    private fun openPrompt(profileId: String?, unlocked: () -> Unit) {
        val opened = PinPrompt(profileId, unlocked)
        prompt = opened
        digits = ""
        pinError = null
        checking = false
        scope.launch {
            val locked = if (profileId == null) parentPins.lockedUntil() else gate.pinThrottle.lockedUntil(profileId)
            if (locked != null && prompt === opened) startLockout(locked)
        }
        publish()
    }

    private fun closePrompt() {
        prompt = null
        digits = ""
        pinError = null
        checking = false
        lockoutJob?.cancel()
        lockoutJob = null
        lockedUntil = null
    }

    private fun acceptsInput(): Boolean = prompt != null && !checking && lockoutJob?.isActive != true

    /**
     * Checks the entered PIN. The throttle counts the outcome even if the pad was closed meanwhile (closing it is no
     * free guess); the pad shows it only if it is still the same one. A PIN entered while the profile is locked out (the
     * pad opened before the lockout was read) isn't checked.
     */
    private fun check() {
        val checked = prompt ?: return
        val pin = digits
        checking = true
        publish()
        scope.launch {
            val outcome = if (checked.profileId == null) parentPins.check(pin) else checkProfile(checked.profileId, pin)
            if (prompt !== checked) return@launch
            checking = false
            digits = ""
            when (outcome) {
                PinCheck.Right -> {
                    closePrompt()
                    publish()
                    checked.unlocked()
                }
                is PinCheck.Wrong -> {
                    pinError = T.profiles.pin.wrong
                    outcome.lockedUntil?.let(::startLockout)
                    publish()
                }
                is PinCheck.Locked -> startLockout(outcome.until)
            }
        }
    }

    private suspend fun checkProfile(profileId: String, pin: String): PinCheck {
        val throttle = gate.pinThrottle
        throttle.lockedUntil(profileId)?.let { return PinCheck.Locked(it) }
        if (!profiles.verifyPin(profileId, pin)) return PinCheck.Wrong(throttle.failed(profileId))
        throttle.succeeded(profileId)
        return PinCheck.Right
    }

    private fun startLockout(until: Long) {
        lockoutJob?.cancel()
        lockedUntil = until
        lockoutJob = scope.launch {
            while (true) {
                val now = gate.clock()
                if (now >= until) break
                publish()
                delay(nextTickMillis(until, now))
            }
            lockoutJob = null
            lockedUntil = null
            pinError = null
            publish()
        }
    }

    private fun publish() {
        mutableState.value = buildState()
    }

    private fun buildState(): ProfilePickerUiState {
        val profiles = list
        val current = gate.currentProfileId
        val status = gate.syncStatus.value
        val tiles = profiles.orEmpty().map { profile ->
            val locked = profile.hasPin
            val isCurrent = profile.id == current
            ProfileTile(
                id = profile.id,
                name = profile.name,
                initial = profileInitial(profile.name),
                avatar = ProfileAvatars.forProfile(profile.avatar, profile.id),
                locked = locked,
                current = isCurrent,
                badge = when {
                    managing -> ProfileBadge.EDIT
                    locked -> ProfileBadge.LOCK
                    isCurrent -> ProfileBadge.CURRENT
                    else -> null
                },
                stateText = listOfNotNull(
                    T.profiles.editor.editTitle.takeIf { managing },
                    T.profiles.editor.pinOn.takeIf { locked },
                    T.profiles.current.takeIf { isCurrent },
                ).takeIf { it.isNotEmpty() }?.joinToString(T.detail.listSeparator),
            )
        }
        return ProfilePickerUiState(
            title = if (managing) T.profiles.manageTitle else T.profiles.title,
            body = when {
                profiles == null -> ProfilePickerBody.Loading
                tiles.isEmpty() && !pulled -> if (loadFailed) {
                    ProfilePickerBody.Failed(T.profiles.loadFailed + "\n" + (signOutError ?: status.text), canSignOut = !signingOut)
                } else {
                    ProfilePickerBody.Loading
                }
                tiles.isEmpty() -> ProfilePickerBody.Empty(T.profiles.empty)
                else -> ProfilePickerBody.Tiles(tiles)
            },
            managing = managing,
            canClose = gate.switching,
            pinPrompt = prompt?.let { open -> pad(open, tiles.firstOrNull { it.id == open.profileId }) },
            syncStatus = status.text,
        )
    }

    /** The pad of [prompt], [tile] its profile's; null until that is read. */
    private fun pad(prompt: PinPrompt, tile: ProfileTile?): PinPromptUiState? {
        if (prompt.profileId != null && tile == null) return null
        val lockedUntil = lockedUntil?.takeIf { it > gate.clock() }
        return PinPromptUiState(
            profileId = prompt.profileId,
            title = tile?.let { T.profiles.pin.title(isolate(it.name)) } ?: T.kids.pin.title,
            initial = tile?.initial,
            avatar = tile?.avatar,
            entered = digits.length,
            length = PIN_LENGTH,
            error = pinError.takeIf { lockedUntil == null },
            lockedOutText = lockedUntil?.let { T.profiles.pin.lockedOut(remainingText(it, gate.clock())) },
            acceptsInput = lockedUntil == null && !checking,
        )
    }

    companion object {
        /** Its name on the store probe while its screen shows (test reports read it there). */
        const val KEY: String = "profiles"

        /** Profile PINs are four digits, entered on a pad (TV remotes included). */
        const val PIN_LENGTH: Int = 4
    }
}
