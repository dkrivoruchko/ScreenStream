package io.screenstream.vnc.rfb.protocol

import io.screenstream.capture.ImageSize
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import io.screenstream.vnc.rfb.abortTcpConnection
import io.screenstream.vnc.rfb.closeQuietly
import io.screenstream.vnc.rfb.security.RfbSecurityConfig
import io.screenstream.vnc.rfb.security.RfbSecurityMode
import io.screenstream.vnc.rfb.security.RfbTlsIdentity
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.net.ssl.SSLSocket

internal class RfbProtocolStream(private val socket: Socket) : AutoCloseable {
    private var negotiatedVersion: ProtocolVersion? = null
    private var tlsSocket: SSLSocket? = null
    private var input = DataInputStream(socket.getInputStream())
    private var output = DataOutputStream(socket.getOutputStream().buffered(WIRE_BUFFER_BYTES))
    private val discardBuffer = ByteArray(WIRE_BUFFER_BYTES)

    fun performHandshake(security: RfbSecurityConfig) {
        val version = negotiateVersion()
        negotiateSecurityType(version, security.mode)

        security.tlsIdentity?.let { tlsIdentity ->
            val subtype = if (security.mode == RfbSecurityMode.X509Vnc) VENCRYPT_X509_VNC else VENCRYPT_X509_NONE
            negotiateVeNCrypt(subtype, tlsIdentity)
        }
        if (security.mode.requiresPassword) {
            authenticateVncPassword(security, includeFailureReason = version == ProtocolVersion.Rfb38)
        }
        if (version == ProtocolVersion.Rfb38 || security.mode != RfbSecurityMode.None) {
            output.writeInt(0)
            output.flush()
        }

        // All viewers share this view-only desktop. Consume the ClientInit shared flag.
        input.readUnsignedByte()
        input = DataInputStream(input.buffered(WIRE_BUFFER_BYTES))
        negotiatedVersion = version
    }

    private fun negotiateVersion(): ProtocolVersion {
        val serverBanner = ProtocolVersion.Rfb38.banner
        output.write(serverBanner)
        output.flush()
        val clientBanner = readBytes(serverBanner.size)
        return ProtocolVersion.entries.firstOrNull { clientBanner.contentEquals(it.banner) }
            ?: throw IOException("Unsupported RFB protocol version")
    }

    private fun negotiateSecurityType(version: ProtocolVersion, mode: RfbSecurityMode) {
        if (mode.usesTls && version != ProtocolVersion.Rfb38) {
            val reason = "TLS requires RFB 3.8"
            if (version == ProtocolVersion.Rfb33) output.writeInt(0) else output.writeByte(0)
            writeFailureReason(reason)
            output.flush()
            throw IOException(reason)
        }

        val securityType = when (mode) {
            RfbSecurityMode.None -> SECURITY_NONE
            RfbSecurityMode.VncAuth -> SECURITY_VNC_AUTH
            RfbSecurityMode.X509None, RfbSecurityMode.X509Vnc -> SECURITY_VENCRYPT
        }
        if (version == ProtocolVersion.Rfb33) {
            output.writeInt(securityType)
            output.flush()
        } else {
            output.writeByte(1)
            output.writeByte(securityType)
            output.flush()
            if (input.readUnsignedByte() != securityType) throw IOException("Unexpected RFB security type")
        }
    }

    private fun negotiateVeNCrypt(subtype: Int, tlsIdentity: RfbTlsIdentity) {
        output.writeShort(VENCRYPT_VERSION)
        output.flush()
        if (input.readUnsignedShort() != VENCRYPT_VERSION) {
            output.writeByte(1)
            output.flush()
            throw IOException("Unsupported VeNCrypt version")
        }

        output.writeByte(0)
        output.writeByte(1)
        output.writeInt(subtype)
        output.flush()
        if (input.readInt() != subtype) {
            output.writeByte(0)
            output.flush()
            throw IOException("Unexpected VeNCrypt subtype")
        }
        output.writeByte(1)
        output.flush()

        // Read exactly the plaintext fields, leaving the TLS ClientHello bytes in the socket.
        val securedSocket = tlsIdentity.wrapClientSocket(socket)
        tlsSocket = securedSocket
        securedSocket.startHandshake()
        input = DataInputStream(securedSocket.inputStream)
        output = DataOutputStream(securedSocket.outputStream.buffered(WIRE_BUFFER_BYTES))
    }

