package ai.opencode.feature.transcript.markdown

/**
 * Scans inline code spans for explicit `http://` and `https://` URLs (matching Rune desktop's
 * `autolink_code`), rejecting placeholders, omission ellipses, bare `www.`, and other schemes.
 */
internal object CodeUrlAutolink {
    data class Match(val start: Int, val end: Int, val url: String)

    /** Splits [run] around HTTP(S) URLs, or returns null when nothing matched (avoiding copies). */
    fun splitOrNull(run: InlineRun): List<InlineRun>? {
        val text = run.text
        val matches = scan(text)
        if (matches.isEmpty()) return null
        val out = ArrayList<InlineRun>(matches.size * 2 + 1)
        var cursor = 0
        for (match in matches) {
            if (match.start > cursor) {
                out.add(run.copy(text = text.substring(cursor, match.start), secondary = true))
            }
            out.add(
                run.copy(
                    text = text.substring(match.start, match.end),
                    link = match.url,
                    secondary = false,
                    codeAutolink = true,
                ),
            )
            cursor = match.end
        }
        if (cursor < text.length) {
            out.add(run.copy(text = text.substring(cursor), secondary = true))
        }
        return out
    }

    fun scan(text: String): List<Match> {
        val len = text.length
        if (!text.contains("://")) return emptyList()
        val out = mutableListOf<Match>()
        var i = 0
        while (i < len) {
            val prefixLen = when {
                text.regionMatches(i, "https://", 0, 8, ignoreCase = true) -> 8
                text.regionMatches(i, "http://", 0, 7, ignoreCase = true) -> 7
                else -> {
                    i += Character.charCount(text.codePointAt(i))
                    continue
                }
            }
            if (!validPrev(text, i)) {
                i += prefixLen
                continue
            }
            val singleQuoted = i > 0 && text[i - 1] == '\''
            val rawEnd = scanRawEnd(text, i, prefixLen, singleQuoted)
            if (hasPlaceholderSuffix(text, i, rawEnd)) {
                i = maxOf(rawEnd, i + prefixLen)
                continue
            }
            val end = trimCodeUrl(text, i, prefixLen, rawEnd)
            val matched = text.substring(i, end)
            if (matched.none { it == '{' || it == '}' || it == '$' || it == '`' } &&
                !hasEllipsisSegment(matched, prefixLen) &&
                validAuthorityAndPath(matched, prefixLen)
            ) {
                val lowerScheme = if (prefixLen == 8) "https://" else "http://"
                val normalized = InlineMarkdownParser.urlString(lowerScheme + matched.substring(prefixLen))
                if (normalized != null) {
                    out.add(Match(i, end, normalized))
                    i = maxOf(end, i + prefixLen)
                    continue
                }
            }
            i = maxOf(rawEnd, i + prefixLen)
        }
        return out
    }

    /**
     * Scans to the end of the candidate token, stopping at URL terminators, unmatched `)`/`]`/`}`
     * (so adjacent `(url1)(url2)` / `{url1}{url2}` stay separate), and closing `'` quotes (while
     * keeping internal apostrophes like `Murphy's_law`).
     */
    private fun scanRawEnd(text: String, start: Int, prefixLen: Int, singleQuoted: Boolean): Int {
        val len = text.length
        var p = start + prefixLen
        var parens = 0
        var brackets = 0
        var braces = 0
        while (p < len) {
            val c = text[p]
            if (isUrlTerminator(c) || c == '\\') break
            if (c == '\'') {
                if (singleQuoted) break
                val next = if (p + 1 < len) text[p + 1] else null
                if (next == null || (!isAsciiAlnum(next) && next != '_')) break
            }
            when (c) {
                '(' -> parens++
                ')' -> if (parens == 0) break else parens--
                '[' -> brackets++
                ']' -> if (brackets == 0) break else brackets--
                '{' -> braces++
                '}' -> if (braces == 0) break else braces--
            }
            p++
        }
        return p
    }

    private fun validPrev(text: String, start: Int): Boolean {
        if (start == 0) return true
        val prev = text.codePointBefore(start)
        if (prev == '_'.code) return false
        if (!Character.isLetterOrDigit(prev)) return true
        return isCjkScript(prev)
    }

