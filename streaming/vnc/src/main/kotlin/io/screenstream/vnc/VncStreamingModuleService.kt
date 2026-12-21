package io.screenstream.vnc

import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleService
import org.koin.android.ext.android.get
import org.koin.core.parameter.parametersOf

/**
 * Creates an inert VNC controller. [StreamingModuleService] manages the Android lifecycle
 * and foreground notification. The controller owns capture and the VNC server.
 */
public class VncStreamingModuleService : StreamingModuleService() {
    override fun createController(managerHandle: StreamingModule.Controller.ManagerHandle): StreamingModule.Controller =
        get<VncStreamingModuleController> { parametersOf(managerHandle, this) }
}
