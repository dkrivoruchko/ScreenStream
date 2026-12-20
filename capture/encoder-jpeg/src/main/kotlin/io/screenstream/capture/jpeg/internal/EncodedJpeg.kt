package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.jpeg.internal.storage.JpegBlocks

/**
 * Delivery distinguishes publications by object identity even when they reuse pixels and blocks.
 * Only the cache and an active delivery claim protect [blocks] from reuse.
 */
internal class EncodedJpeg(
    val metadata: FrameMetadata,
    val qualityGeneration: JpegEncoderState.QualityGeneration,
    val blocks: JpegBlocks,
) {
    val quality: Int get() = qualityGeneration.value
    val outputInfo get() = metadata.revision.outputInfo
    val readGrantTimeNs: Long get() = metadata.readGrantTimeNs
    val byteCount: Int get() = blocks.byteCount

    // A claim permanently excludes this JPEG from the stale count, even if the callback throws.
    var wasClaimedForDelivery = false

    fun copyTo(destination: ByteArray, offset: Int): Int = blocks.copyTo(destination, offset)
}