    private fun authenticateVncPassword(security: RfbSecurityConfig, includeFailureReason: Boolean) {
        val challenge = ByteArray(VNC_CHALLENGE_LENGTH).also(CHALLENGE_RANDOM::nextBytes)
        output.write(challenge)
        output.flush()
        val response = readBytes(VNC_CHALLENGE_LENGTH)
        if (!security.verifyVncChallengeResponse(socket.inetAddress, challenge, response)) {
            output.writeInt(1)
            if (includeFailureReason) writeFailureReason("Authentication failed")
            output.flush()
            throw IOException("VNC authentication failed")
        }
    }

    private fun writeFailureReason(reason: String) {
        val bytes = reason.encodeToByteArray()
        output.writeInt(bytes.size)
        output.write(bytes)
    }

    fun sendServerInit(size: ImageSize, streamName: String) {
        val nameBytes = streamName.encodeToByteArray()
        output.writeShort(size.widthPx)
        output.writeShort(size.heightPx)
        with(DEFAULT_PIXEL_FORMAT) {
            output.writeByte(bitsPerPixel)
            output.writeByte(depth)
            output.writeByte(if (byteOrder == ByteOrder.BIG_ENDIAN) 1 else 0)
            output.writeByte(1)
            output.writeShort(redMax)
            output.writeShort(greenMax)
            output.writeShort(blueMax)
            output.writeByte(redShift)
            output.writeByte(greenShift)
            output.writeByte(blueShift)
            output.writeByte(0)
            output.writeShort(0)
        }
        output.writeInt(nameBytes.size)
        output.write(nameBytes)
        output.flush()
    }

    fun readClientMessage(): RfbClientMessage {
        while (true) {
            when (input.readUnsignedByte()) {
                CLIENT_SET_PIXEL_FORMAT -> return RfbClientMessage.SetPixelFormat(readPixelFormat())
                CLIENT_SET_ENCODINGS -> return readSetEncodings()
                CLIENT_FRAMEBUFFER_UPDATE_REQUEST -> return RfbClientMessage.FramebufferUpdateRequest(
                    incremental = input.readUnsignedByte() != 0,
                    x = input.readUnsignedShort(),
                    y = input.readUnsignedShort(),
                    width = input.readUnsignedShort(),
                    height = input.readUnsignedShort(),
                )

                CLIENT_KEY_EVENT -> discard(7)
                CLIENT_POINTER_EVENT -> discard(5)
                CLIENT_CUT_TEXT -> discardClientCutText()
                else -> throw IOException("Unsupported RFB client message")
            }
        }
    }

    private fun readPixelFormat(): RfbTrueColorPixelFormat {
        discard(3)
        val bitsPerPixel = input.readUnsignedByte()
        val depth = input.readUnsignedByte()
        val byteOrder = if (input.readUnsignedByte() == 0) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        if (input.readUnsignedByte() == 0) throw IOException("RFB requires TrueColor")
        val format = RfbTrueColorPixelFormat(
            bitsPerPixel = bitsPerPixel,
            byteOrder = byteOrder,
            redMax = input.readUnsignedShort(),
            greenMax = input.readUnsignedShort(),
            blueMax = input.readUnsignedShort(),
            redShift = input.readUnsignedByte(),
            greenShift = input.readUnsignedByte(),
            blueShift = input.readUnsignedByte(),
            depth = depth,
        )
        discard(3)
        return format
    }

    private fun readSetEncodings(): RfbClientMessage.SetEncodings {
        discard(1)
        val encodingCount = input.readUnsignedShort()
        if (encodingCount > MAX_ENCODINGS) throw IOException("Too many RFB encodings")
        var preferredPixelEncoding: RfbEncoding? = null
        var supportsDesktopSize = false
        var hasAppleEncoding1002 = false
        var hasAppleEncoding1011 = false
        repeat(encodingCount) {
            when (input.readInt()) {
                ENCODING_RAW -> if (preferredPixelEncoding == null) preferredPixelEncoding = RfbEncoding.Raw
                ENCODING_ZRLE -> if (preferredPixelEncoding == null) preferredPixelEncoding = RfbEncoding.Zrle
                PSEUDO_ENCODING_DESKTOP_SIZE -> supportsDesktopSize = true
                APPLE_ENCODING_1002 -> hasAppleEncoding1002 = true
                APPLE_ENCODING_1011 -> hasAppleEncoding1011 = true
            }
        }
        val usesAppleCompactPixels = negotiatedVersion == ProtocolVersion.Rfb33 && preferredPixelEncoding == RfbEncoding.Zrle &&
                hasAppleEncoding1002 && hasAppleEncoding1011
        return RfbClientMessage.SetEncodings(
            pixelEncoding = preferredPixelEncoding ?: RfbEncoding.Raw,
            supportsDesktopSize = supportsDesktopSize,
            usesAppleCompactPixels = usesAppleCompactPixels,
        )
    }

