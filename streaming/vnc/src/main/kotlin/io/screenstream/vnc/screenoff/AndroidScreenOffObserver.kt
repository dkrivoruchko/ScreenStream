package io.screenstream.vnc.screenoff

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

/** Called under the controller's admission gate. The callback posts back to the controller. */
internal class AndroidScreenOffObserver(private val context: Context) {
    private var receiver: BroadcastReceiver? = null
    private var cleanupFailure: Exception? = null

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // ACTION_SCREEN_OFF is a protected system broadcast.
    fun register(onScreenOff: () -> Unit): Boolean {
        cleanupFailure?.let { throw it }
        check(receiver == null)
        val powerManager = checkNotNull(context.getSystemService(PowerManager::class.java))
        if (!powerManager.isInteractive) return false

        val current = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) onScreenOff()
            }
        }
        receiver = current
        var registered = false
        try {
            context.registerReceiver(current, IntentFilter(Intent.ACTION_SCREEN_OFF))
            registered = true
            if (powerManager.isInteractive) return true
            unregister()
            return false
        } catch (failure: Exception) {
            try {
                unregister(allowMissing = !registered)
            } catch (cleanup: Exception) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    fun unregister(allowMissing: Boolean = false) {
        val current = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(current)
        } catch (failure: Exception) {
            // Registration can throw before Android installs even its local receiver dispatcher.
            if (allowMissing && failure is IllegalArgumentException) return
            cleanupFailure = failure
            throw failure
        }
    }

    val cleanupSucceeded: Boolean get() = cleanupFailure == null
}
