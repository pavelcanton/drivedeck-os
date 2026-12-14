package tools.hulauncher.automotive

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

enum class JsonRootKind {
    OBJECT,
    ARRAY,
    OBJECT_OR_ARRAY
}

/**
 * Pure-JVM RFC 8259 JSON structural pre-validator, UTF-8 byte-length guard, AOSP-safe typed
 * JSON extractors, and control/BiDi text sanitizer shared by `automotive/` (and delegatable by `data/`).
 * Eliminates AOSP `org.json` `StackOverflowError`, single-quote/comment/unquoted-key bypasses,
 * `"null"` string coercion, `optInt()` type coercion, and Unicode BiDi spoofing with zero package cycles.
 */
object StrictJsonGuard {
    const val DEFAULT_MAX_DEPTH = 32
    const val MAX_JSON_NUMBER_CHARS = 64
    private val BIG_INT_MIN = BigInteger.valueOf(Int.MIN_VALUE.toLong())
    private val BIG_INT_MAX = BigInteger.valueOf(Int.MAX_VALUE.toLong())
    private val BIG_LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE)
    private val BIG_LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE)

    private class ContainerFrame(val isObject: Boolean, val keys: HashSet<String>?)
    private enum class Expect { VALUE, FIRST_KEY_OR_OBJ_END, KEY, COLON, FIRST_VALUE_OR_ARR_END, AFTER_VALUE }
    private class Step(val nextIdx: Int, val expect: Expect)
    private val INVALID_STEP = Step(-1, Expect.AFTER_VALUE)

    /** Computes exact UTF-8 encoded byte length without allocating a `ByteArray` (handles surrogate pairs). */
    fun utf8ByteLength(raw: String): Long {
        var bytes = 0L
        var i = 0
        val len = raw.length
        while (i < len) {
            val ch = raw[i]
            when {
                ch.code < 0x80 -> { bytes += 1L; i++ }
                ch.code < 0x800 -> { bytes += 2L; i++ }
                ch.isHighSurrogate() && i + 1 < len && raw[i + 1].isLowSurrogate() -> {
                    bytes += 4L
                    i += 2
                }
                else -> { bytes += 3L; i++ }
            }
        }
        return bytes
    }

    /** Returns `true` when [raw] exceeds [maxUtf8Bytes] in UTF-8 encoding without allocating `toByteArray()`. */
    fun utf8ByteLengthExceeds(raw: String, maxUtf8Bytes: Int): Boolean {
        if (maxUtf8Bytes < 0) return true
        val limit = maxUtf8Bytes.toLong()
        if (raw.length.toLong() > limit) return true
        var bytes = 0L
        var i = 0
        val len = raw.length
        while (i < len) {
            val ch = raw[i]
            when {
                ch.code < 0x80 -> { bytes += 1L; i++ }
                ch.code < 0x800 -> { bytes += 2L; i++ }
                ch.isHighSurrogate() && i + 1 < len && raw[i + 1].isLowSurrogate() -> {
                    bytes += 4L
                    i += 2
                }
                else -> { bytes += 3L; i++ }
            }
            if (bytes > limit) return true
        }
        return false
    }

    /**
     * Non-recursive O(n) RFC 8259 syntax & nesting-depth scanner rejecting:
     * - Inputs exceeding [maxUtf8Bytes] UTF-8 bytes or nesting depth > [maxDepth]
     * - Single-quoted strings, `//` or `/* */` comments, unquoted keys, trailing commas, control chars `< 0x20`
     * - Invalid escapes, malformed numbers, trailing garbage, and (when [rejectDuplicateKeys]) duplicate keys.
     */
    fun hasSafeJsonStructure(
        raw: String?,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxUtf8Bytes: Int = 65_536,
        rootKind: JsonRootKind = JsonRootKind.OBJECT_OR_ARRAY,
        rejectDuplicateKeys: Boolean = true
    ): Boolean {
        if (raw.isNullOrEmpty() || maxDepth < 1 || maxUtf8Bytes < 2) return false
        if (utf8ByteLengthExceeds(raw, maxUtf8Bytes)) return false
        val len = raw.length
        var i = skipWs(raw, 0, len)
        if (i >= len) return false
        val first = raw[i]
        val rootIsObject = when (rootKind) {
            JsonRootKind.OBJECT -> if (first == '{') true else return false
            JsonRootKind.ARRAY -> if (first == '[') false else return false
            JsonRootKind.OBJECT_OR_ARRAY -> when (first) {
                '{' -> true
                '[' -> false
                else -> return false
            }
        }
        val stack = ArrayList<ContainerFrame>(minOf(maxDepth, 16))
        stack.add(ContainerFrame(rootIsObject, if (rootIsObject && rejectDuplicateKeys) HashSet() else null))
        i++
        var state = if (rootIsObject) Expect.FIRST_KEY_OR_OBJ_END else Expect.FIRST_VALUE_OR_ARR_END

        while (stack.isNotEmpty()) {
            i = skipWs(raw, i, len)
            if (i >= len) return false
            val step = stepState(raw, i, len, state, stack, maxDepth, rejectDuplicateKeys)
            if (step.nextIdx < 0) return false
            i = step.nextIdx
            state = step.expect
        }
        return skipWs(raw, i, len) == len
    }

    /** AOSP-safe optional string read: explicit `isNull` + `String` type check prevents `"null"` coercion. */
    fun optStringOrNull(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.opt(key) as? String
    }

    fun optStringSafe(obj: JSONObject, key: String, fallback: String): String =
        optStringOrNull(obj, key) ?: fallback

    fun optArrayStringOrNull(arr: JSONArray, index: Int): String? {
        if (index !in 0 until arr.length() || arr.isNull(index)) return null
        return arr.opt(index) as? String
    }

    /** Strictly reads an integral `Int` (rejecting String, Boolean, Double/Float, null, and out-of-range ints). */
    fun optStrictInt(obj: JSONObject, key: String): Int? =
        if (!obj.has(key) || obj.isNull(key)) null else asStrictInt(obj.opt(key))

    fun optStrictIntAt(arr: JSONArray, index: Int): Int? =
        if (index !in 0 until arr.length() || arr.isNull(index)) null else asStrictInt(arr.opt(index))

    fun optStrictLong(obj: JSONObject, key: String): Long? =
        if (!obj.has(key) || obj.isNull(key)) null else asStrictLong(obj.opt(key))

    /** Reads a finite JSON numeric value (rejecting String, Boolean, null, NaN, and Infinity). */
    fun optFiniteDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = (obj.opt(key) as? Number)?.toDouble() ?: return null
        return if (v.isFinite()) canonicalizeZero(v) else null
    }

    fun optFiniteDoubleAt(arr: JSONArray, index: Int): Double? {
        if (index !in 0 until arr.length() || arr.isNull(index)) return null
        val v = (arr.opt(index) as? Number)?.toDouble() ?: return null
        return if (v.isFinite()) canonicalizeZero(v) else null
    }

    /** Canonicalizes IEEE 754 `-0.0` to `+0.0`. */
    fun canonicalizeZero(v: Double): Double = if (v == 0.0) 0.0 else v

    /**
     * Strips ASCII control characters (`0x00..0x1F`, `0x7F`), C1 controls, line/paragraph separators,
     * and Unicode BiDi override/isolate/mark controls (`U+202A..U+202E`, `U+2066..U+2069`, `U+200E`,
     * `U+200F`, `U+061C`), then trims and truncates to at most [maxLen] UTF-16 chars without splitting surrogates.
     */
    fun sanitizeDisplayText(raw: String, maxLen: Int): String {
        if (raw.isEmpty() || maxLen <= 0) return ""
        val sb = StringBuilder(minOf(raw.length, maxLen))
        var i = 0
        val len = raw.length
        while (i < len) {
            val ch = raw[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 < len && raw[i + 1].isLowSurrogate()) {
                    val cp = Character.toCodePoint(ch, raw[i + 1])
                    if (!isForbiddenCodePoint(cp)) {
                        sb.append(ch).append(raw[i + 1])
                    }
                    i += 2
                } else {
                    i++
                }
            } else {
                if (!ch.isLowSurrogate() && !isForbiddenChar(ch)) {
                    sb.append(ch)
                }
                i++
            }
        }
        val trimmed = sb.toString().trim()
        if (trimmed.length <= maxLen) return trimmed
        val end = if (trimmed[maxLen - 1].isHighSurrogate()) maxLen - 1 else maxLen
        return trimmed.substring(0, end)
    }

    private fun isForbiddenChar(ch: Char): Boolean {
        val c = ch.code
        if (c <= 0x1F || c == 0x7F || c in 0x80..0x9F) return true
        if (c in 0x202A..0x202E || c in 0x2066..0x2069 || c == 0x200E || c == 0x200F || c == 0x061C) return true
        return c == 0x2028 || c == 0x2029 || Character.getType(ch) == Character.FORMAT.toInt()
    }

    private fun isForbiddenCodePoint(cp: Int): Boolean =
        Character.getType(cp) == Character.FORMAT.toInt()

    private fun asStrictInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Short -> raw.toInt()
        is Byte -> raw.toInt()
        is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt() else null
        is BigInteger -> if (raw >= BIG_INT_MIN && raw <= BIG_INT_MAX) raw.toInt() else null
        else -> null
    }

    private fun asStrictLong(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        is BigInteger -> if (raw >= BIG_LONG_MIN && raw <= BIG_LONG_MAX) raw.toLong() else null
        else -> null
    }

    private fun stepState(
        raw: String, i: Int, len: Int, state: Expect,
        stack: ArrayList<ContainerFrame>, maxDepth: Int, rejectDuplicateKeys: Boolean
    ): Step = when (state) {
        Expect.FIRST_KEY_OR_OBJ_END -> if (raw[i] == '}') {
            stack.removeAt(stack.lastIndex); Step(i + 1, Expect.AFTER_VALUE)
        } else {
            stepObjectKey(raw, i, len, stack)
        }
        Expect.KEY -> stepObjectKey(raw, i, len, stack)
        Expect.COLON -> if (raw[i] == ':') Step(i + 1, Expect.VALUE) else INVALID_STEP
        Expect.FIRST_VALUE_OR_ARR_END -> if (raw[i] == ']') {
            stack.removeAt(stack.lastIndex); Step(i + 1, Expect.AFTER_VALUE)
        } else {
            consumeValueStart(raw, i, len, stack, maxDepth, rejectDuplicateKeys)
        }
        Expect.VALUE -> consumeValueStart(raw, i, len, stack, maxDepth, rejectDuplicateKeys)
        Expect.AFTER_VALUE -> stepAfterValue(raw[i], i, stack)
    }

    private fun stepObjectKey(raw: String, i: Int, len: Int, stack: ArrayList<ContainerFrame>): Step {
        if (raw[i] != '"') return INVALID_STEP
        val keys = stack.last().keys
        val keyOut = if (keys != null) StringBuilder(16) else null
        val nextIdx = readJsonString(raw, i, len, keyOut)
        if (nextIdx < 0) return INVALID_STEP
        if (keys != null && !keys.add(keyOut.toString())) return INVALID_STEP
        return Step(nextIdx, Expect.COLON)
    }

    private fun stepAfterValue(ch: Char, i: Int, stack: ArrayList<ContainerFrame>): Step =
        if (stack.last().isObject) {
            when (ch) {
                ',' -> Step(i + 1, Expect.KEY)
                '}' -> { stack.removeAt(stack.lastIndex); Step(i + 1, Expect.AFTER_VALUE) }
                else -> INVALID_STEP
            }
        } else {
            when (ch) {
                ',' -> Step(i + 1, Expect.VALUE)
                ']' -> { stack.removeAt(stack.lastIndex); Step(i + 1, Expect.AFTER_VALUE) }
                else -> INVALID_STEP
            }
        }

    private fun consumeValueStart(
        raw: String, start: Int, len: Int,
        stack: ArrayList<ContainerFrame>, maxDepth: Int, rejectDuplicateKeys: Boolean
    ): Step = when (val ch = raw[start]) {
        '{' -> if (stack.size >= maxDepth) INVALID_STEP else {
            stack.add(ContainerFrame(true, if (rejectDuplicateKeys) HashSet() else null))
            Step(start + 1, Expect.FIRST_KEY_OR_OBJ_END)
        }
        '[' -> if (stack.size >= maxDepth) INVALID_STEP else {
            stack.add(ContainerFrame(false, null))
            Step(start + 1, Expect.FIRST_VALUE_OR_ARR_END)
        }
        '"' -> readJsonString(raw, start, len, out = null).let {
            if (it < 0) INVALID_STEP else Step(it, Expect.AFTER_VALUE)
        }
        't' -> if (raw.regionMatches(start, "true", 0, 4)) Step(start + 4, Expect.AFTER_VALUE) else INVALID_STEP
        'f' -> if (raw.regionMatches(start, "false", 0, 5)) Step(start + 5, Expect.AFTER_VALUE) else INVALID_STEP
        'n' -> if (raw.regionMatches(start, "null", 0, 4)) Step(start + 4, Expect.AFTER_VALUE) else INVALID_STEP
        else -> if (ch == '-' || ch in '0'..'9') {
            scanJsonNumber(raw, start, len).let { if (it < 0) INVALID_STEP else Step(it, Expect.AFTER_VALUE) }
        } else {
            INVALID_STEP
        }
    }

    private fun skipWs(raw: String, start: Int, len: Int): Int {
        var i = start
        while (i < len) {
            when (raw[i]) {
                ' ', '\t', '\r', '\n' -> i++
                else -> return i
            }
        }
        return i
    }

    private fun readJsonString(raw: String, startQuote: Int, len: Int, out: StringBuilder?): Int {
        var i = startQuote + 1
        while (i < len) {
            val ch = raw[i]
            when {
                ch == '"' -> return i + 1
                ch == '\\' -> {
                    i = readJsonEscape(raw, i + 1, len, out)
                    if (i < 0) return -1
                }
                ch < ' ' -> return -1
                else -> { out?.append(ch); i++ }
            }
        }
        return -1
    }

    private fun readJsonEscape(raw: String, idx: Int, len: Int, out: StringBuilder?): Int {
        if (idx >= len) return -1
        return when (val esc = raw[idx]) {
            '"', '\\', '/' -> { out?.append(esc); idx + 1 }
            'b' -> { out?.append('\b'); idx + 1 }
            'f' -> { out?.append('\u000C'); idx + 1 }
            'n' -> { out?.append('\n'); idx + 1 }
            'r' -> { out?.append('\r'); idx + 1 }
            't' -> { out?.append('\t'); idx + 1 }
            'u' -> readUnicodeEscape(raw, idx + 1, len, out)
            else -> -1
        }
    }

    private fun readUnicodeEscape(raw: String, hexStart: Int, len: Int, out: StringBuilder?): Int {
        if (hexStart + 3 >= len) return -1
        var code = 0
        for (k in 0 until 4) {
            val digit = hexDigit(raw[hexStart + k])
            if (digit < 0) return -1
            code = (code shl 4) or digit
        }
        out?.append(code.toChar())
        return hexStart + 4
    }

    private fun hexDigit(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun scanJsonNumber(raw: String, start: Int, len: Int): Int {
        var i = start
        if (raw[i] == '-') i++
        if (i >= len) return -1
        when (raw[i]) {
            '0' -> { i++; if (i < len && raw[i] in '0'..'9') return -1 }
            in '1'..'9' -> { i++; while (i < len && raw[i] in '0'..'9') i++ }
            else -> return -1
        }
        if (i < len && raw[i] == '.') {
            i++
            if (i >= len || raw[i] !in '0'..'9') return -1
            while (i < len && raw[i] in '0'..'9') i++
        }
        if (i < len && (raw[i] == 'e' || raw[i] == 'E')) {
            i++
            if (i < len && (raw[i] == '+' || raw[i] == '-')) i++
            if (i >= len || raw[i] !in '0'..'9') return -1
            while (i < len && raw[i] in '0'..'9') i++
        }
        return if (i - start > MAX_JSON_NUMBER_CHARS) -1 else i
    }
}