    private fun isCjkScript(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        -> true
        else -> false
    }

    private fun hasPlaceholderSuffix(text: String, start: Int, rawEnd: Int): Boolean {
        val len = text.length
        if (rawEnd < len) {
            val next = text[rawEnd]
            // Reject attached `<placeholder>` (including spaces or unclosed streaming `<id`),
            // while allowing HTML closing tags like `</span>`.
            if (next == '<' && (rawEnd + 1 >= len || text[rawEnd + 1] != '/')) return true
            // Reject backslash-escaped template variables (`\${id}`, `\$id`).
            if (next == '\\' && rawEnd + 1 < len && (text[rawEnd + 1] == '$' || text[rawEnd + 1] == '{')) return true
            if (next == '\u2026') return true
        }
        // Reject omission ellipsis `...` at the end of the pre-trim token (including `...,` or `.../`).
        var coreEnd = rawEnd
        while (coreEnd > start && text[coreEnd - 1] in ",;:!?'\" )]}") coreEnd--
        if (coreEnd - start >= 4 && text[coreEnd - 1] == '/' &&
            text.regionMatches(coreEnd - 4, "...", 0, 3)
        ) return true
        return coreEnd - start >= 3 && text.regionMatches(coreEnd - 3, "...", 0, 3)
    }

    /** Rejects `/.../` omission segments while keeping GitHub compare ranges like `/compare/dev...main`. */
    private fun hasEllipsisSegment(matched: String, prefixLen: Int): Boolean =
        matched.indexOf("/.../", prefixLen) >= 0

    /**
     * Trims trailing sentence/code delimiters (`.`, `,`, `;`, `:`, `!`, `?`, `'`, `"`).
     * Preserves a bare colon directly on a host with no port yet so empty ports (`http://[::1]:`,
     * `http://localhost:`) fail authority validation, while trimming a sentence colon after a valid
     * port (`http://localhost:8080:`). Unmatched `)`/`]`/`}` are already stopped in [scanRawEnd].
     */
    private fun trimCodeUrl(text: String, start: Int, prefixLen: Int, rawEnd: Int): Int {
        val bodyStart = start + prefixLen
        var firstPath = -1
        for (k in bodyStart until rawEnd) {
            val c = text[k]
            if (c == '/' || c == '?' || c == '#') {
                firstPath = k
                break
            }
        }
        var end = rawEnd
        while (end > bodyStart) {
            val last = text[end - 1]
            if (last == ':') {
                val bodyEnd = end - 1
                val hasPath = firstPath in bodyStart until bodyEnd
                if (!hasPath && !authorityHasPort(text, bodyStart, bodyEnd)) break
                end--
                continue
            }
            if (last == '.' || last == ',' || last == ';' || last == '!' || last == '?' || last == '\'' || last == '"') {
                end--
                continue
            }
            break
        }
        return end
    }

    private fun authorityHasPort(text: String, start: Int, end: Int): Boolean {
        if (start >= end) return false
        val colon = text.lastIndexOf(':', end - 1)
        if (colon <= start) return false
        if (text[start] == '[') {
            val close = text.indexOf(']', start)
            if (close < 0 || colon != close + 1) return false
        }
        return isValidPort(text, colon + 1, end)
    }

