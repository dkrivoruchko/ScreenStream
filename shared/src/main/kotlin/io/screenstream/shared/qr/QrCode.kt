package io.screenstream.shared.qr

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Encodes a stream URL supplied as well-formed UTF-16, preserving its exact text without URL normalization.
 * The ECC M bitmap is [sizePx] pixels per side, with square modules and a white margin at least four modules wide.
 *
 * @throws IllegalArgumentException if the URL exceeds QR capacity, the symbol and margins cannot fit
 * at one pixel per module, or the pixel count exceeds [Int.MAX_VALUE].
 */
public fun String.generateQRBitmap(sizePx: Int): Bitmap {
    val pixels = QrCode(this).renderPixels(sizePx)
    return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
}

/** Model 2, byte mode, versions 1–40. Non-ASCII text explicitly declares UTF-8 (ECI 26). */
internal class QrCode(text: String) {
    private val payloadBytes = text.toByteArray(Charsets.UTF_8)
    private val needsUtf8Eci = payloadBytes.any { it < 0 }
    private val version = (1..40).firstOrNull { candidate ->
        val headerBitCount = 4 + (if (candidate < 10) 8 else 16) + (if (needsUtf8Eci) 12 else 0)
        headerBitCount + payloadBytes.size.toLong() * 8 <= dataCodewordCount(candidate) * 8L
    } ?: throw IllegalArgumentException("Text exceeds QR byte capacity at ECC M")
    val modulesPerSide = version * 4 + 17
    private val modules = Array(modulesPerSide) { BooleanArray(modulesPerSide) }
    private val functionModules = Array(modulesPerSide) { BooleanArray(modulesPerSide) }

