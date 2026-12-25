package com.lanqi.weiassist.ui

/** [cut]: it runs to the very edge of its last row, so the rest of it may not be on the screen (a keyboard leaves few rows). */
internal data class SignInLink(val url: String, val cut: Boolean = false) {
    /** This link, or [before] if this is only the beginning of it. */
    fun orWhole(before: SignInLink?) = if (before != null && before.url.length > url.length && before.url.startsWith(url)) before else this
}

/**
 * The sign-in link an agent shows in its terminal, or null. On a phone such a link runs over many rows, and the agents break
 * it themselves, so the terminal doesn't know that the rows belong together: [rows] is the screen, [columns] its width.
 * Only links that are for signing in, so that not every address an agent mentions is offered. Pure, for tests.
 */
internal fun signInLink(rows: List<String>, columns: Int): SignInLink? {
    for (i in rows.indices.reversed()) {
        val at = rows[i].indexOf("https://")
        if (at < 0) continue
        val first = rows[i].substring(at).takeWhile(::inLink)
        val link = StringBuilder(first)
        // It goes on only from a row it fills, and only into one with nothing else in it.
        var filled = at + first.length
        var next = i + 1
        while (filled >= columns - MARGIN && next < rows.size) {
            val part = rows[next].trim()
            if (part.isEmpty() || !part.all(::inLink) || part.startsWith("https://")) break
            link.append(part)
            filled = rows[next].trimEnd().length
            next++
        }
        val url = link.toString().trimEnd('.', ',', ')')
        if (SIGN_IN.containsMatchIn(url)) return SignInLink(url, cut = filled >= columns)
    }
    return null
}

/** Agents leave a little room at the edge, or draw a frame there. */
private const val MARGIN = 4

private fun inLink(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~:/?#[]@!$&'()*+,;=%"

/** Within the address or the start of its path: a query may mention anything. */
private val SIGN_IN = Regex("""^https://[^?#]*(oauth|authorize|login|signin|sign-in|device|accounts\.|/auth|auth\.)""", RegexOption.IGNORE_CASE)
