package io.screenstream.core.compose

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.R
import io.screenstream.core.capture.ScreenCaptureAccessImpl
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

/**
 * Hosts capture education and the Android consent launcher for `ScreenCaptureAccess`. Mount once at the
 * Activity root, outside module screens. Use the Activity's lifecycle and provide an Activity Result registry
 * that restores its in-flight results across recreation. While resumed, the host is eligible for fresh
 * consent; a submitted request keeps its single launch and result association across pause and recreation.
 *
 * The host saves education acceptance independently of consent or capture success. A later request skips
 * education once acceptance is saved. A pending or failed save can lead to another prompt. See
 * [ScreenCaptureAccess.requestConsent][io.screenstream.core.capture.ScreenCaptureAccess.requestConsent] for read
 * failures. When the host's Activity owns the result registry, disposing the submitting launcher, including one
 * restored after recreation, while that Activity is finishing ends the request as HostUnavailable.
 * Other terminal losses, such as before the launcher mounts, are not detected; with a different registry,
 * a warning is logged and this hook is disabled. Runtime permission requests use [RuntimePermissionHost].
 */
@Composable
public fun ScreenCaptureConsentHost() {
    val access: ScreenCaptureAccessImpl = koinInject()
    val log: Logger = koinInject(parametersHolder = remember(access) { parametersOf(access) })
    val request by access.currentRequest.collectAsStateWithLifecycle()
    val token = remember { Any() }
    val activity = LocalActivity.current
    val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
    val resultActivity = activity?.takeIf {
        registry != null && (it as? ActivityResultRegistryOwner)?.activityResultRegistry === registry
    }
    LaunchedEffect(access, activity, registry) {
        if (resultActivity == null) {
            log.w(
                "ScreenCaptureConsentHost",
                "Terminal consent settlement unavailable: Activity and result registry do not match",
            )
        }
    }
    LifecycleResumeEffect(access, token) {
        access.onHostResumed(token)
        onPauseOrDispose {
            access.onHostInactive(token)
        }
    }

    request?.let { current ->
        key(current.key) { ConsentRequestLauncher(access, token, current.key, current.submitted, resultActivity) }
    }
}

@Composable
private fun ConsentRequestLauncher(
    access: ScreenCaptureAccessImpl,
    token: Any,
    requestKey: String,
    submitted: Boolean,
    resultActivity: Activity?,
) {
    val contract = remember { ActivityResultContracts.StartActivityForResult() }
    val launcher = rememberLauncherForActivityResult(contract) { result -> access.deliver(requestKey, result) }
    val launchedHere = rememberSaveable(requestKey) { mutableStateOf(false) }
    DisposableEffect(access, resultActivity, requestKey) {
        onDispose {
            if (launchedHere.value && resultActivity?.isFinishing == true) access.abandonSubmitted(requestKey)
        }
    }

    val settings: StreamingSettingsStore = koinInject()
    val log: Logger = koinInject(parametersHolder = remember(settings) { parametersOf(settings) })
    val persistenceScope = rememberCoroutineScope()
    var educationGate: Boolean? by remember(requestKey) { mutableStateOf(null) }
    var educationAccepted by remember(requestKey) { mutableStateOf(false) }
    val educationGateOpen = submitted || educationGate == true

    LaunchedEffect(settings, access, token, requestKey) {
        if (submitted || educationGate != null || !access.canSubmit(requestKey, token)) return@LaunchedEffect
        val completed = try {
            settings.read().screenCaptureEducationCompleted
        } catch (cause: Exception) {
            if (cause is CancellationException) throw cause
            coroutineContext.ensureActive()
            access.failEducationRead(requestKey, token, cause)
            return@LaunchedEffect
        }
        coroutineContext.ensureActive()
        if (educationGate == null && access.canSubmit(requestKey, token)) {
            educationGate = completed
        }
    }

    if (educationGate == false && !educationGateOpen) {
        AlertDialog(
            onDismissRequest = { access.cancelBeforeSubmission(requestKey, token) },
            confirmButton = {
                TextButton(onClick = {
                    if (educationGate == false && access.canSubmit(requestKey, token)) {
                        educationAccepted = true
                        educationGate = true
                        persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                settings.markEducationCompleted()
                            } catch (cause: Exception) {
                                if (cause is CancellationException) throw cause
                                log.e("ScreenCaptureConsentHost", "Failed to save screen capture education", cause)
                            }
                        }
                    }
                }) { Text(stringResource(R.string.core_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { access.cancelBeforeSubmission(requestKey, token) }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
            title = { Text(stringResource(R.string.core_screen_capture_permission_required_title)) },
            text = { Text(stringResource(R.string.core_screen_capture_permission_education_message)) },
        )
    }

    LaunchedEffect(access, token, requestKey, launcher, educationGateOpen) {
        if (!educationGateOpen) return@LaunchedEffect
        coroutineContext.ensureActive()
        val intent = access.submit(requestKey, token, educationAccepted) ?: return@LaunchedEffect
        launchedHere.value = true
        try {
            launcher.launch(intent)
        } catch (cause: Throwable) {
            // Cancellation or a synchronous result can settle the request before the launcher throws.
            if (!access.failLaunch(requestKey, cause) && (cause is CancellationException || cause !is Exception)) {
                throw cause
            }
        }
    }
}
