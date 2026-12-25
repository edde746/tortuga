package com.edde746.tortuga.ui.player

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.v2.runComposeUiTest
import com.edde746.tortuga.input.InputEvent
import com.edde746.tortuga.input.InputKey
import com.edde746.tortuga.model.FormFactor
import kotlin.test.Test
import kotlin.test.assertEquals

/** The keys a keyboard, a remote or a headset gives the player's store, whichever key the device sends for them. */
@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class PlayerKeysTest {
    /**
     * `[` typed with AltGr (AltGr 8 on a German or Nordic layout, which Windows reports as Ctrl and Alt both down) is
     * the `[` speed key with no modifier, not Ctrl+Alt+8; its release, AltGr let go first so it types nothing, lets go
     * of `[`.
     */
    @Test
    fun altGrEightIsTheLeftBracket() = runComposeUiTest {
        val keys = mutableListOf<InputEvent>()
        player(FormFactor.DESKTOP, onInput = { event ->
            if (event is InputEvent.KeyDown || event is InputEvent.KeyUp) keys += event
            true
        }) { testPlayerState() }
        onRoot().performKeyPress(KeyEvent(Key.Eight, KeyEventType.KeyDown, codePoint = '['.code, isCtrlPressed = true, isAltPressed = true))
        onRoot().performKeyPress(KeyEvent(Key.Eight, KeyEventType.KeyUp))
        runOnIdle { assertEquals(listOf(InputEvent.KeyDown(InputKey.BRACKET_LEFT), InputEvent.KeyUp(InputKey.BRACKET_LEFT)), keys) }
    }

    /**
     * A digit's key that types a sign is the digit, as the row's other keys are (a French layout's 6 types `-`, a Czech
     * one's 1 `+`); with Ctrl held it is the sign, for the audio delay.
     */
    @Test
    fun aDigitKeyThatTypesASignIsTheDigit() = runComposeUiTest {
        val keys = mutableListOf<InputKey>()
        player(FormFactor.DESKTOP, onInput = { event ->
            if (event is InputEvent.KeyDown) keys += event.key
            true
        }) { testPlayerState() }
        for ((key, typed, ctrl) in listOf(Triple(Key.Six, '-', false), Triple(Key.One, '+', false), Triple(Key.Six, '-', true), Triple(Key.Minus, '-', false))) {
            onRoot().performKeyPress(KeyEvent(key, KeyEventType.KeyDown, codePoint = typed.code, isCtrlPressed = ctrl))
            onRoot().performKeyPress(KeyEvent(key, KeyEventType.KeyUp))
        }
        runOnIdle { assertEquals(listOf(InputKey.digit(6), InputKey.digit(1), InputKey.MINUS, InputKey.MINUS), keys) }
    }

    /** A remote's or headset's skip forward and back buttons seek as its fast-forward and rewind do. */
    @Test
    fun skipButtonsSeekAsFastForwardAndRewind() = runComposeUiTest {
        val keys = mutableListOf<InputKey>()
        player(FormFactor.TV, onInput = { event ->
            if (event is InputEvent.KeyDown) keys += event.key
            true
        }) { testPlayerState() }
        for (key in listOf(Key.MediaSkipForward, Key.MediaSkipBackward)) {
            onRoot().performKeyPress(KeyEvent(key, KeyEventType.KeyDown))
            onRoot().performKeyPress(KeyEvent(key, KeyEventType.KeyUp))
        }
        runOnIdle { assertEquals(listOf(InputKey.MEDIA_FAST_FORWARD, InputKey.MEDIA_REWIND), keys) }
    }
}
