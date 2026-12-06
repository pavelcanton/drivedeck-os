package tools.hulauncher.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import kotlin.random.Random

class DataSecurityAndJsonPropertyFuzzTest {

    @Test
    fun jsonSecurity_arrayDepthBoundaryMalformedNumbersRawNewlinesAndAll8EscapeDuplicates() {
        // Outer '{' is depth 1; 31 nested '[' => depth 32 (pass); 32 nested '[' => depth 33 (fail)
        val depth32 = "{\"a\":" + "[".repeat(31) + "1" + "]".repeat(31) + "}"
        val depth33 = "{\"a\":" + "[".repeat(32) + "1" + "]".repeat(32) + "}"
        assertTrue("Depth 32 array must pass", DataJsonSecurity.isSafeJsonObject(depth32))
        assertFalse("Depth 33 array must fail", DataJsonSecurity.isSafeJsonObject(depth33))

        // Malformed RFC 8259 numbers
        val badNumbers = listOf("01", "-01", "00", "1.", "-1.", "1e+", "1E-", "1e", "-", ".5", "+1", "1.2.3")
        for (num in badNumbers) {
            assertFalse("Malformed number '$num' must fail", DataJsonSecurity.isSafeJsonObject("{\"n\":$num}"))
        }
        val goodNumbers = listOf("0", "-0", "1", "-42", "0.5", "-0.125", "1e0", "1E+12", "3.14e-2")
        for (num in goodNumbers) {
            assertTrue("Valid number '$num' must pass", DataJsonSecurity.isSafeJsonObject("{\"n\":$num}"))
        }

        // All 8 non-\u JSON escape-equivalent duplicate keys
        val dupCases = listOf(
            "{\"a\\/b\":1,\"a/b\":2}",
            "{\"a\\bb\":1,\"a\\u0008b\":2}",
            "{\"a\\fb\":1,\"a\\u000cb\":2}",
            "{\"a\\nb\":1,\"a\\u000ab\":2}",
            "{\"a\\rb\":1,\"a\\u000db\":2}",
            "{\"a\\tb\":1,\"a\\u0009b\":2}",
            "{\"a\\\"b\":1,\"a\\u0022b\":2}",
            "{\"a\\\\b\":1,\"a\\u005cb\":2}"
        )
        for (json in dupCases) {
            assertFalse("Escape-equivalent duplicate key must fail: $json", DataJsonSecurity.isSafeJsonObject(json))
        }

        // Raw CR/LF inside JSON string values and keys must be rejected
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"k\":\"line1\nline2\"}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"k\":\"line1\rline2\"}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"bad\nkey\":1}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"bad\rkey\":1}"))
    }

    @Test
    fun jsonSecurity_500ValidRfc8259ObjectsAnd500MutatedAdversarialStrings() {
        val rng = Random(0xDA7A_1001L)
        for (i in 0 until 500) {
            val json = generateValidJsonObject(rng, depth = 1)
            assertTrue("Valid RFC 8259 JSON #$i must pass: $json", DataJsonSecurity.isSafeJsonObject(json))
            // Cross-check with org.json parser
            val parsed = JSONObject(json)
            assertTrue(parsed.length() >= 0)
        }

        for (i in 0 until 500) {
            val base = generateValidJsonObject(rng, depth = 1)
            val mutated = mutateString(rng, base)
            // Must never throw regardless of arbitrary corruption
            DataJsonSecurity.isSafeJsonObject(mutated)
        }
    }

    private fun generateValidJsonObject(rng: Random, depth: Int): String {
        val count = rng.nextInt(5)
        val sb = StringBuilder("{")
        for (idx in 0 until count) {
            if (idx > 0) sb.append(',')
            sb.append('"').append("k").append(idx).append('_').append(randomEscapedAscii(rng, 4)).append("\":")
            sb.append(generateValidJsonValue(rng, depth + 1))
        }
        sb.append('}')
        return sb.toString()
    }

    private fun generateValidJsonValue(rng: Random, depth: Int): String {
        val kind = if (depth >= 5) rng.nextInt(4) else rng.nextInt(6)
        return when (kind) {
            0 -> "\"${randomEscapedAscii(rng, 10)}\""
            1 -> when (rng.nextInt(4)) {
                0 -> "0"
                1 -> "${if (rng.nextBoolean()) "-" else ""}${1 + rng.nextInt(99999)}"
                2 -> "${rng.nextInt(-500, 500)}.${rng.nextInt(1000)}"
                else -> "${rng.nextInt(1, 99)}e${if (rng.nextBoolean()) "+" else "-"}${rng.nextInt(10)}"
            }
            2 -> if (rng.nextBoolean()) "true" else "false"
            3 -> "null"
            4 -> generateValidJsonObject(rng, depth)
            else -> {
                val n = rng.nextInt(4)
                (0 until n).joinToString(",", "[", "]") { generateValidJsonValue(rng, depth + 1) }
            }
        }
    }

    private fun randomEscapedAscii(rng: Random, maxLen: Int): String {
        val tokens = arrayOf("a", "Z", "0", "_", " ", "\\/", "\\b", "\\f", "\\n", "\\r", "\\t", "\\\"", "\\\\", "\\u0410")
        val n = rng.nextInt(maxLen + 1)
        return buildString { repeat(n) { append(tokens[rng.nextInt(tokens.size)]) } }
    }

    private fun mutateString(rng: Random, s: String): String {
        if (s.isEmpty()) return "{"
        val pos = rng.nextInt(s.length)
        return when (rng.nextInt(6)) {
            0 -> s.substring(0, pos)
            1 -> s.substring(0, pos) + "\\u12" + s.substring(pos)
            2 -> s.substring(0, pos) + "\n" + s.substring(pos)
            3 -> s.substring(0, pos) + "[" + s.substring(pos)
            4 -> s.substring(0, pos) + "," + s.substring(pos)
            else -> s.substring(0, pos) + "01" + s.substring(pos)
        }
    }

    @Test
    fun netSecurity_independentRfc6890And9637CidrOracleOverBoundariesAnd1000RandomAddresses() {
        val v4Blocked = listOf(
            cidr4("0.0.0.0", 8),
            cidr4("10.0.0.0", 8),
            cidr4("100.64.0.0", 10),
            cidr4("127.0.0.0", 8),
            cidr4("169.254.0.0", 16),
            cidr4("172.16.0.0", 12),
            cidr4("192.0.0.0", 24),
            cidr4("192.0.2.0", 24),
            cidr4("192.88.99.0", 24),
            cidr4("192.168.0.0", 16),
            cidr4("198.18.0.0", 15),
            cidr4("198.51.100.0", 24),
            cidr4("203.0.113.0", 24),
            cidr4("224.0.0.0", 3)
        )
        fun oracleV4Public(b: ByteArray): Boolean {
            val v = toUnsignedBigInt(b)
            return v4Blocked.none { it.contains(v) }
        }

        val v6Global = cidr6("2000:0000:0000:0000:0000:0000:0000:0000", 3)
        val v6Mapped = cidr6("0000:0000:0000:0000:0000:ffff:0000:0000", 96)
        val v6Nat64 = cidr6("0064:ff9b:0000:0000:0000:0000:0000:0000", 96)
        val v6BlockedInGlobal = listOf(
            cidr6("2001:0000:0000:0000:0000:0000:0000:0000", 23),
            cidr6("2001:0db8:0000:0000:0000:0000:0000:0000", 32),
            cidr6("2002:0000:0000:0000:0000:0000:0000:0000", 16),
            cidr6("3fff:0000:0000:0000:0000:0000:0000:0000", 20)
        )
        fun oracleV6Public(b: ByteArray): Boolean {
            val v = toUnsignedBigInt(b)
            if (v6Mapped.contains(v) || v6Nat64.contains(v)) {
                return oracleV4Public(byteArrayOf(b[12], b[13], b[14], b[15]))
            }
            if (!v6Global.contains(v)) return false
            return v6BlockedInGlobal.none { it.contains(v) }
        }

        // Exact (start-1, start, end, end+1) boundaries for every IPv4 CIDR
        val max32 = BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE)
        for (c in v4Blocked) {
            for (cand in listOf(c.start.subtract(BigInteger.ONE), c.start, c.end, c.end.add(BigInteger.ONE))) {
                if (cand < BigInteger.ZERO || cand > max32) continue
                val bytes = toFixedBytes(cand, 4)
                assertEquals("IPv4 boundary mismatch ${bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }}", oracleV4Public(bytes), DataNetSecurity.isPublicIpv4(bytes))
            }
        }

        // Exact (start-1, start, end, end+1) boundaries for every IPv6 CIDR + named edge addresses
        val max128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
        for (c in v6BlockedInGlobal + listOf(v6Global, v6Mapped, v6Nat64)) {
            for (cand in listOf(c.start.subtract(BigInteger.ONE), c.start, c.end, c.end.add(BigInteger.ONE))) {
                if (cand < BigInteger.ZERO || cand > max128) continue
                val bytes = toFixedBytes(cand, 16)
                assertEquals("IPv6 boundary mismatch", oracleV6Public(bytes), DataNetSecurity.isPublicIpv6(bytes))
            }
        }
        // Explicit mutant-killing IPv6 spot checks (2001::/23 IETF protocol assignments RFC 6890/8190 + 3fff::/20 edge)
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:0005:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:0030:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:01ff:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:001f:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:002f:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("2001:0002:0001:0000:0000:0000:0000:0001")))
        assertTrue(DataNetSecurity.isPublicIpv6(parseFullV6("2001:0200:0000:0000:0000:0000:0000:0001")))
        assertFalse(DataNetSecurity.isPublicIpv6(parseFullV6("3fff:0fff:0000:0000:0000:0000:0000:0001")))
        assertTrue(DataNetSecurity.isPublicIpv6(parseFullV6("3fff:1000:0000:0000:0000:0000:0000:0001")))

        // 1,000 seeded random 4B & 16B addresses
        val rng = Random(0xDA7A_2002L)
        for (i in 0 until 500) {
            val v4 = ByteArray(4) { rng.nextInt(256).toByte() }
            assertEquals("Random v4 #$i", oracleV4Public(v4), DataNetSecurity.isPublicIpv4(v4))

            val v6 = ByteArray(16) { rng.nextInt(256).toByte() }
            // Bias half of random v6 into 2000::/3 and special prefixes for deeper coverage
            when (i % 5) {
                0 -> { v6[0] = 0x20; v6[1] = 0x01 }
                1 -> { v6[0] = 0x3F; v6[1] = 0xFF.toByte() }
                2 -> { for (k in 0..9) v6[k] = 0; v6[10] = 0xFF.toByte(); v6[11] = 0xFF.toByte() }
                3 -> { v6[0] = 0x00; v6[1] = 0x64; v6[2] = 0xFF.toByte(); v6[3] = 0x9B.toByte(); for (k in 4..11) v6[k] = 0 }
                else -> Unit
            }
            assertEquals("Random v6 #$i", oracleV6Public(v6), DataNetSecurity.isPublicIpv6(v6))
        }
    }

    @Test
    fun textSanitizer_500SeededUnicodeStringsPreserveIdempotenceBoundsAndZeroControlLeaks() {
        val rng = Random(0xDA7A_3003L)
        val hostilePieces = arrayOf(
            "A", "Я", "7", " ", "\t", "\n", "\u0000", "\u001F", "\u007F", "\u0085", "\u009F",
            "\u200E", "\u202E", "\u2066", "\u2069", "\uFEFF", "\u034F",
            "\uFDD0", "\uFDEF", "\uFFFE", "\uFFFF",
            "\uE000", "\uF8FF",
            "\uD83D", "\uDE00", // unpaired high / low surrogates
            "\uD83D\uDE97",     // valid car emoji surrogate pair
            "\u0301", "\u2028", "\u2029", "\u00A0"
        )
        for (i in 0 until 500) {
            val len = rng.nextInt(80)
            val raw = buildString { repeat(len) { append(hostilePieces[rng.nextInt(hostilePieces.size)]) } }
            val maxLen = 1 + rng.nextInt(40)
            val out = DataTextSanitizer.sanitizeDisplayText(raw, maxLen)
            assertTrue("Case #$i length ${out.length} > $maxLen", out.length <= maxLen)
            assertEquals("Case #$i idempotence failed", out, DataTextSanitizer.sanitizeDisplayText(out, maxLen))

            var idx = 0
            while (idx < out.length) {
                val ch = out[idx]
                assertFalse("Case #$i unpaired low surrogate at $idx", ch.isLowSurrogate())
                val cp = if (ch.isHighSurrogate()) {
                    assertTrue("Case #$i dangling high surrogate at $idx", idx + 1 < out.length && out[idx + 1].isLowSurrogate())
                    val pair = Character.toCodePoint(ch, out[idx + 1])
                    idx += 2
                    pair
                } else {
                    idx++
                    ch.code
                }
                val type = Character.getType(cp)
                assertFalse("Case #$i BiDi/FORMAT leak U+%04X".format(cp), type == Character.FORMAT.toInt())
                assertFalse("Case #$i CONTROL leak U+%04X".format(cp), type == Character.CONTROL.toInt() || cp < 0x20 || cp in 0x7F..0x9F)
                assertFalse("Case #$i PUA leak U+%04X".format(cp), type == Character.PRIVATE_USE.toInt())
                assertFalse("Case #$i noncharacter leak U+%04X".format(cp), cp in 0xFDD0..0xFDEF || (cp and 0xFFFF) >= 0xFFFE)
            }
        }
    }

    private data class CidrRange(val start: BigInteger, val end: BigInteger) {
        fun contains(v: BigInteger): Boolean = v >= start && v <= end
    }

    private fun cidr4(ip: String, prefix: Int): CidrRange {
        val parts = ip.split('.').map { it.toInt() }
        val base = toUnsignedBigInt(byteArrayOf(parts[0].toByte(), parts[1].toByte(), parts[2].toByte(), parts[3].toByte()))
        val hostBits = 32 - prefix
        val mask = BigInteger.ONE.shiftLeft(hostBits).subtract(BigInteger.ONE)
        val start = base.andNot(mask)
        return CidrRange(start, start.or(mask))
    }

    private fun cidr6(fullIp: String, prefix: Int): CidrRange {
        val base = toUnsignedBigInt(parseFullV6(fullIp))
        val hostBits = 128 - prefix
        val mask = BigInteger.ONE.shiftLeft(hostBits).subtract(BigInteger.ONE)
        val start = base.andNot(mask)
        return CidrRange(start, start.or(mask))
    }

    private fun parseFullV6(full: String): ByteArray {
        val groups = full.split(':')
        val out = ByteArray(16)
        for (i in 0 until 8) {
            val v = groups[i].toInt(16)
            out[i * 2] = ((v ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (v and 0xFF).toByte()
        }
        return out
    }

    private fun toUnsignedBigInt(bytes: ByteArray): BigInteger = BigInteger(1, bytes)

    @Test
    fun jsonSecurity_rejectsAllRawControlChars0x00To0x1FAnd100DigitNumbers() {
        for (code in 0x00..0x1F) {
            val ch = code.toChar()
            assertFalse("Raw U+%04X in value".format(code), DataJsonSecurity.isSafeJsonObject("{\"v\":\"x${ch}y\"}"))
            assertFalse("Raw U+%04X in key".format(code), DataJsonSecurity.isSafeJsonObject("{\"k${ch}\":1}"))
        }
        assertTrue(DataJsonSecurity.isSafeJsonObject("""{"ok":"a\u0000\b\f\n\r\t\u001f"}"""))
        assertTrue(DataJsonSecurity.isSafeJsonObject("{\"n\":${"7".repeat(64)}}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"n\":${"7".repeat(65)}}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"n\":${"9".repeat(100)}}"))
        assertFalse(DataJsonSecurity.isSafeJsonObject("{\"n\":-${"1".repeat(64)}}"))
    }

    private fun toFixedBytes(v: BigInteger, len: Int): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(len)
        val copyLen = minOf(raw.size, len)
        System.arraycopy(raw, raw.size - copyLen, out, len - copyLen, copyLen)
        return out
    }
}
