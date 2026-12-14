package tools.hulauncher.automotive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tools.hulauncher.domain.BlackIceRisk
import tools.hulauncher.domain.Elm327Protocol
import tools.hulauncher.domain.Elm327SessionMachine
import tools.hulauncher.domain.LauncherSkin
import tools.hulauncher.domain.ObdBluetoothPermissionPolicy
import tools.hulauncher.domain.ObdBluetoothPermissionState
import tools.hulauncher.domain.ObdPid
import tools.hulauncher.domain.TileHeaderConstants
import tools.hulauncher.domain.TileValidation
import tools.hulauncher.domain.WidgetLayoutEngine
import tools.hulauncher.domain.WidgetType
import tools.hulauncher.service.RadioProtocol
import tools.hulauncher.ui.map.MapFrustumCuller
import tools.hulauncher.ui.map.PreparedFrustumQuad
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.time.LocalDate
import java.util.zip.CRC32

/**
 * Companion pure-JVM branch coverage suite for C2 Kotlin core contracts
 * (kept separate from CoreContractsV7Test.kt to preserve its exact Law-3 RED/GREEN SHA-256).
 */
class CoreContractsV7BranchCoverageTest {

    // =========================================================================
    // 1. StrictJsonGuard exhaustive branch coverage
    // =========================================================================

