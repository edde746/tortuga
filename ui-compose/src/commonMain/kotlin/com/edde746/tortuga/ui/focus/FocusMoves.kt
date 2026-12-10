package com.edde746.tortuga.ui.focus

import androidx.compose.ui.focus.FocusDirection

/** The focus moves of the arrow keys and a D-pad. */
val DirectionalMoves: Set<FocusDirection> = setOf(FocusDirection.Left, FocusDirection.Right, FocusDirection.Up, FocusDirection.Down)

/** How many frames focus is asked for while what should take it may not be composed yet: about two seconds. */
const val FOCUS_RETRY_FRAMES = 120
