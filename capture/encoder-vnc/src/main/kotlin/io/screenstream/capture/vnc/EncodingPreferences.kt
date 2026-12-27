package io.screenstream.capture.vnc

import io.screenstream.capture.vnc.internal.UpdateEncoder

/**
 * Collects one SetEncodings list for [Viewer.setEncodings]. The message reader owns this object
 * and can reuse it across lists and partial reads. It is not safe for concurrent use.
 *
 * Call [reset] before each list and [add] for every ID in wire order. The first Raw (0) or
 * ZRLE (16) wins, with Raw as the fallback. DesktopSize (-223) anywhere in the list enables
 * resize updates independently of that choice. IDs 1011 and 1002 together identify the
 * Apple Screen Sharing profile for ZRLE pixel packing.
 */
public class EncodingPreferences {
    private var firstPixelEncoding: PixelEncoding? = null
    private var has1011 = false
    private var has1002 = false

    internal val profile: EncodingProfile
        get() = when {
            firstPixelEncoding != PixelEncoding.ZRLE -> EncodingProfile.Raw
            has1011 && has1002 -> EncodingProfile.AppleZRLE
            else -> EncodingProfile.ZRLE
        }

    internal var supportsDesktopSize = false
        private set

    /** Returns to the state of an empty list, which selects Raw without DesktopSize. */
    public fun reset() {
        firstPixelEncoding = null
        has1011 = false
        has1002 = false
        supportsDesktopSize = false
    }

    /** Records the next ID of the current list. */
    public fun add(id: Int) {
        when (id) {
            UpdateEncoder.RAW, UpdateEncoder.ZRLE -> if (firstPixelEncoding == null) {
                firstPixelEncoding = if (id == UpdateEncoder.ZRLE) PixelEncoding.ZRLE else PixelEncoding.Raw
            }

            UpdateEncoder.DESKTOP_SIZE -> supportsDesktopSize = true
            1011 -> has1011 = true
            1002 -> has1002 = true
        }
    }
}

internal enum class EncodingProfile { Raw, ZRLE, AppleZRLE }
