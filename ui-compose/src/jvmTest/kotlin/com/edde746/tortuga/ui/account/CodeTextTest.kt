package com.edde746.tortuga.ui.account

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.VerbatimTtsAnnotation
import com.edde746.tortuga.ui.theme.TortugaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CodeTextTest {
    /** A sign-in, device or room code reaches screen readers marked to be spelled out, all of it, not read as words. */
    @Test
    fun screenReadersSpellACodeOut() = runComposeUiTest {
        val code = "BEAD-CAFE"
        setContent { TortugaTheme { CodeText(code) } }
        val text = onNode(hasText(code)).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val spelled = text.getTtsAnnotations(0, text.length).map { it.item to (it.start until it.end) }
        assertEquals(listOf(VerbatimTtsAnnotation(code) to code.indices), spelled)
    }
}
