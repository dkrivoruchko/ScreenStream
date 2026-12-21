package io.screenstream.vnc

import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.module.StreamingModuleService
import org.koin.core.annotation.Singleton

@Suppress("unused")
@Singleton(binds = [StreamingModule::class])
internal class VncStreamingModule : StreamingModule {
    override val id: StreamingModule.Id = StreamingModule.Id("VNC")
    override val priority: Int = 5
    override val description: StreamingModule.Description = StreamingModule.Description(
        iconRes = R.drawable.vnc_method_24px,
        titleRes = R.string.vnc_method_title,
        summaryRes = R.string.vnc_method_summary,
        introRes = R.string.vnc_method_intro,
        conditionsRes = R.string.vnc_method_conditions,
        benefitsRes = R.array.vnc_method_benefits,
        thingsToKnowRes = R.array.vnc_method_things_to_know,
        unresponsiveMessageRes = R.string.vnc_mode_unresponsive,
        unavailableMessageRes = R.string.vnc_mode_unavailable,
    )
    override val serviceClass: Class<out StreamingModuleService> = VncStreamingModuleService::class.java
    override val foregroundSlot: StreamingModuleNotifications.ForegroundSlot = StreamingModuleNotifications.ForegroundSlot(500)
}
