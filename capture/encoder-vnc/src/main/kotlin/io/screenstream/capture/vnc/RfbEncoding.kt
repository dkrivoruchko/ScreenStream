package io.screenstream.capture.vnc

/** Pixel encodings supported by the rectangle encoder. */
public enum class RfbEncoding {
    /** RFB encoding 0. Writes full-width packed pixels. */
    Raw,

    /** RFB encoding 16. Writes a length-prefixed segment of the peer's zlib stream. */
    Zrle,
}
