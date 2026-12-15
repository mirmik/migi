package dev.migi.app

internal data class Equation(val source: String, val latex: String, val display: Boolean)

/** Hide TeX from Markdown's escapes, emphasis and link parsing. Markwon identifies code
 * spans and blocks later, so their original text can be restored without typesetting it. */
internal class ReportMath(val markdown: String, val equations: Map<Char, Equation>) {
    companion object {
        const val MAX_REPORT_LENGTH = 64 * 1024
        private const val MAX_EQUATIONS = 128

        fun protect(source: String): ReportMath {
            if (source.length > MAX_REPORT_LENGTH || ('$' !in source && '\\' !in source)) {
                return ReportMath(source, emptyMap())
            }
            val equations = mutableMapOf<Char, Equation>()
            val result = StringBuilder()
            // Use one private-use character per expression. Only reserve characters
            // missing from the source so ordinary Unicode text survives the round trip.
            val reserved = source.filter { it in '\uE000'..'\uF8FF' }.toSet()
            val markers = ('\uE000'..'\uF8FF').asSequence().filterNot { it in reserved }.iterator()
            var copied = 0
            var i = 0
            while (i < source.length && equations.size < MAX_EQUATIONS) {
                val close = when {
                    source.startsWith("$$", i) -> "$$"
                    source.startsWith("\\[", i) -> "\\]"
                    source.startsWith("\\(", i) -> "\\)"
                    source[i] == '$' && source.getOrNull(i + 1)?.isWhitespace() == false -> "$"
                    else -> {
                        i += if (source[i] == '\\') 2 else 1
                        continue
                    }
                }
                val start = i + close.length
                val display = close == "$$" || close == "\\]"
                val end = findEnd(source, start, close, display)
                if (end < 0) {
                    i = start
                    continue
                }
                val latex = source.substring(start, end).trim()
                val after = end + close.length
                if (latex.isNotEmpty()) {
                    if (!markers.hasNext()) break
                    val marker = markers.next()
                    equations[marker] = Equation(source.substring(i, after), latex, display)
                    result.append(source, copied, i).append(marker)
                    copied = after
                }
                i = after
            }
            return ReportMath(result.append(source, copied, source.length).toString(), equations)
        }

        private fun findEnd(text: String, start: Int, close: String, display: Boolean): Int {
            var i = start
            while (i < text.length) {
                if (text.startsWith(close, i)) {
                    // A price followed by another price is prose, as in "$5 to $10".
                    if (close == "$" && (text[i - 1].isWhitespace() ||
                            text.getOrNull(i + 1)?.isDigit() == true || text.startsWith("$$", i))) return -1
                    return i
                }
                when (text[i]) {
                    '\n' -> if (!display || text.getOrNull(i + 1) == '\n') return -1
                    '`' -> return -1
                    '\\' -> {
                        if (text.startsWith("\\(", i) || text.startsWith("\\[", i)) return -1
                        i++ // Escaped delimiter, including a TeX line break (\\).
                    }
                }
                i++
            }
            return -1
        }
    }
}
