package io.screenstream.capture.internal.capture

/** Carries the token of the exact projection registration or target availability instance for callback currentness checks. */
internal sealed interface CaptureCallbackIdentity {
    class Projection(internal val projectionToken: ProjectionOwner.Token) : CaptureCallbackIdentity

    class Target(internal val sourceToken: SourceAvailability.Token) : CaptureCallbackIdentity
}

internal interface CaptureCallbackBoundary {
    fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception)
}

/**
 * Reports an [Exception] from the callback with its original identity. An [Exception] thrown by the reporting
 * boundary is contained too. Any [Throwable] outside [Exception] escapes either call unchanged.
 */
internal inline fun runCaptureCallback(
    boundary: CaptureCallbackBoundary,
    identity: CaptureCallbackIdentity,
    block: () -> Unit,
) {
    try {
        block()
    } catch (failure: Exception) {
        try {
            boundary.onCallbackException(identity, failure)
        } catch (_: Exception) {
        }
    }
}
