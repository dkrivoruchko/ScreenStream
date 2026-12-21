package io.screenstream.core.module

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.os.Build
import android.os.Looper
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppOpsManager
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowService

/**
 * Records foreground and stop calls. Tests supply failures and reported types.
 * This does not model Android enforcement.
 */
@Implements(Service::class)
internal class ServicePlatformShadow : ShadowService() {
    data class Promotion(val id: Int, val notification: Notification, val types: Int?)

    val promotionAttempts = mutableListOf<Promotion>()
    val events = mutableListOf<String>()
    var reportedType: Int? = null
    var typeQueryFailure: RuntimeException? = null
    var stopOnMain: Boolean? = null
    var stopFailure: RuntimeException? = null
    var ignoreTypedForegroundPromotion = false

    @Implementation
    override fun startForeground(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT < 29) promotionAttempts.add(Promotion(id, notification, null))
        super.startForeground(id, notification)
    }

    @Implementation(minSdk = 29)
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        promotionAttempts.add(Promotion(id, notification, foregroundServiceType))
        if (!ignoreTypedForegroundPromotion) super.startForeground(id, notification, foregroundServiceType)
    }

    @Implementation(minSdk = 29)
    override fun getForegroundServiceType(): Int {
        typeQueryFailure?.let { throw it }
        return reportedType ?: super.getForegroundServiceType()
    }

    @Implementation
    override fun stopSelf() {
        stopOnMain = Looper.myLooper() == Looper.getMainLooper()
        events.add("stop")
        stopFailure?.let { throw it }
        super.stopSelf()
    }
}

@Implements(NotificationManager::class)
internal class ServiceNotificationShadow : ShadowNotificationManager() {
    data class Post(val id: Int, val title: String?)

    val attempts = mutableListOf<Post>()
    val successful = mutableListOf<Post>()
    var postOnMain: Boolean? = null
    var postFailure: RuntimeException? = null

    @Implementation
    override fun notify(id: Int, notification: Notification) {
        val post = Post(id, notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        postOnMain = Looper.myLooper() == Looper.getMainLooper()
        attempts.add(post)
        postFailure?.let { throw it }
        super.notify(id, notification)
        successful.add(post)
    }
}

@Implements(AppOpsManager::class)
internal class ServiceAppOpsShadow : ShadowAppOpsManager() {
    data class Watch(val op: String, val packageName: String?, val listener: AppOpsManager.OnOpChangedListener)

    val watches = mutableListOf<Watch>()
    val removals = mutableListOf<AppOpsManager.OnOpChangedListener>()
    var unwatchFailure: RuntimeException? = null

    @Implementation
    fun startWatchingMode(op: String, packageName: String?, callback: AppOpsManager.OnOpChangedListener) {
        watches.add(Watch(op, packageName, callback))
        watchFailure?.let { throw it }
    }

    @Implementation
    override fun stopWatchingMode(callback: AppOpsManager.OnOpChangedListener) {
        removals.add(callback)
        unwatchFailure?.let { throw it }
        super.stopWatchingMode(callback)
    }

    fun emit(changedPackage: String?) {
        val watch = watches.single()
        watch.listener.onOpChanged(watch.op, changedPackage)
    }

    companion object {
        var watchFailure: Throwable? = null
    }
}
