package io.screenstream.capture.vnc.output

import android.os.Build
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34, 35])
internal class OutputSdkTest {
    @Test
    fun platformBoundarySelectsHeapOrDirectDeflation() {
        CompressedOutputChecks.checkCompressedOutput(remaining = 7, direct = Build.VERSION.SDK_INT >= 35)
    }
}
