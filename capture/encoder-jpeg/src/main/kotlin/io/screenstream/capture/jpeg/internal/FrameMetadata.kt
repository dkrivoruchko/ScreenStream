package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.sink.CaptureRevision

/**
 * The original revision and read time stay with the bitmap and JPEG after the session reuses
 * the input buffer. The token detects a break in image continuity since the loan began, even
 * if the dimensions still match.
 */
internal class FrameMetadata(
    val revision: CaptureRevision,
    val readGrantTimeNs: Long,
    val continuityToken: Any,
)
