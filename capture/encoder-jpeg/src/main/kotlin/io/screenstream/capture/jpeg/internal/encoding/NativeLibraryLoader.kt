package io.screenstream.capture.jpeg.internal.encoding

/**
 * Each loader serializes attempts and caches its first [Status], including [Status.Failed].
 * An exact [UnsatisfiedLinkError] or any [SecurityException] yields [Status.Unavailable].
 * Other [Exception] instances yield [Status.Failed]. All other throwables, including
 * subclasses of [UnsatisfiedLinkError], propagate without caching a result.
 */
internal class NativeLibraryLoader(
    private val loadLibrary: () -> Unit,
) {
    internal enum class Status { Loaded, Unavailable, Failed }

    private var cachedStatus: Status? = null

    @Synchronized
    internal fun loadIfNeeded(): Status {
        cachedStatus?.let { return it }
        val status = try {
            loadLibrary()
            Status.Loaded
        } catch (failure: UnsatisfiedLinkError) {
            if (failure.javaClass != UnsatisfiedLinkError::class.java) throw failure
            Status.Unavailable
        } catch (_: SecurityException) {
            Status.Unavailable
        } catch (_: Exception) {
            Status.Failed
        }
        return cacheStatus(status)
    }

    private fun cacheStatus(status: Status): Status {
        check(cachedStatus == null)
        cachedStatus = status
        return status
    }
}
