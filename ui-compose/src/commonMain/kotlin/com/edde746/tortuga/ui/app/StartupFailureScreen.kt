package com.edde746.tortuga.ui.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.edde746.tortuga.app.StartupFailure
import com.edde746.tortuga.data.DataFault
import com.edde746.tortuga.log.Log
import com.edde746.tortuga.strings.T
import com.edde746.tortuga.ui.components.ButtonStyle
import com.edde746.tortuga.ui.components.TortugaButton
import com.edde746.tortuga.ui.icons.TortugaIcons
import com.edde746.tortuga.ui.probe.layoutProbe
import com.edde746.tortuga.ui.theme.LocalTortugaDimens
import com.edde746.tortuga.ui.theme.TortugaColors
import com.edde746.tortuga.ui.theme.errorColor
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * The start failed ([failure]): what failed, Retry ([onRetry], which starts again) and, where the device has a clipboard
 * to paste from, Copy details ([copy]: [StartupFailure.details], for a bug report). When the saved data is what failed
 * ([StartupFailure.fault]) the screen says so and what a reset removes, and offers Reset data, which asks first: before
 * Retry and focused for data the app can't read, after it for data a later version wrote (updating the app opens it).
 * [onReset] resets the data and starts again; a reset that fails says so here. The buttons wait while either runs.
 * [deletesDownloads]: the reset deletes the downloaded files too (all but a PC's, which are in the user's own folder).
 *
 * Harness names: `startup.failure` (the screen), `startup.retry`, `startup.reset`, `startup.resetConfirm`,
 * `startup.resetCancel`, `startup.copy`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StartupFailureScreen(
    failure: StartupFailure,
    onRetry: suspend () -> Unit,
    onReset: suspend () -> Unit,
    copy: ((String) -> Unit)?,
    deletesDownloads: Boolean,
) {
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    var confirming by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var resetFailed by remember { mutableStateOf(false) }
    // A reset's failure is the user's to see; Retry has none of its own: it starts again, or shows this screen anew.
    fun run(action: suspend () -> Unit, reset: Boolean) {
        confirming = false
        working = true
        resetFailed = false
        scope.launch {
            try {
                action()
            } catch (e: Exception) {
                if (!reset || e is CancellationException) throw e
                Log.e(TAG, e) { "Resetting the data failed" }
                resetFailed = true
            } finally {
                working = false
            }
        }
    }
    val fault = failure.fault
    val strings = T.app.startupFailure
    val explanation = if (deletesDownloads) strings.resetExplanationDownloads else strings.resetExplanation
    val (title, body) = when {
        confirming -> strings.resetConfirm to explanation
        fault == DataFault.UNREADABLE -> strings.unreadableTitle to strings.unreadableBody
        fault == DataFault.NEWER -> strings.newerTitle to strings.newerBody
        else -> strings.failedTitle to strings.failedBody
    }
    val resetButton = @Composable { style: ButtonStyle, modifier: Modifier ->
        TortugaButton(
            strings.reset, { confirming = true }, modifier.layoutProbe("startup.reset"),
            style = style, icon = TortugaIcons.Delete, enabled = !working,
        )
    }
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState())
            .padding(LocalTortugaDimens.current.screenPadding).layoutProbe("startup.failure", reportsFocus = false),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.widthIn(max = 560.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            Icon(TortugaIcons.ErrorOutline, contentDescription = null, Modifier.size(48.dp), tint = TortugaColors.TextFaint)
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(body, style = MaterialTheme.typography.bodyLarge, color = TortugaColors.TextMuted, textAlign = TextAlign.Center)
            if (fault != null && !confirming) {
                Text(explanation, style = MaterialTheme.typography.bodyMedium, color = TortugaColors.TextMuted, textAlign = TextAlign.Center)
            }
            Text(
                failure.error,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = TortugaColors.TextFaint,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (confirming) {
                    TortugaButton(
                        strings.reset, { run(onReset, reset = true) }, Modifier.layoutProbe("startup.resetConfirm"),
                        style = ButtonStyle.DESTRUCTIVE, icon = TortugaIcons.Delete,
                    )
                    // A remote's first press doesn't reset.
                    TortugaButton(strings.cancel, { confirming = false }, Modifier.focusRequester(first).layoutProbe("startup.resetCancel"))
                } else {
                    if (fault == DataFault.UNREADABLE) resetButton(ButtonStyle.PRIMARY, Modifier.focusRequester(first))
                    TortugaButton(
                        T.nav.retry, { run(onRetry, reset = false) },
                        (if (fault == DataFault.UNREADABLE) Modifier else Modifier.focusRequester(first)).layoutProbe("startup.retry"),
                        style = if (fault == DataFault.UNREADABLE) ButtonStyle.SECONDARY else ButtonStyle.PRIMARY,
                        icon = TortugaIcons.Refresh, enabled = !working,
                    )
                    if (fault == DataFault.NEWER) resetButton(ButtonStyle.SECONDARY, Modifier)
                    copy?.let { TortugaButton(strings.copyDetails, { it(failure.details) }, Modifier.layoutProbe("startup.copy"), icon = TortugaIcons.ContentCopy) }
                }
            }
            if (resetFailed) Text(strings.resetFailed, color = errorColor, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
    }
    LaunchedEffect(confirming) { first.requestFocus() }
}

private const val TAG = "StartupFailure"