    init {
        drawFunctionPatterns()
        drawCodewords(addEccAndInterleave(makeDataCodewords()))
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            applyMask(mask)
            drawFormatBits(mask)
            val penalty = penaltyScore()
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
            }
            applyMask(mask)
        }
        applyMask(bestMask)
        drawFormatBits(bestMask)
    }

    operator fun get(x: Int, y: Int): Boolean = modules[y][x]

    fun renderPixels(sizePx: Int): IntArray {
        require(sizePx > 0) { "QR bitmap size must be positive" }
        val moduleSizePx = sizePx / (modulesPerSide + 8)
        require(moduleSizePx > 0) { "QR bitmap is too small for this payload" }
        val pixelCount = sizePx.toLong() * sizePx
        require(pixelCount <= Int.MAX_VALUE) { "QR bitmap is too large" }
        val insetPx = (sizePx - modulesPerSide * moduleSizePx) / 2
        val pixels = IntArray(pixelCount.toInt()) { Color.WHITE }
        for (y in 0 until modulesPerSide) {
            for (x in 0 until modulesPerSide) {
                if (modules[y][x]) {
                    for (dy in 0 until moduleSizePx) {
                        val pixelIndex = (insetPx + y * moduleSizePx + dy) * sizePx + insetPx + x * moduleSizePx
                        pixels.fill(Color.BLACK, pixelIndex, pixelIndex + moduleSizePx)
                    }
                }
            }
        }
        return pixels
    }

    private fun makeDataCodewords(): ByteArray {
        val codewords = ByteArray(dataCodewordCount(version))
        var bitIndex = 0
        fun appendBits(value: Int, bitCount: Int) {
            for (shift in bitCount - 1 downTo 0) {
                val byteIndex = bitIndex / 8
                codewords[byteIndex] = (codewords[byteIndex].toInt() or (((value ushr shift) and 1) shl (7 - bitIndex % 8))).toByte()
                bitIndex++
            }
        }
        if (needsUtf8Eci) {
            appendBits(0b0111, 4)
            appendBits(26, 8)
        }
        appendBits(0b0100, 4)
        appendBits(payloadBytes.size, if (version < 10) 8 else 16)
        for (byte in payloadBytes) appendBits(byte.toInt() and 0xFF, 8)
        appendBits(0, minOf(4, codewords.size * 8 - bitIndex))
        appendBits(0, (8 - bitIndex % 8) % 8)
        var padCodeword = 0xEC
        while (bitIndex < codewords.size * 8) {
            appendBits(padCodeword, 8)
            padCodeword = padCodeword xor 0xEC xor 0x11
        }
        return codewords
    }

    private fun addEccAndInterleave(dataCodewords: ByteArray): ByteArray {
        val blockCount = blockCounts[version]
        val eccPerBlock = eccCodewordsPerBlock[version]
        val totalCodewordCount = nonFunctionModuleCount(version) / 8
        val shortBlockCount = blockCount - totalCodewordCount % blockCount
        val shortBlockDataCount = totalCodewordCount / blockCount - eccPerBlock
        val divisor = reedSolomonDivisor(eccPerBlock)
        var dataOffset = 0
        val dataBlocks = Array(blockCount) { blockIndex ->
            val dataCount = shortBlockDataCount + if (blockIndex < shortBlockCount) 0 else 1
            dataCodewords.copyOfRange(dataOffset, dataOffset + dataCount).also { dataOffset += dataCount }
        }
        val eccBlocks = Array(blockCount) { reedSolomonRemainder(dataBlocks[it], divisor) }
        val interleaved = ByteArray(totalCodewordCount)
        var writeIndex = 0
        for (i in 0..shortBlockDataCount) {
            for (block in dataBlocks) {
                if (i < block.size) interleaved[writeIndex++] = block[i]
            }
        }
        for (i in 0 until eccPerBlock) {
            for (block in eccBlocks) interleaved[writeIndex++] = block[i]
        }
        return interleaved
    }

    private fun reedSolomonRemainder(dataBlock: ByteArray, divisor: ByteArray): ByteArray {
        val remainder = ByteArray(divisor.size)
        for (byte in dataBlock) {
            val factor = (byte.toInt() xor remainder[0].toInt()) and 0xFF
            remainder.copyInto(remainder, 0, 1)
            remainder[remainder.lastIndex] = 0
            for (i in remainder.indices) {
                remainder[i] = (remainder[i].toInt() xor multiplyGf256(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return remainder
    }

    private fun drawFunctionPatterns() {
        for (i in 0 until modulesPerSide) {
            setFunctionModule(6, i, i % 2 == 0)
            setFunctionModule(i, 6, i % 2 == 0)
        }
        drawFinderPattern(3, 3)
        drawFinderPattern(modulesPerSide - 4, 3)
        drawFinderPattern(3, modulesPerSide - 4)
        if (version > 1) {
            val alignmentGridSize = version / 7 + 2
            val spacing = if (version == 32) 26 else (version * 4 + alignmentGridSize * 2 + 1) / (alignmentGridSize * 2 - 2) * 2
            val alignmentCenters = IntArray(alignmentGridSize)
            alignmentCenters[0] = 6
            for (i in alignmentGridSize - 1 downTo 1) alignmentCenters[i] = modulesPerSide - 7 - (alignmentGridSize - 1 - i) * spacing
            for (col in alignmentCenters.indices) {
                for (row in alignmentCenters.indices) {
                    if ((col == 0 && row == 0) || (col == 0 && row == alignmentGridSize - 1) ||
                        (col == alignmentGridSize - 1 && row == 0)
                    ) continue
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            setFunctionModule(
                                alignmentCenters[col] + dx, alignmentCenters[row] + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1
                            )
                        }
                    }
                }
            }
        }
        drawFormatBits(0)
        if (version >= 7) {
            var remainder = version
            repeat(12) { remainder = (remainder shl 1) xor ((remainder ushr 11) * 0x1F25) }
            val versionBits = (version shl 12) or remainder
            for (i in 0 until 18) {
                val x = modulesPerSide - 11 + i % 3
                val y = i / 3
                setFunctionModule(x, y, bit(versionBits, i))
                setFunctionModule(y, x, bit(versionBits, i))
            }
        }
    }

    private fun drawFinderPattern(centerX: Int, centerY: Int) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = centerX + dx
                val y = centerY + dy
                if (x in 0 until modulesPerSide && y in 0 until modulesPerSide) {
                    val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    setFunctionModule(x, y, distance != 2 && distance != 4)
                }
            }
        }
    }

    private fun drawFormatBits(mask: Int) {
        // ECC M has format bits 00, leaving the three mask bits as the format payload.
        var remainder = mask
        repeat(10) { remainder = (remainder shl 1) xor ((remainder ushr 9) * 0x537) }
        val formatBits = ((mask shl 10) or remainder) xor 0x5412
        for (i in 0..5) setFunctionModule(8, i, bit(formatBits, i))
        setFunctionModule(8, 7, bit(formatBits, 6))
        setFunctionModule(8, 8, bit(formatBits, 7))
        setFunctionModule(7, 8, bit(formatBits, 8))
        for (i in 9..14) setFunctionModule(14 - i, 8, bit(formatBits, i))
        for (i in 0..7) setFunctionModule(modulesPerSide - 1 - i, 8, bit(formatBits, i))
        for (i in 8..14) setFunctionModule(8, modulesPerSide - 15 + i, bit(formatBits, i))
        setFunctionModule(8, modulesPerSide - 8, true)
    }

    private fun setFunctionModule(x: Int, y: Int, dark: Boolean) {
        modules[y][x] = dark
        functionModules[y][x] = true
    }

    private fun drawCodewords(codewords: ByteArray) {
        var bitIndex = 0
        var rightColumn = modulesPerSide - 1
        while (rightColumn >= 1) {
            if (rightColumn == 6) rightColumn = 5
            for (rowOffset in 0 until modulesPerSide) {
                val y = if ((rightColumn + 1) and 2 == 0) modulesPerSide - 1 - rowOffset else rowOffset
                for (columnOffset in 0..1) {
                    val x = rightColumn - columnOffset
                    if (!functionModules[y][x] && bitIndex < codewords.size * 8) {
                        modules[y][x] = bit(codewords[bitIndex / 8].toInt(), 7 - bitIndex % 8)
                        bitIndex++
                    }
                }
            }
            rightColumn -= 2
        }
        check(bitIndex == codewords.size * 8)
    }

    private fun applyMask(mask: Int) {
        for (y in 0 until modulesPerSide) {
            for (x in 0 until modulesPerSide) {
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    7 -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    else -> error("Invalid QR mask")
                }
                if (invert && !functionModules[y][x]) modules[y][x] = !modules[y][x]
            }
        }
    }

    private fun penaltyScore(): Int {
        var penalty = 0
        // Runs and finder-like 1:1:3:1:1 patterns, including the surrounding white margin.
        for (scanColumns in listOf(false, true)) {
            for (line in 0 until modulesPerSide) {
                var runIsDark = false
                var runLength = 0
                val runs = IntArray(7)
                for (i in 0 until modulesPerSide) {
                    val dark = if (scanColumns) modules[i][line] else modules[line][i]
                    if (dark == runIsDark) {
                        runLength++
                        if (runLength == 5) penalty += 3 else if (runLength > 5) penalty++
                    } else {
                        recordRun(runLength, runs)
                        if (!runIsDark) penalty += countFinderLikePatterns(runs) * 40
                        runIsDark = dark
                        runLength = 1
                    }
                }
                if (runIsDark) {
                    recordRun(runLength, runs)
                    runLength = 0
                }
                recordRun(runLength + modulesPerSide, runs)
                penalty += countFinderLikePatterns(runs) * 40
            }
        }
        var darkCount = 0
        for (y in 0 until modulesPerSide) {
            for (x in 0 until modulesPerSide) {
                val dark = modules[y][x]
                if (dark) darkCount++
                if (x < modulesPerSide - 1 && y < modulesPerSide - 1 && dark == modules[y][x + 1] &&
                    dark == modules[y + 1][x] && dark == modules[y + 1][x + 1]
                ) penalty += 3
            }
        }
        val totalModuleCount = modulesPerSide * modulesPerSide
        penalty += ((kotlin.math.abs(darkCount * 20 - totalModuleCount * 10) + totalModuleCount - 1) / totalModuleCount - 1) * 10
        return penalty
    }

    private fun recordRun(runLength: Int, runs: IntArray) {
        val paddedLength = runLength + if (runs[0] == 0) modulesPerSide else 0
        runs.copyInto(runs, 1, 0, runs.size - 1)
        runs[0] = paddedLength
    }

    private fun countFinderLikePatterns(runs: IntArray): Int {
        val unit = runs[1]
        if (unit == 0 || runs[2] != unit || runs[3] != unit * 3 || runs[4] != unit || runs[5] != unit) return 0
        return (if (runs[0] >= unit * 4 && runs[6] >= unit) 1 else 0) +
                (if (runs[6] >= unit * 4 && runs[0] >= unit) 1 else 0)
    }

    private fun bit(value: Int, index: Int): Boolean = (value ushr index) and 1 != 0

    private fun nonFunctionModuleCount(version: Int): Int {
        var moduleCount = (16 * version + 128) * version + 64
        if (version >= 2) {
            val alignmentGridSize = version / 7 + 2
            moduleCount -= (25 * alignmentGridSize - 10) * alignmentGridSize - 55
            if (version >= 7) moduleCount -= 36
        }
        return moduleCount
    }

    private fun dataCodewordCount(version: Int): Int =
        nonFunctionModuleCount(version) / 8 - eccCodewordsPerBlock[version] * blockCounts[version]

    private fun reedSolomonDivisor(degree: Int): ByteArray {
        val divisor = ByteArray(degree)
        divisor[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (i in divisor.indices) {
                divisor[i] = multiplyGf256(divisor[i].toInt() and 0xFF, root).toByte()
                if (i + 1 < divisor.size) divisor[i] = (divisor[i].toInt() xor divisor[i + 1].toInt()).toByte()
            }
            root = multiplyGf256(root, 2)
        }
        return divisor
    }

    /** Multiplication in GF(256), modulo x^8 + x^4 + x^3 + x^2 + 1. */
    private fun multiplyGf256(x: Int, y: Int): Int {
        var product = 0
        for (i in 7 downTo 0) {
            product = (product shl 1) xor ((product ushr 7) * 0x11D)
            product = product xor (((y ushr i) and 1) * x)
        }
        return product
    }

    private companion object {
        // ECC M only, indexed by version. Index zero is unused.
        private val eccCodewordsPerBlock = intArrayOf(
            -1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        )
        private val blockCounts = intArrayOf(
            -1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49,
        )
    }
}
