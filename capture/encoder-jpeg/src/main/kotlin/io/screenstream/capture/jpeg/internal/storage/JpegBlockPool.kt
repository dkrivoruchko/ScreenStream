package io.screenstream.capture.jpeg.internal.storage

/**
 * A callback can still hold an older JPEG after the cache changes. The worker excludes both
 * the cached and borrowed blocks. A third set lets it write without overwriting either JPEG.
 */
internal class JpegBlockPool {
    private val blockSets = arrayOfNulls<JpegBlocks>(3)

    internal fun acquireForWrite(cached: JpegBlocks?, borrowed: JpegBlocks?): JpegBlocks? {
        // Reusing the largest available set reduces the need to allocate more blocks.
        var selected: JpegBlocks? = null
        for (index in blockSets.indices) {
            val candidate = blockSets[index]
            if (candidate == null) {
                if (selected != null) break
                selected = try {
                    JpegBlocks()
                } catch (_: OutOfMemoryError) {
                    return null
                }
                blockSets[index] = selected
                break
            }
            if (candidate === cached || candidate === borrowed) continue
            if (selected == null || candidate.blockCount > selected.blockCount) selected = candidate
        }
        return checkNotNull(selected).also { it.open() }
    }

    /** A callback can outlive the worker. Drop the pool's references without resetting its blocks. */
    internal fun release() {
        blockSets.fill(null)
    }
}
