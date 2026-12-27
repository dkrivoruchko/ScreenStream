package io.screenstream.capture.vnc

import io.screenstream.capture.sink.RgbaSink

/** A single capture attempt. Attach once to a new Engine session. */
public interface CaptureRun : RgbaSink {
    /**
     * Returns a consistent snapshot from any thread. Runs created by [VncEncoder.newRun] freeze
     * their totals when input is cut off, including on input failure or [stop]. Work recorded later is excluded.
     * Implementations that do not track encoding return an empty snapshot by default.
     */
    public fun snapshotStats(): VncEncoderStats = VncEncoderStats.EMPTY

    /**
     * Revokes screen publication and returns a snapshot of unfinished committed updates
     * across all open viewers. Viewers stay connected. Later calls return an empty list.
     *
     * If an Engine session exists, call its `requestStop()` first to close admission.
     * Rejecting a current preparation while admission is open can cause capture to fail.
     * Call this method even if attachment failed or Engine cutoff already ran. Schedule
     * deadlines from the first result before awaiting shutdown.
     */
    public fun stop(): List<PendingWrite>
}

/**
 * One committed update still unfinished when a run stopped. It can be a screen, standby
 * or DesktopSize update and can predate the run. ZRLE compression may still be in progress.
 *
 * If a later run stops while this update still awaits delivery on an open viewer,
 * [CaptureRun.stop] returns the same handle. Keep the earliest deadline.
 */
public interface PendingWrite {
    /** The connection that still owes this update. */
    public val viewer: Viewer

    /**
     * Call at the delivery deadline. Returns true only if this call closed [viewer] with
     * [CloseReason.Expired] because this exact update was still unfinished. A finished update
     * and any later update on the same viewer are unaffected.
     *
     * If this returns true, abort the connection's I/O. The writer must still call
     * [PollResult.Prepared.finish] on any claim after all transport access ends.
     */
    public fun expire(): Boolean
}
