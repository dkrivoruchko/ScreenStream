package io.screenstream.mjpeg.screenoff

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.screenstream.mjpeg.reportMjpegFailure
import io.screenstream.shared.logging.Logger
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

/** Owns a conditional Android screen-off subscription and its synchronous cleanup. */
internal class AndroidScreenOffObserver(private val context: Context) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    private val gate = Any()

    @Volatile
    private var admissionClosed = false
    private var registration: Registration? = null
    private var cleanupFailure: Exception? = null

    enum class RegistrationResult { Registered, ScreenOff, Rejected }

    /** Reject new registrations without waiting for an in-flight Android call under [gate]. */
    fun closeAdmission() {
        admissionClosed = true
    }

    /**
     * ScreenOff means the device was non-interactive before or immediately after registration.
     * Rejected means admission is closed. Rethrows a cleanup failure retained from an earlier registration.
     * The callback runs on the main thread.
     */
    @SuppressLint("UnspecifiedRegisterReceiverFlag") // ACTION_SCREEN_OFF is exclusively a protected system broadcast.
    fun register(registrationId: Uuid, onScreenOff: () -> Unit): RegistrationResult = synchronized(gate) {
        cleanupFailure?.let { throw it }
        if (admissionClosed) return@synchronized RegistrationResult.Rejected
        check(registration == null) { "Screen-off receiver is already registered" }
        val powerManager = checkNotNull(context.getSystemService(PowerManager::class.java))
        if (!powerManager.isInteractive) return@synchronized RegistrationResult.ScreenOff

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) onScreenOff()
            }
        }
        if (admissionClosed) return@synchronized RegistrationResult.Rejected
        val current = Registration(registrationId, receiver)
        registration = current
        try {
            context.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            current.registerReturnedNormally = true
            if (powerManager.isInteractive) {
                RegistrationResult.Registered
            } else {
                unregisterLocked(registrationId)
                RegistrationResult.ScreenOff
            }
        } catch (failure: Exception) {
            try {
                unregisterLocked(registrationId)
            } catch (rollbackFailure: Exception) {
                if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
    }

    /** Ignores an ID that is not registered. A cleanup failure is retained, closes admission permanently and is rethrown. */
    fun unregister(registrationId: Uuid) {
        synchronized(gate) { unregisterLocked(registrationId) }
    }

    /** Permanently closes admission and unregisters synchronously. Returns false if any cleanup failed. */
    fun close(): Boolean = try {
        synchronized(gate) {
            admissionClosed = true
            registration?.let { unregisterLocked(it.id) }
            cleanupFailure == null
        }
    } catch (failure: Exception) {
        log.reportMjpegFailure("Cleanup.screenOff", "Screen-off receiver cleanup failed", failure)
        false
    }

    private fun unregisterLocked(registrationId: Uuid) {
        val current = registration?.takeIf { it.id == registrationId } ?: return
        registration = null
        try {
            context.unregisterReceiver(current.receiver)
        } catch (failure: Exception) {
            // Registration can throw before Android installs even its local receiver dispatcher.
            if (!current.registerReturnedNormally && failure is IllegalArgumentException) return
            cleanupFailure = cleanupFailure ?: failure
            admissionClosed = true
            throw failure
        }
    }

    private class Registration(val id: Uuid, val receiver: BroadcastReceiver, var registerReturnedNormally: Boolean = false)
}
