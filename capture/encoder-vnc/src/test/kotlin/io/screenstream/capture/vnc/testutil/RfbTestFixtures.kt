package io.screenstream.capture.vnc.testutil

import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import java.nio.ByteOrder

internal fun rgb332(): RfbTrueColorPixelFormat = RfbTrueColorPixelFormat(
    bitsPerPixel = 8,
    byteOrder = ByteOrder.BIG_ENDIAN,
    redMax = 7,
    greenMax = 7,
    blueMax = 3,
    redShift = 5,
    greenShift = 2,
    blueShift = 0,
    depth = 8,
)

internal fun rgb565(order: ByteOrder): RfbTrueColorPixelFormat = RfbTrueColorPixelFormat(
    bitsPerPixel = 16,
    byteOrder = order,
    redMax = 31,
    greenMax = 63,
    blueMax = 31,
    redShift = 11,
    greenShift = 5,
    blueShift = 0,
    depth = 16,
)

internal fun rgb888(order: ByteOrder = ByteOrder.BIG_ENDIAN): RfbTrueColorPixelFormat = RfbTrueColorPixelFormat(
    bitsPerPixel = 32,
    byteOrder = order,
    redMax = 255,
    greenMax = 255,
    blueMax = 255,
    redShift = 16,
    greenShift = 8,
    blueShift = 0,
    depth = 24,
)

internal fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