    private fun discardClientCutText() {
        discard(3)
        val clipboardLength = input.readInt()
        if (clipboardLength !in 0..MAX_CLIPBOARD_BYTES) throw IOException("Unsupported RFB clipboard length")
        discard(clipboardLength)
    }

    fun sendEmptyUpdate() {
        writeFramebufferUpdateHeader(0)
        output.flush()
    }

    fun sendDesktopSizeUpdate(size: ImageSize) {
        writeFramebufferUpdateHeader(1)
        writeRectangleHeader(RfbRectangle(0, 0, size.widthPx, size.heightPx), PSEUDO_ENCODING_DESKTOP_SIZE)
        output.flush()
    }

    fun sendPixelUpdate(rectangle: RfbRectangle, encoding: RfbEncoding, payload: ByteArray) {
        val encodingId = when (encoding) {
            RfbEncoding.Raw -> ENCODING_RAW
            RfbEncoding.Zrle -> ENCODING_ZRLE
        }
        writeFramebufferUpdateHeader(1)
        writeRectangleHeader(rectangle, encodingId)
        output.write(payload)
        output.flush()
    }

    private fun writeFramebufferUpdateHeader(rectangleCount: Int) {
        output.writeShort(0) // FramebufferUpdate followed by padding
        output.writeShort(rectangleCount)
    }

    private fun writeRectangleHeader(rectangle: RfbRectangle, encoding: Int) {
        output.writeShort(rectangle.x)
        output.writeShort(rectangle.y)
        output.writeShort(rectangle.width)
        output.writeShort(rectangle.height)
        output.writeInt(encoding)
    }

    private fun readBytes(count: Int): ByteArray = ByteArray(count).also(input::readFully)

    private fun discard(length: Int) {
        var remaining = length
        while (remaining > 0) {
            val chunk = minOf(remaining, discardBuffer.size)
            input.readFully(discardBuffer, 0, chunk)
            remaining -= chunk
        }
    }

    fun closeTls() {
        checkNotNull(tlsSocket).closeQuietly()
    }

    override fun close() {
        socket.abortTcpConnection()
        tlsSocket?.closeQuietly()
    }

    private enum class ProtocolVersion(banner: String) {
        Rfb33("RFB 003.003\n"),
        Rfb37("RFB 003.007\n"),
        Rfb38("RFB 003.008\n");

        val banner = banner.encodeToByteArray()
    }

    companion object {
        private val CHALLENGE_RANDOM = SecureRandom()
        private const val SECURITY_NONE = 1
        private const val SECURITY_VNC_AUTH = 2
        private const val SECURITY_VENCRYPT = 19
        private const val VENCRYPT_VERSION = 2
        private const val VENCRYPT_X509_NONE = 260
        private const val VENCRYPT_X509_VNC = 261
        private const val VNC_CHALLENGE_LENGTH = 16
        private const val CLIENT_SET_PIXEL_FORMAT = 0
        private const val CLIENT_SET_ENCODINGS = 2
        private const val CLIENT_FRAMEBUFFER_UPDATE_REQUEST = 3
        private const val CLIENT_KEY_EVENT = 4
        private const val CLIENT_POINTER_EVENT = 5
        private const val CLIENT_CUT_TEXT = 6
        private const val ENCODING_RAW = 0
        private const val ENCODING_ZRLE = 16
        private const val PSEUDO_ENCODING_DESKTOP_SIZE = -223
        private const val APPLE_ENCODING_1002 = 1002
        private const val APPLE_ENCODING_1011 = 1011
        private const val MAX_ENCODINGS = 256
        private const val MAX_CLIPBOARD_BYTES = 1024 * 1024
        private const val WIRE_BUFFER_BYTES = 1024

        val DEFAULT_PIXEL_FORMAT = RfbTrueColorPixelFormat(
            bitsPerPixel = 32,
            byteOrder = ByteOrder.LITTLE_ENDIAN,
            redMax = 255,
            greenMax = 255,
            blueMax = 255,
            redShift = 16,
            greenShift = 8,
            blueShift = 0,
            depth = 24,
        )
    }
}