    private fun validAuthorityAndPath(matched: String, prefixLen: Int): Boolean {
        val len = matched.length
        var hostEnd = len
        for (i in prefixLen until len) {
            val c = matched[i]
            if (c == '/' || c == '?' || c == '#') {
                hostEnd = i
                break
            }
        }
        // RFC 3986 forbids unencoded `[` and `]` outside an IPv6 authority (catches `/users/[id]`).
        for (i in hostEnd until len) {
            val c = matched[i]
            if (c == '[' || c == ']') return false
        }
        val authority = matched.substring(prefixLen, hostEnd)
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return false
            val inner = authority.substring(1, close)
            val restAfter = authority.substring(close + 1)
            if (restAfter.isNotEmpty()) {
                if (!restAfter.startsWith(":")) return false
                if (!isValidPort(restAfter, 1, restAfter.length)) return false
            }
            return isValidIpv6(inner)
        }
        var host = authority
        val lastColon = host.lastIndexOf(':')
        if (lastColon >= 0) {
            if (!isValidPort(host, lastColon + 1, host.length)) return false
            host = host.substring(0, lastColon)
        }
        if (host.isEmpty()) return false
        val labels = host.split('.')
        var allNumeric = true
        for (label in labels) {
            if (label.isEmpty() || !isAsciiAlnum(label[0]) || !isAsciiAlnum(label[label.lastIndex])) return false
            for (c in label) {
                if (!isAsciiAlnum(c) && c != '-' && c != '_') return false
                if (!isAsciiDigit(c)) allNumeric = false
            }
        }
        if (allNumeric) return isValidIpv4(host)
        // GFM 6.9: the last two labels (including a single-label host) must not contain underscores.
        val tailStart = (labels.size - 2).coerceAtLeast(0)
        for (idx in tailStart until labels.size) {
            if (labels[idx].contains('_')) return false
        }
        return true
    }

    private fun isValidPort(s: String, start: Int, end: Int): Boolean {
        val portLen = end - start
        if (portLen !in 1..5) return false
        var value = 0
        for (i in start until end) {
            val c = s[i]
            if (!isAsciiDigit(c)) return false
            value = value * 10 + (c - '0')
        }
        return value in 1..65535
    }

    /** Pure RFC 4291 IPv6 literal check (no DNS lookup). */
    private fun isValidIpv6(s: String): Boolean {
        if (s.isEmpty() || s.contains(":::")) return false
        val doubleColon = s.indexOf("::")
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) return false
        val hasCompression = doubleColon >= 0
        val left = if (hasCompression) s.substring(0, doubleColon) else s
        val right = if (hasCompression) s.substring(doubleColon + 2) else ""
        val leftParts = if (left.isEmpty()) emptyList() else left.split(':')
        val rightParts = if (right.isEmpty()) emptyList() else right.split(':')
        val allParts = leftParts + rightParts
        if (allParts.isEmpty()) return hasCompression // "::"
        var groups = 0
        for ((index, part) in allParts.withIndex()) {
            val allowsIpv4 = index == allParts.lastIndex && (!hasCompression || rightParts.isNotEmpty())
            if (allowsIpv4 && part.contains('.')) {
                if (!isValidIpv4(part)) return false
                groups += 2
            } else {
                if (part.length !in 1..4 || !part.all(::isAsciiHex)) return false
                groups += 1
            }
        }
        return if (hasCompression) groups < 8 else groups == 8
    }

    private fun isValidIpv4(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            if (p.isEmpty() || p.length > 3 || !p.all(::isAsciiDigit)) false
            else if (p.length > 1 && p[0] == '0') false
            else p.toInt() in 0..255
        }
    }

    private fun isUrlTerminator(c: Char): Boolean =
        c.isWhitespace() ||
            c.isISOControl() ||
            c == '<' || c == '>' || c == '"' || c == '|' || c == '^' ||
            // CJK Symbols and Punctuation (excluding U+3005..U+3007 and U+30FB).
            c == '\u3001' || c == '\u3002' ||
            c in '\u3008'..'\u3011' || c in '\u3014'..'\u301F' ||
            // Fullwidth and halfwidth CJK punctuation and brackets.
            c == '\uFF01' || c == '\uFF02' || c == '\uFF07' || c == '\uFF08' || c == '\uFF09' ||
            c == '\uFF0C' || c == '\uFF0E' || c == '\uFF1A' || c == '\uFF1B' || c == '\uFF1C' ||
            c == '\uFF1E' || c == '\uFF1F' || c == '\uFF3B' || c == '\uFF3D' || c == '\uFF5B' ||
            c == '\uFF5D' || c == '\uFF5E' || c == '\uFF5F' || c == '\uFF60' ||
            c in '\uFF61'..'\uFF64' ||
            // Typographic quotes, guillemets, ellipsis, em dash, and zero-width space.
            c == '\u00AB' || c == '\u00BB' || c == '\u200B' || c == '\u2014' ||
            c == '\u2018' || c == '\u2019' || c == '\u201A' || c == '\u201C' ||
            c == '\u201D' || c == '\u201E' || c == '\u2026' || c == '\u2039' || c == '\u203A'

    private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'
    private fun isAsciiHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    private fun isAsciiAlnum(c: Char): Boolean = c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z'
}