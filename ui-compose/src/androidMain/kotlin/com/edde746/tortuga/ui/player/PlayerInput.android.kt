package com.edde746.tortuga.ui.player

import android.view.KeyEvent.META_ALT_RIGHT_ON
import androidx.compose.ui.input.key.KeyEvent

internal actual val KeyEvent.isRightAltPressed: Boolean get() = nativeKeyEvent.metaState and META_ALT_RIGHT_ON != 0
