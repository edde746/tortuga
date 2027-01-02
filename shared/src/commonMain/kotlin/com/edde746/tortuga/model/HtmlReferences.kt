package com.edde746.tortuga.model

/** The longest reference read, between its `&` and `;`: `#x10FFFF`, with room for two leading zeros. */
private const val MAX_REFERENCE = 10

/**
 * [text] with its HTML character references as the characters they stand for: `&amp;`, `&lt;`, `&gt;`, `&quot;`,
 * `&apos;`, `&nbsp;` and the numeric ones (`&#39;`, `&#x27;`). Anything else, a lone `&` too, stays as it is. One level
 * only: `&amp;lt;` is `&lt;`. A text without a reference is returned itself.
 */
internal fun decodeHtmlReferences(text: String): String {
    var amp = text.indexOf('&')
    if (amp < 0) return text
    var out: StringBuilder? = null
    var copied = 0
    var end = -1
    while (amp >= 0) {
        if (end < amp) end = text.indexOf(';', amp)
        if (end < 0) break
        val decoded = if (end - amp - 1 <= MAX_REFERENCE) referenced(text.substring(amp + 1, end)) else null
        if (decoded == null) {
            amp = text.indexOf('&', amp + 1)
        } else {
            out = (out ?: StringBuilder(text.length)).append(text, copied, amp).append(decoded)
            copied = end + 1
            amp = text.indexOf('&', copied)
        }
    }
    return out?.append(text, copied, text.length)?.toString() ?: text
}

/** What the reference [name] (without its `&` and `;`) stands for; null when it isn't one that is read. */
private fun referenced(name: String): String? = when (name) {
    "amp" -> "&"
    "lt" -> "<"
    "gt" -> ">"
    "quot" -> "\""
    "apos" -> "'"
    "nbsp" -> "\u00A0"
    else -> when {
        name.startsWith("#x") || name.startsWith("#X") -> character(name.substring(2), 16)
        name.startsWith("#") -> character(name.substring(1), 10)
        else -> null
    }
}

/** The character numbered [digits]; null for no number, no character (a surrogate, past U+10FFFF) and a control character. */
private fun character(digits: String, radix: Int): String? {
    // toIntOrNull takes a sign and other scripts' digits.
    if (!digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    val code = digits.toIntOrNull(radix) ?: return null
    return when {
        code in 0xD800..0xDFFF || code > 0x10FFFF -> null
        code >= 0x10000 -> charArrayOf(
            (0xD800 + ((code - 0x10000) shr 10)).toChar(),
            (0xDC00 + ((code - 0x10000) and 0x3FF)).toChar(),
        ).concatToString()
        else -> code.toChar().takeUnless { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }?.toString()
    }
}
