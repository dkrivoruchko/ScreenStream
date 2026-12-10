package io.screenstream.vnc

import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleService
import org.koin.android.ext.android.get

public class VncStreamingModuleService : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller =
        VncStreamingModuleController(managerHandle, this, captureAccess = get(), settings = get())
}
