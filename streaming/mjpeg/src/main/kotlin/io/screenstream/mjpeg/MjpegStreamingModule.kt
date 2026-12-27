package io.screenstream.mjpeg

import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleService
import org.koin.core.annotation.Singleton

/** Describes MJPEG and identifies the Service that Core starts when opening this mode. */
@Suppress("unused")
@Singleton(binds = [StreamingModule::class])
internal class MjpegStreamingModule : StreamingModule {
    override val id: StreamingModule.Id = StreamingModule.Id("MJPEG")
    override val priority: Int = 40
    override val description: StreamingModule.Description = StreamingModule.Description(
        iconRes = R.drawable.mjpeg_method_24px,
        titleRes = R.string.mjpeg_method_title,
        summaryRes = R.string.mjpeg_method_summary,
        introRes = R.string.mjpeg_method_intro,
        conditionsRes = R.string.mjpeg_method_conditions,
        benefitsRes = R.array.mjpeg_method_benefits,
        thingsToKnowRes = R.array.mjpeg_method_things_to_know,
        unresponsiveMessageRes = R.string.mjpeg_mode_unresponsive,
        unavailableMessageRes = R.string.mjpeg_mode_unavailable,
    )
    override val serviceClass: Class<out StreamingModuleService> = MjpegStreamingModuleService::class.java
    override val foregroundSlot: StreamingModuleNotifications.ForegroundSlot = StreamingModuleNotifications.ForegroundSlot(400)
}
