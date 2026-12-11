package com.github.uncomplexco.maybesingularity.tools

private val newline = Regex("""\r?\n""")

internal fun replaceFileText(
    source: String,
    oldString: String,
    newString: String,
    replaceAll: Boolean,
): String {
    require(oldString.isNotEmpty()) { "oldString must not be empty. Use write to create a file." }
    require(oldString != newString) { "oldString and newString are identical." }

    val endingsOnly = oldString.replace("\r", "") == newString.replace("\r", "")
    val matches =
        if (endingsOnly) Regex.fromLiteral(oldString).findAll(source)
        else findEditMatches(source, oldString)
    val ranges = matches.map { it.range }.let { if (replaceAll) it else it.take(2) }.toList()
    require(ranges.isNotEmpty()) {
        "No match for oldString. Use read to check the text and indentation."
    }
    require(replaceAll || ranges.size == 1) {
        "Multiple matches. Include more context or set replaceAll to true."
    }

    val defaultEnding = dominantEnding(source, "\n")
    val edited = buildString {
        var cursor = 0
        for (range in ranges) {
            append(source, cursor, range.first)
            val original = source.substring(range)
            append(
                if (endingsOnly) newString else preserveEndings(original, newString, defaultEnding)
            )
            cursor = range.last + 1
        }
        append(source, cursor, source.length)
    }
    require(edited != source) { "The replacement leaves the file unchanged." }
    return edited
}

private fun findEditMatches(source: String, old: String): Sequence<MatchResult> {
    fun pattern(text: String) =
        newline.split(text).joinToString("""\r?\n""", transform = Regex::escape).toRegex()
    val exact = pattern(old)
    if (exact.containsMatchIn(source)) return exact.findAll(source)

    // Every folded character occupies the same offset in the original string.
    val folded = foldTypography(source)
    val needle = foldTypography(old)
    val punctuation = pattern(needle)
    if (punctuation.containsMatchIn(folded)) return punctuation.findAll(folded)

    val lines = newline.split(needle.removeSuffix("\n").removeSuffix("\r"))
    val body = lines.joinToString("""\r?\n""") { Regex.escape(it.trimEnd()) + """[^\S\r\n]*""" }
    val end = if (needle.endsWith('\n')) """\r?\n""" else """(?=\r?\n|\z)"""
    return Regex("(?m)^$body$end").findAll(folded).filter { it.value.isNotEmpty() }
}

private fun foldTypography(text: String) =
    buildString(text.length) {
        for (char in text) append(
            when (char) {
                in "‘’‚‛" -> '\''
                in "“”„‟" -> '"'
                in "‐‑‒–—―−" -> '-'
                '\u00a0',
                in '\u2002'..'\u200a',
                '\u202f',
                '\u205f',
                '\u3000' -> ' '
                else -> char
            }
        )
    }

private fun dominantEnding(text: String, fallback: String): String {
    val crlf = text.indices.count { it > 0 && text[it] == '\n' && text[it - 1] == '\r' }
    val lf = text.count { it == '\n' } - crlf
    return when {
        crlf > lf -> "\r\n"
        lf > crlf -> "\n"
        else -> fallback
    }
}

private fun preserveEndings(original: String, replacement: String, defaultEnding: String): String {
    val endings = newline.findAll(original).map { it.value }.iterator()
    val fallback = dominantEnding(original, defaultEnding)
    return newline.replace(replacement) { if (endings.hasNext()) endings.next() else fallback }
}
