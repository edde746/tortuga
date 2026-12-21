package com.edde746.tortuga

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which enabled accessibility services keep the player's controls up. */
class AssistiveTechnologyTest {
    private val switchAccess = AssistiveService(tool = true, speaks = false, followsContent = true)
    private val passwordManager = AssistiveService(tool = false, speaks = false, followsContent = true)
    private val focusHaptics = AssistiveService(tool = true, speaks = false, followsContent = false)

    @Test
    fun touchExplorationKeepsThemUp() {
        assertTrue(assistsThroughControls(touchExploration = true, services = emptyList()))
    }

    @Test
    fun aToolThatScansOrSpeaksTheScreenKeepsThemUpWithoutTouchExploration() {
        assertTrue(assistsThroughControls(touchExploration = false, services = listOf(switchAccess)))
        assertTrue(assistsThroughControls(touchExploration = false, services = listOf(AssistiveService(tool = true, speaks = true, followsContent = false))))
    }

    /** Before Android 12 no service is marked a tool: a remapper or a password manager following the screen doesn't count. */
    @Test
    fun beforeAndroid12OnlyAServiceThatSpeaksKeepsThemUp() {
        val remapper = AssistiveService(tool = null, speaks = false, followsContent = true)
        assertFalse(assistsThroughControls(touchExploration = false, services = listOf(remapper)))
        assertTrue(assistsThroughControls(touchExploration = false, services = listOf(AssistiveService(tool = null, speaks = true, followsContent = false))))
    }

    @Test
    fun aServiceThatIsNoAccessibilityToolOrOnlyFollowsFocusDoesNot() {
        assertFalse(assistsThroughControls(touchExploration = false, services = listOf(passwordManager, focusHaptics)))
    }
}