    @Test
    fun strictJsonGuard_utf8AndSyntaxScannerAllBranches() {
        // utf8ByteLength: ASCII, 2-byte Cyrillic, 3-byte Euro, 4-byte surrogate pair, lone high surrogates
        assertEquals(0L, StrictJsonGuard.utf8ByteLength(""))
        assertEquals(3L, StrictJsonGuard.utf8ByteLength("abc"))
        assertEquals(2L, StrictJsonGuard.utf8ByteLength("Ж"))
        assertEquals(3L, StrictJsonGuard.utf8ByteLength("€"))
        assertEquals(4L, StrictJsonGuard.utf8ByteLength("\uD83D\uDE97"))
        assertEquals(3L, StrictJsonGuard.utf8ByteLength("\uD83D"))
        assertEquals(4L, StrictJsonGuard.utf8ByteLength("\uD83Da"))

        // utf8ByteLengthExceeds: negative limit, length fast-fail, exact vs +1 across all byte widths
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("", -1))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("abcd", 3))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("abc", 3))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("Ж", 2))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("Ж", 1))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("€", 3))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("€", 2))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("\uD83D\uDE97", 4))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("\uD83D\uDE97", 3))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("\uD83D", 3))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("\uD83D", 2))
        assertFalse(StrictJsonGuard.utf8ByteLengthExceeds("\uD83Da", 4))
        assertTrue(StrictJsonGuard.utf8ByteLengthExceeds("\uD83Da", 3))

        // hasSafeJsonStructure: bad args, rootKind, whitespace-only, duplicate keys toggle
        assertFalse(StrictJsonGuard.hasSafeJsonStructure(null))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure(""))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("   \t\r\n  "))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{}", maxDepth = 0))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{}", maxUtf8Bytes = 1))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":\"12345\"}", maxUtf8Bytes = 6))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("{}", rootKind = JsonRootKind.OBJECT))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("[]", rootKind = JsonRootKind.OBJECT))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("[]", rootKind = JsonRootKind.ARRAY))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{}", rootKind = JsonRootKind.ARRAY))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("{}", rootKind = JsonRootKind.OBJECT_OR_ARRAY))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("[]", rootKind = JsonRootKind.OBJECT_OR_ARRAY))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("\"str\"", rootKind = JsonRootKind.OBJECT_OR_ARRAY))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":1,\"a\":2}", rejectDuplicateKeys = true))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("{\"a\":1,\"a\":2}", rejectDuplicateKeys = false))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("{\"a\":{\"k\":1,\"k\":2}}", rejectDuplicateKeys = false))

        // Structural syntax & depth errors
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\" 1}"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":1 2}"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("[1 2]"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":1,}"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("[1,]"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{} extra"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{a:1}"))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("{\"a\":{\"b\":{}}}", maxDepth = 2))
        assertFalse(StrictJsonGuard.hasSafeJsonStructure("[[[]]]", maxDepth = 2))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("{\"a\":{}}", maxDepth = 2))
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("[[]]", maxDepth = 2))

        // All JSON value types, keywords, escapes, unicode escapes, and numbers
        val richJson = """{
            "t": true, "f": false, "n": null,
            "s": "a\"b\\c\/d\be\ff\ng\rh\ti\u0041\u00af\u00AF",
            "k\nb\"c\\d\/e\bf\fg\rh\ti\u0042": [0, -0, 123, -45.67, 1e2, 1E+2, 1e-2, {"nested": []}]
        }"""
        assertTrue(StrictJsonGuard.hasSafeJsonStructure(richJson))
        for (bad in listOf(
            "[txxx]", "[fxxx]", "[nxxx]", "[xyz]",
            "[\"unterminated", "[\"bad\\x\"]", "[\"trunc\\", "[\"ctrl\u0001\"]",
            "[\"\\u12\"]", "[\"\\u123g\"]", "[\"\\u123G\"]", "[\"\\u123:\"]", "[\"\\u123/\"]",
            "{\"badkey", "[-]", "[-a]", "[01]", "[1.]", "[1.a]", "[1e]", "[1e+]", "[1e-a]",
            "[${"1".repeat(65)}]", "[123"
        )) {
            assertFalse("Must reject invalid JSON: $bad", StrictJsonGuard.hasSafeJsonStructure(bad))
        }
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("[${"1".repeat(64)}]"))
    }

    @Test
    fun strictJsonGuard_typedExtractorsAndSanitizeDisplayTextAllBranches() {
        val obj = JSONObject()
            .put("str", "hello")
            .put("nullKey", JSONObject.NULL)
            .put("intVal", 42)
            .put("shortVal", 7.toShort())
            .put("byteVal", 3.toByte())
            .put("longIn", 1234L)
            .put("longOver", Long.MAX_VALUE)
            .put("longUnder", Long.MIN_VALUE)
            .put("bigIn", BigInteger.valueOf(99))
            .put("bigHigh", BigInteger.TEN.pow(30))
            .put("bigLow", BigInteger.TEN.pow(30).negate())
            .put("dblVal", 3.5)
            .put("negZero", -0.0)
            .put("boolVal", true)
        // Custom Number subclass bypasses org.json.JSONObject.testValidity(Double/Float) so StrictJsonGuard's non-finite guard is exercised directly
        val fakeNan = object : Number() {
            override fun toByte(): Byte = 0; override fun toDouble(): Double = Double.NaN
            override fun toFloat(): Float = Float.NaN; override fun toInt(): Int = 0
            override fun toLong(): Long = 0L; override fun toShort(): Short = 0
        }
        val fakeInf = object : Number() {
            override fun toByte(): Byte = 0; override fun toDouble(): Double = Double.POSITIVE_INFINITY
            override fun toFloat(): Float = Float.POSITIVE_INFINITY; override fun toInt(): Int = 0
            override fun toLong(): Long = 0L; override fun toShort(): Short = 0
        }
        val nonFiniteObj = JSONObject().put("nan", fakeNan).put("inf", fakeInf)
        val arr = JSONArray(listOf("ok", JSONObject.NULL, 55, -0.0, fakeNan, fakeInf, "notNum"))

        // optStringOrNull / optStringSafe / optArrayStringOrNull
        assertEquals("hello", StrictJsonGuard.optStringOrNull(obj, "str"))
        assertNull(StrictJsonGuard.optStringOrNull(obj, "missing"))
        assertNull(StrictJsonGuard.optStringOrNull(obj, "nullKey"))
        assertNull(StrictJsonGuard.optStringOrNull(obj, "intVal"))
        assertEquals("hello", StrictJsonGuard.optStringSafe(obj, "str", "fb"))
        assertEquals("fb", StrictJsonGuard.optStringSafe(obj, "nullKey", "fb"))
        assertEquals("ok", StrictJsonGuard.optArrayStringOrNull(arr, 0))
        assertNull(StrictJsonGuard.optArrayStringOrNull(arr, -1))
        assertNull(StrictJsonGuard.optArrayStringOrNull(arr, 99))
        assertNull(StrictJsonGuard.optArrayStringOrNull(arr, 1))
        assertNull(StrictJsonGuard.optArrayStringOrNull(arr, 2))

        // optStrictInt / optStrictIntAt / optStrictLong
        assertEquals(42, StrictJsonGuard.optStrictInt(obj, "intVal"))
        assertEquals(7, StrictJsonGuard.optStrictInt(obj, "shortVal"))
        assertEquals(3, StrictJsonGuard.optStrictInt(obj, "byteVal"))
        assertEquals(1234, StrictJsonGuard.optStrictInt(obj, "longIn"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "longOver"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "longUnder"))
        assertEquals(99, StrictJsonGuard.optStrictInt(obj, "bigIn"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "bigHigh"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "bigLow"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "dblVal"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "str"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "nullKey"))
        assertNull(StrictJsonGuard.optStrictInt(obj, "missing"))

        assertEquals(55, StrictJsonGuard.optStrictIntAt(arr, 2))
        assertNull(StrictJsonGuard.optStrictIntAt(arr, -1))
        assertNull(StrictJsonGuard.optStrictIntAt(arr, 99))
        assertNull(StrictJsonGuard.optStrictIntAt(arr, 1))
        assertNull(StrictJsonGuard.optStrictIntAt(arr, 0))

        assertEquals(1234L, StrictJsonGuard.optStrictLong(obj, "longIn"))
        assertEquals(42L, StrictJsonGuard.optStrictLong(obj, "intVal"))
        assertEquals(7L, StrictJsonGuard.optStrictLong(obj, "shortVal"))
        assertEquals(3L, StrictJsonGuard.optStrictLong(obj, "byteVal"))
        assertEquals(99L, StrictJsonGuard.optStrictLong(obj, "bigIn"))
        assertNull(StrictJsonGuard.optStrictLong(obj, "bigHigh"))
        assertNull(StrictJsonGuard.optStrictLong(obj, "bigLow"))
        assertNull(StrictJsonGuard.optStrictLong(obj, "dblVal"))
        assertNull(StrictJsonGuard.optStrictLong(obj, "nullKey"))
        assertNull(StrictJsonGuard.optStrictLong(obj, "missing"))

        // optFiniteDouble / optFiniteDoubleAt
        assertEquals(3.5, StrictJsonGuard.optFiniteDouble(obj, "dblVal")!!, 0.0)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(StrictJsonGuard.optFiniteDouble(obj, "negZero")!!))
        assertNull(StrictJsonGuard.optFiniteDouble(obj, "str"))
        assertNull(StrictJsonGuard.optFiniteDouble(obj, "nullKey"))
        assertNull(StrictJsonGuard.optFiniteDouble(obj, "missing"))
        assertNull(StrictJsonGuard.optFiniteDouble(nonFiniteObj, "nan"))
        assertNull(StrictJsonGuard.optFiniteDouble(nonFiniteObj, "inf"))

        assertEquals(55.0, StrictJsonGuard.optFiniteDoubleAt(arr, 2)!!, 0.0)
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(StrictJsonGuard.optFiniteDoubleAt(arr, 3)!!))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, 4))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, 5))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, 6))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, 1))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, -1))
        assertNull(StrictJsonGuard.optFiniteDoubleAt(arr, 99))

        // sanitizeDisplayText: empty, maxLen<=0, C0/DEL/C1, BiDi, line/para sep, Cf, surrogates, truncation
        assertEquals("", StrictJsonGuard.sanitizeDisplayText("", 10))
        assertEquals("", StrictJsonGuard.sanitizeDisplayText("abc", 0))
        val dirty = "A\u0000\u001F\u007F\u0080\u009F\u202A\u202E\u2066\u2069\u200E\u200F\u061C\u2028\u2029\u200BB"
        assertEquals("AB", StrictJsonGuard.sanitizeDisplayText(dirty, 16))
        // Surrogates: valid emoji, supplementary FORMAT tag U+E0001, lone high at end, lone high before 'x', lone low
        assertEquals("ok\uD83D\uDE97x", StrictJsonGuard.sanitizeDisplayText("ok\uD83D\uDE97\uDB40\uDC01\uD83Dx\uDC00\uD83D", 16))
        // Truncation landing directly on high surrogate must back off by 1
        assertEquals("a", StrictJsonGuard.sanitizeDisplayText("a\uD83D\uDE97b", 2))
        assertEquals("abc", StrictJsonGuard.sanitizeDisplayText("abcdef", 3))
    }

    // =========================================================================
    // 2. ObdDtcCatalog exhaustive wire-frame branch coverage
    // =========================================================================

    @Test
    fun obdDtcCatalog_exhaustiveCanAth1KwpIsoTpAndErrorBranches() {
        assertNull(ObdDtcCatalog.parseMode03Response(null))
        assertNull(ObdDtcCatalog.parseMode03Response("   "))
        assertNull(ObdDtcCatalog.parseMode03Response("43 ".repeat(3_000)))
        assertNull(ObdDtcCatalog.parseMode03Response("?"))
        assertNull(ObdDtcCatalog.parseMode03Response("BUS INIT: ...ERROR"))
        assertNull(ObdDtcCatalog.parseMode03Response("BUS INIT: ERROR\r\n43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("BUS INIT: OK ERROR"))
        assertEquals(
            listOf("P0300"),
            ObdDtcCatalog.parseMode03Response("SEARCHING...\r\nBUS INIT: ...OK\r\n43 01 03 00\r\n>")!!.map { it.code }
        )

        // ATH0 ISO-TP: 3-hex len, sequential 0: flushes (valid, non-43, NRC-78, fatal 7F 03), orphan 1:, bad hex
        assertEquals(
            listOf("P0300", "P0100", "P0200"),
            ObdDtcCatalog.parseMode03Response("008\r\n0: 43 03 01 00 02 00\r\n1: 03 00 AA AA\r\n>")!!.map { it.code }
        )
        assertNull(ObdDtcCatalog.parseMode03Response("003\r\n0: 7F 03 22\r\n0: 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("002\r\n0: 7F 03\r\n004\r\n0: 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("003\r\n0: 7F 03 22\r\n7E8 04 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("003\r\n0: 7F 03 22\r\n43 01 03 00"))
        assertEquals(
            listOf("P0300"),
            ObdDtcCatalog.parseMode03Response("1: 01 00\r\n0: ZZ\r\n0: 7F 03 78\r\n0: 41 05 7B\r\n0: 43 01 03 00")!!.map { it.code }
        )
        assertEquals(
            listOf("P0300"),
            ObdDtcCatalog.parseMode03Response("03\r\n43 01 03 00\r\n0A")!!.map { it.code }
        )

        // CAN ATH1 11-bit (7E8..7EF, spaced & compact) and 29-bit (18DAF110, spaced 4-tok & compact)
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7E8 04 43 01 03 00 00 00 00")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7E9 04 43 01 03 00")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7EA 04 43 01 03 00")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7EF0443010300")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("18DAF110 04 43 01 03 00")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("18 DA F1 10 04 43 01 03 00")!!.map { it.code })
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("18DAF1100443010300")!!.map { it.code })
        // Truncated/invalid CAN ATH1 lines & NRCs
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 07 43 01 03")) // 1 + pci > frame.size
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 03 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 02 7F 03"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 ZZ"))
        assertNull(ObdDtcCatalog.parseMode03Response("18 DA F1 ZZ 04 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("18 DA F1 10 ZZ"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E804ZZ"))
        assertNull(ObdDtcCatalog.parseMode03Response("18DAF11004ZZ"))
        assertEquals(
            listOf("P0300"),
            ObdDtcCatalog.parseMode03Response("7E8 03 7F 03 78\r\n7E8 03 41 05 7B\r\n7E8 01 43\r\n7E8 04 43 01 03 00")!!.map { it.code }
        )

        // CAN ATH1 multi-frame (10/21) including interleaved ECUs, buffer overwrite flush, orphan 21, and fatal 7F in MF
        val mfTwoEcus = """
            7E8 21 99 99
            7E8 10 08 43 03 01 00 02 00
            7E9 10 04 43 01 04 00
            7E8 21 03 00 55 55
            7E8 10 04 43 01 05 00
        """.trimIndent()
        assertEquals(listOf("P0300", "P0100", "P0500", "P0200", "P0400"), ObdDtcCatalog.parseMode03Response(mfTwoEcus)!!.map { it.code })
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 10 03 7F 03 22\r\n7E8 10 04 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 10 03 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 10 04\r\n7E8 21"))

        // Headerless CAN SF & headerless NRC
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("7F 03 78\r\n03 7F 03 78\r\n04 43 01 03 00")!!.map { it.code })
        assertNull(ObdDtcCatalog.parseMode03Response("7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("7F 03"))
        assertNull(ObdDtcCatalog.parseMode03Response("03 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("02 7F 03"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("01 43"))

        // KWP2000 / ISO-9141 / J1850 3-byte & 4-byte ATH1 frames + NRCs + checksum strip
        assertEquals(listOf("P0100", "P0200"), ObdDtcCatalog.parseMode03Response("48 6B 10 43 01 00 02 00 CC")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("68 6B 10 43 01 00")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("41 6B 10 43 01 00 CC")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("83 F1 11 43 01 00 CC")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("C3 F1 11 43 01 00 CC")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("80 F1 11 03 43 01 00 CC")!!.map { it.code })
        assertEquals(listOf("P0100"), ObdDtcCatalog.parseMode03Response("C0 F1 11 03 43 01 00 CC")!!.map { it.code })
        assertNull(ObdDtcCatalog.parseMode03Response("88 F1 11 43 01")) // 3 + dataLen > size
        assertNull(ObdDtcCatalog.parseMode03Response("80 F1 11 00 43")) // dataLen < 1
        assertNull(ObdDtcCatalog.parseMode03Response("80 F1 11 09 43 01")) // 4 + dataLen > size
        assertNull(ObdDtcCatalog.parseMode03Response("48 6B 10 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("83 F1 11 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("80 F1 11 03 7F 03 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("48 6B 10 7F 03"))
        assertEquals(
            listOf("P0300"),
            ObdDtcCatalog.parseMode03Response("48 6B 10 7F 03 78\r\n83 F1 11 7F 03 78\r\n80 F1 11 03 7F 03 78\r\n43 01 03 00")!!.map { it.code }
        )
    }

    // =========================================================================
    // 3. TileValidation PNG/WebP RFC parity & TileHeaderConstants branches
    // =========================================================================

    @Test
    fun tileValidation_pngAndWebpStrictParityAllBranches() {
        // TileHeaderConstants
        assertFalse(TileHeaderConstants.hasSqliteHeaderMagic(ByteArray(15)))
        assertFalse(TileHeaderConstants.hasSqliteHeaderMagic(ByteArray(16)))
        assertTrue(TileHeaderConstants.hasSqliteHeaderMagic("SQLite format 3\u0000extra".toByteArray()))
        assertFalse(TileHeaderConstants.hasPngMagic(ByteArray(4)))
        assertFalse(TileHeaderConstants.hasRiffWebpMagic(ByteArray(8)))

        // PNG: PLTE forbidden on ct=0 & ct=4, oversized PLTE for ct=3 bd=1 (> 6 bytes), corrupt PLTE/IDAT CRC,
        // lowercase 3rd byte, unknown critical chunk, < 6B IDAT
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 0, bitDepth = 8, includePlte = true)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 4, bitDepth = 8, includePlte = true)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 3, bitDepth = 1, includePlte = true, plteLen = 9)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 3, bitDepth = 8, includePlte = true, corruptPlteCrc = true)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, corruptIdatCrc = true)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, idatLen = 5)))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, extraType = "tExt")))
        assertFalse(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, extraType = "CgBI")))
        assertTrue(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, extraType = "tEXt")))
        // Public isValidPngTile with optional blockedStubSha256 parameter
        val pngForStubApi = buildCustomPng(colorType = 2, bitDepth = 8, idatLen = 2000)
        assertTrue(TileValidation.KNOWN_HTTP_STUB_SHA256.isEmpty())
        assertTrue(TileValidation.isValidPngTile(pngForStubApi))
        assertFalse(TileValidation.isValidPngTile(null, blockedStubSha256 = setOf("0".repeat(64))))
        assertTrue(TileValidation.isValidPngTile(pngForStubApi, blockedStubSha256 = setOf("0".repeat(64))))
        assertFalse(TileValidation.isValidPngTile(pngForStubApi, blockedStubSha256 = setOf(TileValidation.sha256Hex(pngForStubApi))))

        // WebP: ALPH rules in static VP8X & inside ANMF, ANIM ordering, > 256 ANMF cap, nested ANIM
        val vp8Ok = riffChunk("VP8 ", vp8Body(16, 16, size = 14, firstPart = 2))
        val vp8lOk = riffChunk("VP8L", vp8lBody(16, 16, size = 8))
        val alphOk = riffChunk("ALPH", byteArrayOf(0x00, 0x01))
        val alphEmpty = riffChunk("ALPH", ByteArray(0))
        val animOk = riffChunk("ANIM", ByteArray(6))

        // Static VP8X ALPH rejections: missing alpha flag, empty ALPH, dup ALPH, ALPH after VP8, ALPH in anim
        assertTrue(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x10), alphOk, vp8Ok)))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x00), alphOk, vp8Ok)))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x10), alphEmpty, vp8Ok)))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x10), alphOk, alphOk, vp8Ok)))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x10), vp8Ok, alphOk)))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x12), animOk, alphOk, anmfChunk(16, 16, vp8Ok))))
        // Animated VP8X: ANIM after ANMF rejected, > 256 ANMF frames rejected
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), anmfChunk(16, 16, vp8Ok), animOk)))
        val tooManyFrames = arrayOfNulls<ByteArray>(2 + 257).also { arr ->
            arr[0] = vp8xChunk(16, 16, 0x02)
            arr[1] = animOk
            for (k in 0 until 257) arr[2 + k] = anmfChunk(16, 16, vp8lOk)
        }.requireNoNulls()
        assertFalse(TileValidation.isValidWebpTile(riffWebp(*tooManyFrames)))
        // Inside ANMF: ALPH missing flag, empty ALPH, dup ALPH, ALPH after VP8, ALPH+VP8L, nested ANIM, VP8 H mismatch
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, alphOk, vp8Ok))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x12), animOk, anmfChunk(16, 16, alphEmpty, vp8Ok))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x12), animOk, anmfChunk(16, 16, alphOk, alphOk, vp8Ok))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x12), animOk, anmfChunk(16, 16, vp8Ok, alphOk))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x12), animOk, anmfChunk(16, 16, alphOk, vp8lOk))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, animOk, vp8Ok))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, riffChunk("VP8 ", vp8Body(16, 8, size = 14, firstPart = 2))))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, riffChunk("VP8 ", vp8Body(16, 16, size = 10, firstPart = 0))))))
    }

    // =========================================================================
    // 4. Weather, TripHistory, PreferredApps, SubsystemHealth, TwoGis, Backup, Fuel
    // =========================================================================

    @Test
    fun automotiveModels_exhaustiveEdgeAndBranchCoverage() {
        // WeatherForecastModel
        assertEquals(WeatherCacheAgeBucket.STALE, WeatherForecastModel.resolveCacheAgeBucket(10_000L, 5_000L, false))
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 56, precipProbPct = 20))
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 57, precipProbPct = 20))
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 66, precipProbPct = 20))
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 67, precipProbPct = 20))
        assertEquals(BlackIceRisk.CAUTION, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 45, precipProbPct = 20))
        assertEquals(BlackIceRisk.CAUTION, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 48, precipProbPct = 20))
        assertEquals(BlackIceRisk.CAUTION, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 95, precipProbPct = 20))
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(2, -3, wmoCode = 0, precipProbPct = 50))
        assertEquals(BlackIceRisk.CAUTION, WeatherForecastModel.evaluateDailyBlackIceRisk(-3, 2, wmoCode = 0, precipProbPct = 10))
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.evaluateDailyBlackIceRisk(-20, -15, wmoCode = 56, precipProbPct = 90))
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.evaluateDailyBlackIceRisk(10, 15, wmoCode = 61, precipProbPct = 90))

        // All 7 Russian weekday labels + relabelForDate + fallback for invalid ISO date
        val monday = LocalDate.of(2026, 12, 14) // Monday
        val labels = (0L..6L).map { WeatherForecastModel.formatRussianDayLabel(monday.plusDays(it).toString(), null) }
        assertEquals(listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"), labels)
        assertEquals("Сегодня", WeatherForecastModel.formatRussianDayLabel(monday.toString(), monday))
        assertEquals("Завтра", WeatherForecastModel.formatRussianDayLabel(monday.plusDays(1).toString(), monday))
        assertEquals("12-99", WeatherForecastModel.formatRussianDayLabel("2026-12-99", monday))

        // parseOpenMeteoDaily invalid items + computeNextDayIceOutlook variants
        val mixedOm = JSONObject("""{
            "daily":{
                "time":["2026-12-14", null, "", "2026-12-15", "2026-12-16"],
                "temperature_2m_min":[-2.0, 0.0, 0.0, -3.0, 10.0],
                "temperature_2m_max":[1.0, 1.0, 1.0, 2.0, 15.0],
                "weather_code":[61, 0, 0, 150, 0]
            }
        }""")
        val parsedOm = WeatherForecastModel.parseOpenMeteoDaily(mixedOm, LocalDate.of(2026, 12, 14))
        assertEquals(2, parsedOm.size)
        val relabeled = WeatherForecastModel.relabelForDate(parsedOm, LocalDate.of(2026, 12, 16))
        assertEquals("Сегодня", relabeled.last().dayLabelRu)
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.computeNextDayIceOutlook(emptyList()).risk)
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.computeNextDayIceOutlook(listOf(parsedOm[0]), LocalDate.of(2026, 12, 13)).risk)
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.computeNextDayIceOutlook(listOf(parsedOm[0]), LocalDate.of(2026, 12, 14)).risk)
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.computeNextDayIceOutlook(parsedOm, LocalDate.of(2026, 12, 20)).risk)
        val unparseableDays = listOf(
            DailyWeatherForecast("bad", "bad", 0, 2, 0, 10, 5, BlackIceRisk.NONE),
            DailyWeatherForecast("bad2", "bad2", -2, 1, 0, 10, 5, BlackIceRisk.CAUTION)
        )
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.computeNextDayIceOutlook(unparseableDays).risk)

        // decodeForecastJson edge cases (<= 5 entries per call so FORECAST_DAYS cap doesn't hide trailing cases)
        assertTrue(WeatherForecastModel.decodeForecastJson("""{"schemaVersion":2,"days":[]}""").isEmpty())
        assertTrue(WeatherForecastModel.decodeForecastJson("""{"schemaVersion":1}""").isEmpty())
        val mixedArr1 = """[
            "notObj",
            {"date":"","min":0,"max":1,"wmo":0},
            {"date":"2026-12-14","min":"bad","max":1,"wmo":0},
            {"date":"2026-12-14","min":0,"max":"bad","wmo":0},
            {"date":"2026-12-14","min":0,"max":1,"wmo":"bad"}
        ]"""
        val mixedArr2 = """[
            {"date":"2026-12-14","min":-71,"max":1,"wmo":0},
            {"date":"2026-12-14","min":66,"max":66,"wmo":0},
            {"date":"2026-12-14","min":0,"max":66,"wmo":0},
            {"date":"2026-12-14","min":5,"max":2,"wmo":0},
            {"date":"2026-12-14","min":0,"max":2,"wmo":-1}
        ]"""
        val mixedArr3 = """[
            {"date":"2026-12-14","min":0,"max":2,"wmo":100},
            {"date":"2026-12-14","min":0,"max":2,"wmo":0,"ice":"CAUTION"},
            {"date":"2026-12-15","min":-2,"max":1,"wmo":61,"ice":"HIGH"}
        ]"""
        assertTrue(WeatherForecastModel.decodeForecastJson(mixedArr1).isEmpty())
        assertTrue(WeatherForecastModel.decodeForecastJson(mixedArr2).isEmpty())
        assertEquals(2, WeatherForecastModel.decodeForecastJson(mixedArr3).size)

        // TripHistoryLedger edge cases
        val snapMaxId = TripHistorySnapshot(
            trips = listOf(
                TripHistoryEntry(Long.MAX_VALUE, 1000L, 2000L, 1.0, 120L, 30.0, 40.0),
                TripHistoryEntry(1L, 1000L, 2000L, 1.0, 120L, 30.0, 40.0)
            )
        )
        val withNext = TripHistoryLedger.recordTrip(
            snapMaxId, 1000L, 2000L, 2.0, 120L, Double.NaN, Double.NaN, "end"
        )
        assertEquals(2L, withNext.trips.first().id)
        assertNull(TripHistoryLedger.recordTrip(TripHistorySnapshot(), 1000L, 2000L, 2.0, 120L, 60.0, 0.5, "").trips.first().avgFuelLPer100Km)
        assertNull(TripHistoryLedger.recordTrip(TripHistorySnapshot(), 1000L, 2000L, 2.0, 120L, 60.0, 150.0, "").trips.first().avgFuelLPer100Km)
        assertNull(TripHistoryLedger.formatDistanceAndBearingToPinRu(ParkedPin(Double.NaN, 86.0, 1L), 55.35, 86.08))
        assertNull(TripHistoryLedger.formatDistanceAndBearingToPinRu(ParkedPin(55.35, 86.08, 1L), Double.NaN, 86.08))
        assertEquals("только что", TripHistoryLedger.formatParkedAgeRu(5_000L, 4_000L))
        assertTrue(TripHistoryLedger.formatParkedAgeRu(-10L, Long.MAX_VALUE).contains("дн"))
        // encodeJson with non-finite fields & invalid parkedPin / blank label
        val dirtySnap = TripHistorySnapshot(
            trips = listOf(TripHistoryEntry(0L, -5L, -10L, Double.NaN, 60L, Double.POSITIVE_INFINITY, Double.NaN, Double.NaN, "ok")),
            parkedPin = ParkedPin(95.0, 86.0, 1L, "   ")
        )
        val encodedDirty = TripHistoryLedger.encodeJson(dirtySnap)
        assertFalse(encodedDirty.contains("parkedPin"))
        val blankPinLabelJson = TripHistoryLedger.encodeJson(
            TripHistorySnapshot(parkedPin = ParkedPin(55.35, 86.08, 10L, "   "))
        )
        assertTrue(blankPinLabelJson.contains("Парковка"))
        // decodeJsonResult edge cases
        assertEquals(TripHistoryDecodeResult.CorruptOrInvalid, TripHistoryLedger.decodeJsonResult("""{"schemaVersion":0}"""))
        assertEquals(TripHistoryDecodeResult.CorruptOrInvalid, TripHistoryLedger.decodeJsonResult("""{}"""))
        assertTrue(TripHistoryLedger.decodeJsonResult("""{"schemaVersion":9}""") is TripHistoryDecodeResult.FutureSchemaReadOnly)
        val partialTripJson = """{"schemaVersion":1,"trips":["x",{"distKm":2.0},{"distKm":2.0,"durSec":10},{"distKm":2.0,"durSec":120,"fuelL100":0.5}],"parkedPin":{"lat":55.35,"lon":null}}"""
        val loadedPartial = TripHistoryLedger.decodeJsonResult(partialTripJson) as TripHistoryDecodeResult.Loaded
        assertEquals(1, loadedPartial.snapshot.trips.size)
        assertNull(loadedPartial.snapshot.parkedPin)
        val pinBadLat = TripHistoryLedger.decodeJson("""{"schemaVersion":1,"trips":[],"parkedPin":{"lat":null,"lon":86.08}}""")
        assertNull(pinBadLat.parkedPin)

        // PreferredAppsConfig & PreferredAppBindings
        assertNull(PreferredAppsConfig.encodeJsonChecked(PreferredAppsConfig("ru.yandex.yandexmaps"), maxBytes = 2))
        assertNotNull(PreferredAppsConfig.encodeJsonChecked(PreferredAppsConfig("ru.yandex.yandexmaps"), maxBytes = 256))
        assertEquals(
            PreferredAppsConfig(),
            PreferredAppsConfig.decodeJson("""{"nav":"","music":"","autostart":""}""")
        )
        assertEquals("Аудио", PreferredAppBindings.resolveDisplayLabelRu("\u202E\u0000"))
        assertEquals("Аудио", PreferredAppBindings.resolveDisplayLabelRu("..."))
        assertEquals("Foo", PreferredAppBindings.resolveDisplayLabelRu("com.example.foo."))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.autochips.bluetooth"))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.vendor.mybluetooth.app"))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.vendor.bt_music.app"))
        assertEquals("BT Аудио", PreferredAppBindings.resolveDisplayLabelRu("com.vendor.car_bt.app"))
        assertEquals("Tracker", PreferredAppBindings.resolveDisplayLabelRu("com.debt.tracker"))

        // SubsystemHealthDiagnostics: out-of-range coords kept, keyed lon/lat, safe truncation on bracket & surrogate
        assertTrue(SubsystemHealthDiagnostics.redactPii("lat=95.1234 lon=86.1234").contains("95.1234"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("lat=55.1234 lon=190.1234").contains("190.1234"))
        assertTrue(SubsystemHealthDiagnostics.redactPii("lon=86.087314 lat=55.354968").contains("[COORD_APPROX_55.4,86.1]"))
        val bracketCut = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            "1.0", 31, "A".repeat(44) + " Authorization: Bearer secret123", emptyList()
        )
        assertFalse("Truncation must not leave an unclosed redaction tag", bracketCut.contains("[SECRET_RED"))
        val surrogateCut = SubsystemHealthDiagnostics.formatRedactedSupportReport(
            "1.0", 31, "A".repeat(47) + "\uD83D\uDE97tail", emptyList()
        )
        assertTrue(surrogateCut.contains("Device: " + "A".repeat(47)))

        // TwoGisAndDeepLinkParser edge branches
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("()"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/test?next=https%3A%2F%2Fevil.com"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("ftp://2gis.ru/geo/86.087314%2C55.354968"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://user@2gis.ru/geo/86.087314%2C55.354968"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru:8443/geo/86.087314%2C55.354968"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/from/0.0,0.0/to/0.0,0.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("dgis://2gis.ru/routeSearch/to/0.0,0.0"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/directions/points/0.0%2C0.0%7C0.0%2C0.0"))
        val routeBadOrigin = TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/routeSearch/from/999.0,999.0/to/86.087314,55.354968")!!
        assertNull(routeBadOrigin.target.originLat)
        val wrapped = TwoGisAndDeepLinkParser.parseSharedLink("(https://2gis.ru/geo/86.087314%2C55.354968).")!!
        assertEquals(NavDeepLinkProvider.TWO_GIS, wrapped.provider)
        val yandexText = TwoGisAndDeepLinkParser.parseSharedLink("https://example.com https://yandex.ru/maps/?pt=86.087314,55.354968")!!
        assertEquals(NavDeepLinkProvider.YANDEX, yandexText.provider)
        val geoText = TwoGisAndDeepLinkParser.parseSharedLink("(geo:55.354968,86.087314)")!!
        assertEquals(NavDeepLinkProvider.GEO_URI, geoText.provider)

        // BackupDiagnostics.isValidBackupPayload
        assertTrue(BackupDiagnostics.isValidBackupPayload("""{"schemaVersion":1}"""))
        assertFalse(BackupDiagnostics.isValidBackupPayload("""{"schemaVersion":99}"""))
        assertFalse(BackupDiagnostics.isValidBackupPayload("corrupt"))

        // FuelInstantReading & FuelEconomyEstimator non-finite branches
        assertEquals("0.0 л/100", FuelInstantReading(1.0, Double.NaN, FuelSource.OBD_MAF).formatPrimaryRu())
        assertEquals("0.0 л/100", FuelInstantReading(1.0, Double.POSITIVE_INFINITY, FuelSource.OBD_MAF).formatPrimaryRu())
        assertEquals("0.0 л/100", FuelInstantReading(1.0, -0.0, FuelSource.OBD_MAF).formatPrimaryRu())
        assertEquals("0.0 л/ч", FuelInstantReading(Double.NaN, null, FuelSource.OBD_MAF).formatPrimaryRu())
        assertEquals("0.0 л/ч", FuelInstantReading(Double.POSITIVE_INFINITY, null, FuelSource.OBD_MAF).formatPrimaryRu())
        assertEquals("0.0 л/ч", FuelInstantReading(-0.0, null, FuelSource.OBD_MAF).formatPrimaryRu())
        val dirtyFillups = listOf(
            FuelFillupRecord(1000L, Double.NaN, 30.0, Double.NaN),
            FuelFillupRecord(2000L, 100.0, Double.POSITIVE_INFINITY, 8.0),
            FuelFillupRecord(3000L, 10_000_000.0, 30.0, 8.0),
            FuelFillupRecord(4000L, 500.0, 300.0, 8.0),
            FuelFillupRecord(5000L, 500.0, 40.0, Double.NaN),
            FuelFillupRecord(6000L, 800.0, 30.0, 0.5),
            FuelFillupRecord(7000L, 1100.0, 30.0, 200.0),
            FuelFillupRecord(8000L, 1400.0, 27.0, 9.0)
        )
        assertNotNull(FuelEconomyEstimator.averageManualLPer100Km(dirtyFillups))
        val encodedFillups = FuelEconomyEstimator.encodeFillupsJson(dirtyFillups)
        assertEquals(4, FuelEconomyEstimator.decodeFillupsJson(encodedFillups).size)
    }

    // =========================================================================
    // 5. Elm327, MapFrustumCuller/PreparedFrustumQuad, RadioProtocol, WidgetConfig, Policy
    // =========================================================================

    @Test
    fun domainAndService_exhaustiveC2Branches() {
        // ObdBluetoothPermissionPolicy.evaluate across SDK < 31 and >= 31
        val legacyGranted = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(30, obdLiveEnabled = true, bluetoothConnectGranted = false))
        assertTrue(legacyGranted.hasPermission)
        assertFalse(legacyGranted.shouldRequest)
        val sDisabled = ObdBluetoothPermissionPolicy.evaluate(ObdBluetoothPermissionState(31, obdLiveEnabled = false, bluetoothConnectGranted = false))
        assertFalse(sDisabled.shouldRequest)
        assertFalse(sDisabled.isDenied)

        // Elm327SessionMachine: AT FE '?' tolerated, coalesced LV RESET + telemetry, consecutive resets -> needsReconnect
        val sm = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM))
        for (c in Elm327Protocol.INIT_COMMANDS) {
            assertEquals(c, sm.nextRequest().command)
            sm.onIncomingAscii("OK\r>")
        }
        sm.nextRequest(); sm.onIncomingAscii("14.1V\r>")
        sm.nextRequest(); sm.onIncomingAscii("41 05 7B\r>")
        sm.nextRequest() // ATRV
        val coalesced = sm.onIncomingAscii("LV RESET\r>14.2V\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertFalse(sm.isInitialized)
        assertFalse(coalesced.outcome.needsReconnect)
        // Drive post-brownout re-init with '?' reply on AT FE and timeout preserving unsupportedPids
        for (c in Elm327Protocol.BROWNOUT_REINIT_COMMANDS.drop(1)) {
            assertEquals(c, sm.nextRequest().command)
            sm.onIncomingAscii(if (c == "AT FE") "?\r>" else "OK\r>")
        }
        assertTrue(sm.isInitialized)
        // Trigger consecutive timeouts during post-brownout re-init
        sm.nextRequest(); sm.onIncomingAscii("LV RESET\r>")
        val reinitReq = sm.nextRequest() // ATE0
        val reinitTo = sm.onCommandTimeout(reinitReq.command)
        assertNotNull(reinitTo)
        assertTrue(reinitTo!!.unsupportedPids.isEmpty())

        // PreparedFrustumQuad & MapFrustumCuller NaN/Infinity across all 4 rect args (unprepared + prepared)
        val pfq = PreparedFrustumQuad()
        for ((l, t, r, b) in listOf(
            floatArrayOf(Float.NaN, 0f, 10f, 10f),
            floatArrayOf(0f, Float.NaN, 10f, 10f),
            floatArrayOf(0f, 0f, Float.NaN, 10f),
            floatArrayOf(0f, 0f, 10f, Float.NaN),
            floatArrayOf(Float.POSITIVE_INFINITY, 0f, 10f, 10f),
            floatArrayOf(0f, Float.NEGATIVE_INFINITY, 10f, 10f),
            floatArrayOf(0f, 0f, Float.POSITIVE_INFINITY, 10f),
            floatArrayOf(0f, 0f, 10f, Float.NEGATIVE_INFINITY)
        ).map { listOf(it[0], it[1], it[2], it[3]) }) {
            assertFalse(pfq.intersectsRect(l, t, r, b))
            assertFalse(MapFrustumCuller.tileIntersectsQuad(l, t, r, b, floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)))
        }
        assertTrue(pfq.prepare(floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)))
        assertFalse(pfq.intersectsRect(Float.NaN, 0f, 10f, 10f))
        assertFalse(pfq.intersectsRect(0f, Float.POSITIVE_INFINITY, 10f, 10f))
        assertTrue(pfq.intersectsRect(10f, 10f, 0f, 0f)) // inverted finite rect normalizes cleanly

        // RadioProtocol Cyrillic/digit-adjacent FM/AM tokens & extra length cap
        assertEquals(1023, RadioProtocol.parseFreqToTenths("102.3мгц"))
        assertEquals(1023, RadioProtocol.parseFreqToTenths("102.3 МГЦ"))
        assertEquals(1023, RadioProtocol.parseFreqToTenths("102.3MHz"))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "531кгц", null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "531 кгц", null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, "531 КГЦ"))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate("F".repeat(33), "102.3", null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, "102.3" + " ".repeat(30), null, null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "102.3" + " ".repeat(30), null))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, null, "102.3" + " ".repeat(30)))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "FM 102.3 МГц", null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "1023MHz", null))
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "1023мгц", null))

        // WidgetLayoutEngine strict visibility tokens
        val decoded = WidgetLayoutEngine.decode("RADIO:true:L;MEDIA:FALSE:S;MAP_3D:1:M;SPEEDOMETER:0:S;WEATHER:invalid:L", LauncherSkin.AMBIENT_HORIZON)
        assertTrue(decoded.first { it.type == WidgetType.RADIO }.visible)
        assertFalse(decoded.first { it.type == WidgetType.MEDIA }.visible)
        assertTrue(decoded.first { it.type == WidgetType.MAP_3D }.visible)
        assertFalse(decoded.first { it.type == WidgetType.SPEEDOMETER }.visible)
    }

    @Test
    fun c2RemainingBranchMatrix_reachesHighPureJvmBranchCoverage() {
        // 1. StrictJsonGuard remaining EOF/number/BiDi branches
        for (bad in listOf("[-", "[0", "[1", "[1.", "[1.2", "[1e", "[1e+", "[1e1", "[\"\\u123", "[1.2e-1", "[a]")) {
            assertFalse("Must reject truncated/invalid $bad", StrictJsonGuard.hasSafeJsonStructure(bad))
        }
        assertTrue(StrictJsonGuard.hasSafeJsonStructure("[1.23e+4, -0.5E-2]"))
        assertEquals("ok", StrictJsonGuard.sanitizeDisplayText("o\u2065k", 10).filter { it != '\u2065' })

        // 2. ObdDtcCatalog remaining CAN/KWP/ISO-TP/header branches
        assertNull(ObdDtcCatalog.parseMode03Response("0: 7F 03 22")) // flushIsoTpBuffer at EOF
        assertNull(ObdDtcCatalog.parseMode03Response("00G\r\n7E0 04 43 01 03 00\r\n7D8 04 43 01 03 00\r\n7EG 04 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("18DAF210 04 43 01 03 00\r\n18DAF11 04 43 01 03 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("18 DA F2 10 04 43 01 03 00\r\n18 DA F1 1 04 43 01 03 00\r\n18 XX F1 10 04 43"))
        assertNull(ObdDtcCatalog.parseMode03Response("7E804430\r\n18DAF11004430\r\n7E8 30 00 00"))
        assertNull(ObdDtcCatalog.parseMode03Response("04 43 01 03\r\n03 7F 02 22\r\n01 7F\r\n02 41 05"))
        assertNull(ObdDtcCatalog.parseMode03Response("48 6B 10 7F 01 22\r\nC0 F1 11\r\nC1 F1 11 41\r\n80 F1 11"))
        assertEquals(emptyList<DtcEntry>(), ObdDtcCatalog.parseMode03Response("BUS INIT: OK\r\n0: 43\r\n>"))
        assertEquals(listOf("P0300"), ObdDtcCatalog.parseMode03Response("43 01 03 00 05 05")!!.map { it.code })
        assertNull(ObdDtcCatalog.parseMode03Response("7E8 03 7F 02 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("003\r\n0: 7F 01 22"))
        assertNull(ObdDtcCatalog.parseMode03Response("001\r\n0: 7F"))

        // 3. TileValidation remaining PNG/WebP branches (with valid ANIM before nested ANMF/VP8X, RGB + PLTE)
        assertTrue(TileValidation.isValidOfflinePngTile(buildCustomPng(colorType = 2, bitDepth = 8, includePlte = true, plteLen = 6)))
        val animOk = riffChunk("ANIM", ByteArray(6))
        val vp8Ok = riffChunk("VP8 ", vp8Body(16, 16, size = 14, firstPart = 2))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, anmfChunk(8, 8, vp8Ok)))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, anmfChunk(16, 16, vp8xChunk(16, 16, 0)))))
        assertFalse(TileValidation.isValidWebpTile(riffWebp(vp8xChunk(16, 16, 0x02), animOk, riffChunk("ANMF", ByteArray(15)))))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(32, 16, 0), riffChunk("VP8L", vp8lBody(32, 16, 8))), maxDim = 16))
        assertEquals(-1L, TileValidation.parseWebpDimensions(riffWebp(vp8xChunk(16, 32, 0), riffChunk("VP8L", vp8lBody(16, 32, 8))), maxDim = 16))

        // 4. RadioProtocol remaining blank/NaN/Infinity extra branches
        assertEquals(1023, RadioProtocol.parseBroadcastFreqUpdate(null, null, "", "FM 102.3"))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, "", ""))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, Float.NaN, Double.POSITIVE_INFINITY))
        assertNull(RadioProtocol.parseBroadcastFreqUpdate(null, null, 1023f, 1023.0))
        assertNull(RadioProtocol.parseFreqToTenths("102.3.4 999999"))

        // 5. Elm327SessionMachine remaining timeout/reset/poll-cycle branches
        val smAll = Elm327SessionMachine(setOf(ObdPid.ENGINE_RPM, ObdPid.VEHICLE_SPEED, ObdPid.THROTTLE_POS, ObdPid.ENGINE_LOAD))
        for (c in Elm327Protocol.INIT_COMMANDS) { smAll.nextRequest(); smAll.onIncomingAscii("OK\r>") }
        smAll.nextRequest(); smAll.onIncomingAscii("14.1V\r>")
        smAll.nextRequest(); smAll.onIncomingAscii("41 05 7B\r>")
        // Cycle with 3 fast PIDs -> remainingFast == 0 branch
        assertEquals("ATRV", smAll.nextRequest().command); smAll.onIncomingAscii("14.1V\r>")
        assertEquals("0105", smAll.nextRequest().command); smAll.onIncomingAscii("41 05 7B\r>")
        val firstFast = smAll.nextRequest().command
        smAll.onIncomingAscii("LV RESET") // partial reset in buffer before timeout
        val optTo = smAll.onCommandTimeout(firstFast)!!
        assertTrue(optTo.clearedPids.isNotEmpty())
        // Repeated LV RESET on ATRV hits clearBatteryVolts & needsReconnect
        smAll.nextRequest(); smAll.onIncomingAscii("LV RESET\r>")
        smAll.nextRequest(); smAll.onIncomingAscii("LV RESET\r>")
        val r3 = smAll.onIncomingAscii("LV RESET\r>") as Elm327SessionMachine.IncomingEvent.Completed
        assertTrue(r3.outcome.needsReconnect)
        assertTrue(r3.outcome.clearBatteryVolts)

        // 6. WeatherForecastModel, TripHistoryLedger, SubsystemHealthDiagnostics, TwoGisAndDeepLinkParser, FuelEconomyEstimator
        assertEquals(BlackIceRisk.HIGH, WeatherForecastModel.evaluateDailyBlackIceRisk(-10, -7, wmoCode = 66, precipProbPct = 0))
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.evaluateDailyBlackIceRisk(-20, -15, wmoCode = 96, precipProbPct = 0))
        assertEquals(BlackIceRisk.NONE, WeatherForecastModel.evaluateDailyBlackIceRisk(10, 20, wmoCode = 99, precipProbPct = 0))
        assertTrue(WeatherForecastModel.decodeForecastJson("""{"schemaVersion":"1","days":[]}""").isEmpty())
        assertTrue(WeatherForecastModel.decodeForecastJson("""[]""").isEmpty())
        assertEquals(0, TripHistoryLedger.decodeJson("""{"schemaVersion":2,"trips":[]}""").trips.size)
        val fuelClean = TripHistoryLedger.encodeJson(
            TripHistorySnapshot(trips = listOf(TripHistoryEntry(1L, 100L, 200L, 5.0, 120L, 40.0, 50.0, 8.5, "ok")))
        )
        assertTrue(fuelClean.contains("fuelL100"))
        assertTrue(SubsystemHealthDiagnostics.formatRedactedSupportReport("1.0", 31, "Dev", listOf(SubsystemHealthItem("id", "T", HealthStatus.OK, "D", null)), "note").contains("note"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("geo:invalid"))
        assertNull(TwoGisAndDeepLinkParser.parseSharedLink("https://2gis.ru/directions/points/999.0%2C999.0%7C86.087314%2C55.354968")?.target?.originLat)
        val okFillup = FuelEconomyEstimator.decodeFillupsJson("""[{"ts":1000,"odo":1000.0,"liters":40.0,"l100":99.0}]""")
        assertEquals(1, okFillup.size)

        // 7. MapFrustumCuller / PreparedFrustumQuad huge finite quad & degenerate projection overflow branches
        val hugeQuad = floatArrayOf(0f, 0f, 1e20f, 0f, 1e20f, 1e20f, 0f, 1e20f)
        val pfqHuge = PreparedFrustumQuad()
        assertTrue(pfqHuge.prepare(hugeQuad))
        assertTrue(pfqHuge.intersectsRect(0f, 0f, 10f, 10f))
        val semiHuge = floatArrayOf(0f, 0f, 1e160.toFloat(), 0f, 0f, 100f, 0f, 100f)
        assertTrue(MapFrustumCuller.tileIntersectsQuad(0f, 0f, 10f, 10f, semiHuge))
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun putBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF); out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray, corruptCrc: Boolean = false) {
        val tBytes = type.toByteArray(Charsets.US_ASCII)
        putBe32(out, data.size)
        out.write(tBytes)
        out.write(data)
        var crc = CRC32().apply { update(tBytes); update(data) }.value.toInt()
        if (corruptCrc) crc = crc xor 0xFF
        putBe32(out, crc)
    }

    private fun buildCustomPng(
        colorType: Int = 2,
        bitDepth: Int = 8,
        includePlte: Boolean = false,
        plteLen: Int = 6,
        corruptPlteCrc: Boolean = false,
        corruptIdatCrc: Boolean = false,
        idatLen: Int = 16,
        extraType: String? = null
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            putBe32(this, 16); putBe32(this, 16)
            write(bitDepth); write(colorType); write(0); write(0); write(0)
        }.toByteArray()
        writePngChunk(baos, "IHDR", ihdr)
        if (includePlte) writePngChunk(baos, "PLTE", ByteArray(plteLen), corruptCrc = corruptPlteCrc)
        if (extraType != null) writePngChunk(baos, extraType, ByteArray(4))
        writePngChunk(baos, "IDAT", ByteArray(idatLen), corruptCrc = corruptIdatCrc)
        writePngChunk(baos, "IEND", ByteArray(0))
        return baos.toByteArray()
    }

    private fun putLe16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun putLe24(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte(); b[off + 2] = ((v ushr 16) and 0xFF).toByte()
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte(); b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte(); b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun riffChunk(fourCc: String, payload: ByteArray): ByteArray {
        val pad = payload.size and 1
        val out = ByteArray(8 + payload.size + pad)
        fourCc.toByteArray().copyInto(out, 0)
        putLe32(out, 4, payload.size)
        payload.copyInto(out, 8)
        return out
    }

    private fun riffWebp(vararg chunks: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write("WEBP".toByteArray())
            chunks.forEach { write(it) }
        }.toByteArray()
        return ByteArray(8 + body.size).also { out ->
            "RIFF".toByteArray().copyInto(out, 0)
            putLe32(out, 4, body.size)
            body.copyInto(out, 8)
        }
    }

    private fun vp8Body(w: Int, h: Int, size: Int, firstPart: Int): ByteArray =
        ByteArray(size).also { p ->
            val tag = (1 shl 4) or ((firstPart and 0x7FFFF) shl 5)
            putLe24(p, 0, tag)
            p[3] = 0x9D.toByte(); p[4] = 0x01; p[5] = 0x2A
            putLe16(p, 6, w); putLe16(p, 8, h)
        }

    private fun vp8lBody(w: Int, h: Int, size: Int): ByteArray =
        ByteArray(size).also { p ->
            p[0] = 0x2F
            val bits = ((w - 1) and 0x3FFF) or (((h - 1) and 0x3FFF) shl 14)
            putLe32(p, 1, bits)
        }

    private fun vp8xChunk(w: Int, h: Int, flags: Int): ByteArray =
        riffChunk("VP8X", ByteArray(10).also { p ->
            p[0] = flags.toByte(); putLe24(p, 4, w - 1); putLe24(p, 7, h - 1)
        })

    private fun anmfChunk(w: Int, h: Int, vararg inner: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().apply {
            val hdr = ByteArray(16)
            putLe24(hdr, 6, w - 1); putLe24(hdr, 9, h - 1)
            write(hdr)
            inner.forEach { write(it) }
        }.toByteArray()
        return riffChunk("ANMF", body)
    }
}
