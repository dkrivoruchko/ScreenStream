package io.screenstream.capture

/**
 * A best-effort diagnostic event for one screen capture session.
 *
 * Events are published without suspension through the replay-free, bounded, lossy
 * [ScreenCaptureSession.diagnosticEvents] flow. A collector can run inline with emission. Use the events for
 * troubleshooting only. Instances retain identity equality.
 *
 * @property sequence a positive, nonrepeating, nonwrapping session-local identifier. Collectors may observe gaps,
 *     and the value does not guarantee delivery or observed ordering.
 * @property timestampEpochMillis Unix-epoch wall-clock time in milliseconds for approximate correlation only; it is
 *     not a monotonic lifecycle or ordering signal.
 * @property source an extensible best-effort origin label, not a closed or stable taxonomy.
 * @property eventName an extensible best-effort event label, not a closed or stable taxonomy.
 * @property message a short, noncontractual diagnostic description that callers must not parse for semantics.
 * @property cause optional opaque best-effort diagnostic context with no stable content guarantee.
 */
public class ScreenCaptureDiagnosticEvent private constructor(
    public val sequence: Long,
    public val timestampEpochMillis: Long,
    public val source: String,
    public val eventName: String,
    public val message: String,
    public val cause: Throwable?,
) {
    init {
        require(sequence > 0L)
    }

    /** Returns a diagnostic summary. Its format is not part of the API contract. */
    public override fun toString(): String =
        "ScreenCaptureDiagnosticEvent(sequence=$sequence, timestampEpochMillis=$timestampEpochMillis, source=$source, " +
                "eventName=$eventName, message=$message, causeClass=${cause?.javaClass?.name})"

    internal companion object {
        @JvmSynthetic
        internal fun create(
            sequence: Long,
            timestampEpochMillis: Long,
            source: String,
            eventName: String,
            message: String,
            cause: Throwable? = null,
        ): ScreenCaptureDiagnosticEvent = ScreenCaptureDiagnosticEvent(
            sequence = sequence,
            timestampEpochMillis = timestampEpochMillis,
            source = source,
            eventName = eventName,
            message = message,
            cause = cause,
        )
    }
}
