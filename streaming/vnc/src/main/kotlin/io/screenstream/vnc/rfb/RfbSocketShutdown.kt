package io.screenstream.vnc.rfb

import java.io.Closeable
import java.io.IOException
import java.net.Socket

internal fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // The resource is being retired.
    }
}

internal fun Socket.abortTcpConnection() {
    // Shut down the underlying TCP connection to wake blocking reads and writes, including layered TLS.
    try {
        shutdownInput()
    } catch (_: IOException) {
        // The socket may already have been shut down.
    }
    try {
        shutdownOutput()
    } catch (_: IOException) {
        // The socket may already have been shut down.
    }
    closeQuietly()
}
