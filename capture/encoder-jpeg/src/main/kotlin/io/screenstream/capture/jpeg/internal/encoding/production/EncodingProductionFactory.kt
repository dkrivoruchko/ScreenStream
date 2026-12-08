package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.internal.encoding.EncoderRuntime
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import io.screenstream.capture.jpeg.internal.encoding.NativeHealthCell
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegFacade
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction

/**
 * Constructs the tentative transaction and the attempt that binds it to the exact runtime and ready input.
 * The JPEG encoder owner calls these separately before worker submission. It handles a transaction allocation
 * [OutOfMemoryError] and an attempt construction [Exception] at their respective boundaries.
 */
internal interface EncodingProductionFactory {
    fun createNativeTransaction(): NativeEncodedTransaction

    fun createFrameworkTransaction(): FrameworkEncodedTransaction

    fun createNativeProduction(
        runtime: EncoderRuntime,
        expectedInput: JpegEncodingInput,
        transaction: NativeEncodedTransaction,
        jpegQuality: Int,
        healthCell: NativeHealthCell,
        nativeJpeg: NativeJpegFacade,
    ): NativeJpegProduction?

    fun createFrameworkProduction(
        runtime: EncoderRuntime,
        expectedInput: JpegEncodingInput,
        transaction: FrameworkEncodedTransaction,
        jpegQuality: Int,
    ): FrameworkJpegProduction?
}

internal object DefaultEncodingProductionFactory : EncodingProductionFactory {
    override fun createNativeTransaction(): NativeEncodedTransaction = NativeEncodedTransaction()

    override fun createFrameworkTransaction(): FrameworkEncodedTransaction = FrameworkEncodedTransaction()

    override fun createNativeProduction(
        runtime: EncoderRuntime,
        expectedInput: JpegEncodingInput,
        transaction: NativeEncodedTransaction,
        jpegQuality: Int,
        healthCell: NativeHealthCell,
        nativeJpeg: NativeJpegFacade,
    ): NativeJpegProduction? = runtime.newNativeProduction(
        expectedInput = expectedInput,
        transaction = transaction,
        jpegQuality = jpegQuality,
        healthCell = healthCell,
        nativeJpeg = nativeJpeg,
    )

    override fun createFrameworkProduction(
        runtime: EncoderRuntime,
        expectedInput: JpegEncodingInput,
        transaction: FrameworkEncodedTransaction,
        jpegQuality: Int,
    ): FrameworkJpegProduction? = runtime.newFrameworkProduction(
        expectedInput = expectedInput,
        transaction = transaction,
        jpegQuality = jpegQuality,
    )
}
