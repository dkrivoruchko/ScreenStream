package io.screenstream.shared.qr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class QrCodeTest {
    @Test
    fun selectsSmallestVersionAtEachByteModeCapacityBoundary() {
        byteModeCapacities.forEachIndexed { index, capacityBytes ->
            val version = index + 1
            val qr = QrCode("a".repeat(capacityBytes))
            assertEquals("Version $version", version * 4 + 17, qr.modulesPerSide)
            assertFunctionPatterns(qr)
            if (version < 40) {
                assertEquals("After version $version", qr.modulesPerSide + 4, QrCode("a".repeat(capacityBytes + 1)).modulesPerSide)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { QrCode("a".repeat(2332)) }
    }

    @Test
    fun preservesUtf8BytesAndAddsEciOnlyForNonAsciiText() {
        val texts = listOf(
            "",
            "http://10.0.2.15:8080/",
            "rtsp://[::1]:8554/",
            "https://s.example/?a=%20&b=+#p=Ab3",
            "http://a/екран/😀?q=é",
            "https://例え.example/路径",
            "http://a/é12", // Fills version 1 with ECI, leaving no terminator.
            "é",
            "e\u0301",
            "😀",
        )
        for (text in texts) {
            val qr = QrCode(text)
            val (eciAssignment, payloadBytes) = readSingleBlockPayload(qr)
            assertArrayEquals(text, text.toByteArray(Charsets.UTF_8), payloadBytes)
            assertEquals(text, if (text.any { it.code > 127 }) 26 else null, eciAssignment)
        }
    }

    @Test
    fun matchesZxingVersionsMasksAndMatrixChecksums() {
        // ZXing core 3.6.0 Encoder.encode(url, M, hints), automatic mask, CHARACTER_SET=UTF-8 only
        // for non-ASCII. CRC32 covers getMatrix().getArray() row by row, one byte (0 or 1) per module.
        fun assertSymbol(url: String, expectedVersion: Int, expectedMask: Int, expectedCrc32: Long) {
            val qr = QrCode(url)
            assertEquals("Version $expectedVersion", expectedVersion * 4 + 17, qr.modulesPerSide)
            assertEquals("Mask for version $expectedVersion", expectedMask, readMaskFromFormatBits(qr))
            val crc = CRC32()
            for (y in 0 until qr.modulesPerSide) {
                for (x in 0 until qr.modulesPerSide) crc.update(if (qr[x, y]) 1 else 0)
            }
            assertEquals("Matrix for version $expectedVersion", expectedCrc32, crc.value)
        }

        assertSymbol("http://a/é12", 1, 1, 0x92F1FE63)
        assertSymbol("rtsp://10.0.2.15:8554/screen", 3, 3, 0x9E9EA36E)
        assertSymbol("http://[2001:db8:1234:5678:abcd:ef01:1234:5678]:8080/?token=0123456789abcdefghijklmnopqrstuv", 6, 2, 0x29A1DFB6)

        val digits = (0..999).joinToString("")
        fun viewerUrl(id: String) = "https://s.example/?id=$id#p=Ab3xyz"
        assertSymbol(viewerUrl(digits.take(121)), 8, 2, 0xC21DA814) // Unequal block lengths.
        assertSymbol(viewerUrl("é" + digits.take(179)), 10, 2, 0x388B3E14) // ECI and 16-bit count, exact fit.
        assertSymbol(viewerUrl(digits.take(1422)), 32, 2, 0x7634FAB0) // Special alignment spacing.
        assertSymbol(viewerUrl(digits.take(2300)), 40, 2, 0xF7A85E3F)
    }

    @Test
    fun eachBlockHasZeroSyndromesUntilAnEccBitIsFlipped() {
        // Versions 1–6 have equal-size blocks: count, data codewords, ECC codewords.
        val blockLayouts = listOf(
            Triple(1, 16, 10), Triple(1, 28, 16), Triple(1, 44, 26),
            Triple(2, 32, 18), Triple(2, 43, 24), Triple(4, 27, 16),
        )
        for ((index, layout) in blockLayouts.withIndex()) {
            val version = index + 1
            val (blockCount, dataPerBlock, eccPerBlock) = layout
            val urlPrefix = when (version) {
                4 -> "http://[2001:db8::1]:8080/?token="
                5 -> "https://s.example/?id=stream#p="
                6 -> "rtsp://[2001:db8::1]:8554/screen?token="
                else -> "http://a/"
            }
            val url = urlPrefix + "x".repeat(byteModeCapacities[index] - urlPrefix.length)
            val interleaved = readInterleavedCodewords(QrCode(url))
            assertEquals(blockCount * (dataPerBlock + eccPerBlock), interleaved.size)
            for (blockIndex in 0 until blockCount) {
                val block = ByteArray(dataPerBlock + eccPerBlock) { interleaved[it * blockCount + blockIndex] }
                assertTrue("Version $version block $blockIndex parity", hasZeroSyndromes(block, eccPerBlock))
                block[block.lastIndex] = (block.last().toInt() xor 1).toByte()
                assertFalse("Version $version block $blockIndex changed codeword", hasZeroSyndromes(block, eccPerBlock))
            }
        }
    }

    @Test
    fun includesEciOverheadInVersionSelection() {
        assertEquals(21, QrCode("é" + "a".repeat(11)).modulesPerSide) // 13 bytes plus ECI fit version 1.
        assertEquals(25, QrCode("é" + "a".repeat(12)).modulesPerSide)
        assertEquals(53, QrCode("é" + "a".repeat(177)).modulesPerSide) // 179 bytes fit version 9.
        assertEquals(57, QrCode("é" + "a".repeat(178)).modulesPerSide)
        assertEquals(177, QrCode("é" + "a".repeat(2328)).modulesPerSide)
        assertThrows(IllegalArgumentException::class.java) { QrCode("é" + "a".repeat(2329)) }
    }

    @Test
    fun formatInformationIdentifiesAllEightMasks() {
        val observedMasks = mutableSetOf<Int>()
        for (sampleIndex in 0 until 256) {
            val qr = QrCode("https://s.example/" + "x".repeat(sampleIndex) + "?id=$sampleIndex")
            observedMasks += readMaskFromFormatBits(qr)
            if (observedMasks.size == 8) break
        }
        assertEquals((0..7).toSet(), observedMasks)
    }

    @Test
    fun centersWholePixelModulesWithinAWhiteQuietZone() {
        for (text in listOf("http://a/", "http://a/екран/😀", "a".repeat(2331))) {
            val qr = QrCode(text)
            for (sizePx in listOf(qr.modulesPerSide + 8, (qr.modulesPerSide + 8) * 2, (qr.modulesPerSide + 8) * 2 + 7)) {
                val pixels = qr.renderPixels(sizePx)
                val moduleSizePx = sizePx / (qr.modulesPerSide + 8)
                val startInsetPx = (sizePx - qr.modulesPerSide * moduleSizePx) / 2
                val endInsetPx = sizePx - startInsetPx - qr.modulesPerSide * moduleSizePx
                assertEquals(sizePx * sizePx, pixels.size)
                assertTrue(startInsetPx >= 4 * moduleSizePx)
                assertTrue(endInsetPx >= 4 * moduleSizePx)
                assertTrue(kotlin.math.abs(startInsetPx - endInsetPx) <= 1)
                for (y in 0 until sizePx) {
                    for (x in 0 until sizePx) {
                        val insideSymbol = x in startInsetPx until sizePx - endInsetPx && y in startInsetPx until sizePx - endInsetPx
                        val dark = insideSymbol && qr[(x - startInsetPx) / moduleSizePx, (y - startInsetPx) / moduleSizePx]
                        assertEquals("Pixel ($x,$y) of $sizePx", if (dark) BLACK else WHITE, pixels[y * sizePx + x])
                    }
                }
            }
        }
    }

    @Test
    fun rejectsInvalidBitmapSizesWithoutChangingVersion() {
        val qr = QrCode("http://a/")
        for (sizePx in listOf(Int.MIN_VALUE, -1, 0, qr.modulesPerSide + 7, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { qr.renderPixels(sizePx) }
        }
        assertEquals(21, qr.modulesPerSide)
        assertEquals(29 * 29, qr.renderPixels(29).size)
        assertEquals(193 * 193, qr.renderPixels(193).size)
    }

    private fun assertFunctionPatterns(qr: QrCode) {
        for ((left, top) in listOf(0 to 0, qr.modulesPerSide - 7 to 0, 0 to qr.modulesPerSide - 7)) {
            for (y in 0..6) {
                for (x in 0..6) {
                    val dark = x == 0 || x == 6 || y == 0 || y == 6 || (x in 2..4 && y in 2..4)
                    assertEquals(dark, qr[left + x, top + y])
                }
            }
        }
        for (i in 8 until qr.modulesPerSide - 8) {
            assertEquals(i % 2 == 0, qr[i, 6])
            assertEquals(i % 2 == 0, qr[6, i])
        }
        assertTrue(qr[8, qr.modulesPerSide - 8])
        readMaskFromFormatBits(qr)
        val version = (qr.modulesPerSide - 17) / 4
        if (version >= 7) {
            val topRightVersionBits = readBitsLsbFirst(qr, List(18) { (qr.modulesPerSide - 11 + it % 3) to (it / 3) })
            val bottomLeftVersionBits = readBitsLsbFirst(qr, List(18) { (it / 3) to (qr.modulesPerSide - 11 + it % 3) })
            assertEquals(topRightVersionBits, bottomLeftVersionBits)
            assertEquals(version, topRightVersionBits ushr 12)
            assertEquals(0, polynomialRemainder(topRightVersionBits, 0x1F25))
        }
    }

    private fun readMaskFromFormatBits(qr: QrCode): Int {
        val formatBits = readBitsLsbFirst(
            qr, listOf(
                8 to 0, 8 to 1, 8 to 2, 8 to 3, 8 to 4, 8 to 5, 8 to 7, 8 to 8,
                7 to 8, 5 to 8, 4 to 8, 3 to 8, 2 to 8, 1 to 8, 0 to 8,
            )
        )
        val formatBitsCopy = readBitsLsbFirst(qr, List(15) {
            if (it < 8) (qr.modulesPerSide - 1 - it) to 8 else 8 to (qr.modulesPerSide - 15 + it)
        })
        assertEquals(formatBits, formatBitsCopy)
        val unmaskedBits = formatBits xor 0x5412
        assertEquals(0, polynomialRemainder(unmaskedBits, 0x537))
        assertEquals("ECC M", 0, unmaskedBits ushr 13)
        return (unmaskedBits ushr 10) and 7
    }

    private fun readBitsLsbFirst(qr: QrCode, positions: List<Pair<Int, Int>>): Int =
        positions.foldIndexed(0) { bitIndex, value, (x, y) -> value or (if (qr[x, y]) 1 shl bitIndex else 0) }

    private fun polynomialRemainder(value: Int, divisor: Int): Int {
        var remainder = value
        val degree = 31 - Integer.numberOfLeadingZeros(divisor)
        while (remainder >= 1 shl degree) {
            val shift = 31 - Integer.numberOfLeadingZeros(remainder) - degree
            remainder = remainder xor (divisor shl shift)
        }
        return remainder
    }

    // Limited to versions 1–6, before the extra alignment and version-information regions.
    private fun readInterleavedCodewords(qr: QrCode): ByteArray {
        assertTrue(qr.modulesPerSide in 21..41)
        val mask = readMaskFromFormatBits(qr)
        val bits = mutableListOf<Boolean>()
        var upward = true
        for (columnPair in qr.modulesPerSide - 1 downTo 1 step 2) {
            val rightColumn = if (columnPair <= 6) columnPair - 1 else columnPair
            for (rowOffset in 0 until qr.modulesPerSide) {
                val y = if (upward) qr.modulesPerSide - rowOffset - 1 else rowOffset
                for (x in rightColumn downTo rightColumn - 1) {
                    val inAlignmentPattern = qr.modulesPerSide > 21 &&
                            x in qr.modulesPerSide - 9..qr.modulesPerSide - 5 && y in qr.modulesPerSide - 9..qr.modulesPerSide - 5
                    val reserved = inAlignmentPattern || x == 6 || y == 6 || (x <= 8 && y <= 8) ||
                            (x >= qr.modulesPerSide - 8 && y <= 8) || (x <= 8 && y >= qr.modulesPerSide - 8)
                    if (reserved) continue
                    val inverted = when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> (x / 3 + y / 2) % 2 == 0
                        5 -> x * y % 2 + x * y % 3 == 0
                        6 -> (x * y % 2 + x * y % 3) % 2 == 0
                        else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    }
                    bits += qr[x, y] xor inverted
                }
            }
            upward = !upward
        }
        return ByteArray(bits.size / 8) { codewordIndex ->
            var codeword = 0
            for (bitIndex in 0..7) codeword = (codeword shl 1) or if (bits[codewordIndex * 8 + bitIndex]) 1 else 0
            codeword.toByte()
        }
    }

    private fun readSingleBlockPayload(qr: QrCode): Pair<Int?, ByteArray> {
        assertTrue(qr.modulesPerSide in 21..29)
        val version = (qr.modulesPerSide - 17) / 4
        val dataBitCount = (byteModeCapacities[version - 1] + 2) * 8 // Published capacities exclude the 12-bit header and 4-bit terminator.
        val codewords = readInterleavedCodewords(qr)
        var bitOffset = 0
        fun readBits(bitCount: Int): Int {
            assertTrue("Read beyond data into parity", bitOffset + bitCount <= dataBitCount)
            var value = 0
            repeat(bitCount) {
                value = (value shl 1) or ((codewords[bitOffset / 8].toInt() ushr (7 - bitOffset % 8)) and 1)
                bitOffset++
            }
            return value
        }

        var mode = readBits(4)
        val eciAssignment = if (mode == 7) readBits(8).also { mode = readBits(4) } else null
        assertEquals(4, mode)
        val payloadBytes = ByteArray(readBits(8)) { readBits(8).toByte() }
        // ECI leaves the payload byte-aligned, so a terminator, if present, is followed by four zero bits.
        if (bitOffset < dataBitCount) assertEquals(0, readBits(if (eciAssignment == null) 4 else 8))
        repeat((dataBitCount - bitOffset) / 8) { assertEquals(if (it % 2 == 0) 0xEC else 0x11, readBits(8)) }
        return eciAssignment to payloadBytes
    }

    private fun hasZeroSyndromes(codewords: ByteArray, eccPerBlock: Int): Boolean {
        var root = 1
        repeat(eccPerBlock) {
            var syndrome = 0
            for (codeword in codewords) syndrome = multiplyGf256(syndrome, root) xor (codeword.toInt() and 0xFF)
            if (syndrome != 0) return false
            root = multiplyGf256(root, 2)
        }
        return true
    }

    private fun multiplyGf256(left: Int, right: Int): Int {
        var multiplicand = left
        var multiplier = right
        var product = 0
        repeat(8) {
            if (multiplier and 1 != 0) product = product xor multiplicand
            multiplier = multiplier ushr 1
            multiplicand = multiplicand shl 1
            if (multiplicand and 0x100 != 0) multiplicand = multiplicand xor 0x11D
        }
        return product
    }

    private companion object {
        private const val BLACK = -0x1000000
        private const val WHITE = -0x1

        // DENSO WAVE's published ECC-M binary capacities, versions 1–40.
        // https://www.qrcode.com/en/about/version.html
        private val byteModeCapacities = intArrayOf(
            14, 26, 42, 62, 84, 106, 122, 152, 180, 213, 251, 287, 331, 362, 412, 450, 504, 560, 624, 666,
            711, 779, 857, 911, 997, 1059, 1125, 1190, 1264, 1370, 1452, 1538, 1628, 1722, 1809,
            1911, 1989, 2099, 2213, 2331,
        )
    }
}
