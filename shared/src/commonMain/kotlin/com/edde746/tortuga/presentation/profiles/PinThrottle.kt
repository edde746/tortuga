package com.edde746.tortuga.presentation.profiles

import com.edde746.tortuga.data.profile.ProfileRepository
import com.edde746.tortuga.data.settings.DeviceSetting
import com.edde746.tortuga.data.settings.DeviceSettingsRepository
import com.edde746.tortuga.data.settings.PinLockout

/**
 * Slows down guessing a PIN, per PIN entry (a profile's id, or [PARENT] for a parent's PIN) on this device: [FREE_ATTEMPTS]
 * wrong PINs in a row are free, then each wrong PIN locks that entry for [FIRST_LOCKOUT_MILLIS], doubling up to
 * [MAX_LOCKOUT_MILLIS]. A right PIN clears the count. The counts and lockouts are kept in a device setting
 * ([DeviceSetting.PinLockouts]), so relaunching the app doesn't reset them. PINs are a lock, not access control, so
 * this only has to make guessing tedious at the screen. A pad that tries several PINs at once (the parent's) counts
 * against each of their entries and stays shut while any of them is locked ([ParentPins]).
 *
 * @param clock the wall clock, in epoch milliseconds: a lockout outlives the process.
 */
internal class PinThrottle(private val settings: DeviceSettingsRepository, private val clock: () -> Long) {
    /** When [key]'s PIN entry opens again, or null if it is open. */
    suspend fun lockedUntil(key: String): Long? = lockedUntil(listOf(key))

    /** When every one of [keys]' PIN entries is open again, or null if all are open. */
    suspend fun lockedUntil(keys: Collection<String>): Long? {
        val all = settings.value(DeviceSetting.PinLockouts)
        val now = clock()
        return keys.mapNotNull { key -> all[key]?.lockedUntil?.takeIf { it > now } }.maxOrNull()
    }

    /** Counts a wrong PIN; returns when entry opens again if this one locked it. */
    suspend fun failed(key: String): Long? = failed(listOf(key))

    /** Counts a wrong PIN against each of [keys]; returns when they all open again if this one locked any. */
    suspend fun failed(keys: Collection<String>): Long? {
        var lockedUntil: Long? = null
        settings.update(DeviceSetting.PinLockouts) { stored ->
            lockedUntil = null
            keys.fold(stored) { all, key ->
                val entry = all[key] ?: PinLockout(0, 0)
                val failures = entry.failures + 1
                val until = if (failures <= FREE_ATTEMPTS) {
                    null
                } else {
                    // How many locking failures came before this one: each doubles the pause.
                    val over = failures - FREE_ATTEMPTS - 1
                    clock() + if (over >= MAX_DOUBLINGS) MAX_LOCKOUT_MILLIS else minOf(MAX_LOCKOUT_MILLIS, FIRST_LOCKOUT_MILLIS shl over)
                }
                if (until != null) lockedUntil = maxOf(lockedUntil ?: until, until)
                all + (key to PinLockout(failures, until ?: entry.lockedUntil))
            }
        }
        return lockedUntil
    }

    suspend fun succeeded(key: String) {
        settings.update(DeviceSetting.PinLockouts) { it - key }
    }

    /**
     * The PIN of the parent [key] was right where any of [parents]' is taken: it clears [key]'s entry and [PARENT]'s, and
     * takes back from the other parents the wrong PINs counted there since the last right one, which were tried against
     * them too. What was counted on their own entries stays.
     */
    suspend fun parentSucceeded(key: String, parents: Collection<String>) {
        settings.update(DeviceSetting.PinLockouts) { stored ->
            val counted = stored[PARENT]?.failures ?: 0
            (parents - key).fold(stored - PARENT - key) { all, other ->
                val entry = all[other] ?: return@fold all
                if (entry.failures > counted) all + (other to entry.copy(failures = entry.failures - counted)) else all - other
            }
        }
    }

    companion object {
        /** Wrong PINs in a row that don't lock: the one after them locks for [FIRST_LOCKOUT_MILLIS]. */
        const val FREE_ATTEMPTS: Int = 4
        const val FIRST_LOCKOUT_MILLIS: Long = 30_000
        const val MAX_LOCKOUT_MILLIS: Long = 15 * 60_000

        /** The parent's PIN entry ([ParentPins]): one for the device, whichever profile's PIN is tried. */
        const val PARENT: String = "parent"
        private const val MAX_DOUBLINGS = 10
    }
}

/** What came of a PIN entered on a pad. */
internal sealed interface PinCheck {
    data object Right : PinCheck

    /** @param lockedUntil when entry opens again, if this wrong PIN locked it. */
    class Wrong(val lockedUntil: Long?) : PinCheck

    /** Entry is locked until [until]: the PIN wasn't checked. */
    class Locked(val until: Long) : PinCheck
}

/**
 * A parent's PIN: that of any profile on the account that isn't a kids profile. A wrong one counts in [throttle] under
 * the parent's entry ([PinThrottle.PARENT]) and against each parent profile's own, since it was tried against each of
 * them; no PIN is taken while any of them is locked, here or on that profile's pad, so switching pads doesn't give more
 * guesses.
 */
internal class ParentPins(private val profiles: ProfileRepository, private val throttle: PinThrottle) {
    /** When a PIN is taken again, or null if one is now. */
    suspend fun lockedUntil(): Long? = throttle.lockedUntil(keys(parents()))

    suspend fun check(pin: String): PinCheck {
        val parents = parents()
        throttle.lockedUntil(keys(parents))?.let { return PinCheck.Locked(it) }
        val match = parents.firstOrNull { profiles.verifyPin(it, pin) } ?: return PinCheck.Wrong(throttle.failed(keys(parents)))
        throttle.parentSucceeded(match, parents)
        return PinCheck.Right
    }

    private suspend fun parents(): List<String> = profiles.profiles().filter { !it.kids && it.hasPin }.map { it.id }

    private fun keys(parents: List<String>) = parents + PinThrottle.PARENT
}
