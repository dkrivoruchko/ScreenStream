package io.screenstream.capture.internal.session.production

import io.screenstream.capture.encoder.CaptureRevision

/**
 * Exact owner and applied capture revision for one fresh production. A late read or input handback keeps the
 * revision and currentness evidence under which its input was reserved.
 */
internal class SessionProductionRecord(
    private val owner: SessionProduction,
    internal val configRevision: Long,
    internal val captureRevision: CaptureRevision,
) {
    init {
        require(configRevision > 0L)
    }

    internal fun belongsTo(expectedOwner: SessionProduction): Boolean = owner === expectedOwner
}
