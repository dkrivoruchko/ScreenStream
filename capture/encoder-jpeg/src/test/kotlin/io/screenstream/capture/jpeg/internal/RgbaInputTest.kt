package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertFailsWith

internal class RgbaInputTest {
    @Test
    fun rgbaInputRequiresAnExactWritableDirectRange() {
        val layout = Rgba8888Layout.create(3, 2)
        val size = layout.byteCount
        val valid = ByteBuffer.allocateDirect(size)
        checkRgbaBuffer(valid, layout)
        val invalid = listOf(
            valid.duplicate().apply { position(1) },
            valid.duplicate().apply { limit(size - 1) },
            ByteBuffer.allocateDirect(size + 1).apply { limit(size) },
            valid.asReadOnlyBuffer(),
            ByteBuffer.allocate(size),
        )
        for (buffer in invalid) {
            assertFailsWith<IllegalStateException>(buffer.toString()) { checkRgbaBuffer(buffer, layout) }
        }
    }
}
