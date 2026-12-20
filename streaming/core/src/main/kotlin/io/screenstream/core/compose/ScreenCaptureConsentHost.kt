package io.screenstream.core.compose

import android.app.Activity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.Modifier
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
 * Mount once at the Activity root, outside module screens, to host screen capture education and Android's
 * consent launcher. Use the Activity's lifecycle and an Activity Result registry that restores in-flight
 * results across recreation. Use [RuntimePermissionHost] for runtime permissions.
 *
 * A resumed host can handle fresh consent. Once submitted, a request keeps its result association across pause
 * and Activity recreation in the same process without launching again.
 *
 * The host saves education acceptance independently of Android consent and capture startup. Later requests skip
 * education when settings report completion. A pending or failed save or a read that returns defaults can show
 * the prompt again. See
 * [ScreenCaptureAccess.requestConsent][io.screenstream.core.capture.ScreenCaptureAccess.requestConsent]
 * for read failures.
 *
 * If the Activity owns the result registry, disposing the submitting launcher while the Activity is finishing
 * ends the matching submitted request with
 * [HostUnavailable][io.screenstream.core.capture.ScreenCaptureAccess.NoGrantReason.HostUnavailable]. This
 * includes a launcher restored after recreation. If the registry does not match, the host logs a warning and
 * disables this check. Losing the Activity before the launcher mounts can leave the request pending.
 */
@Composable
public fun ScreenCaptureConsentHost() {
    val access: ScreenCaptureAccessImpl = koinInject()
    val log: Logger = koinInject(parametersHolder = remember(access) { parametersOf(access) })
    val request by access.currentRequest.collectAsStateWithLifecycle()
    val hostToken = remember { Any() }
    val activity = LocalActivity.current
    val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
    val registryOwnerActivity = activity?.takeIf {
        registry != null && (it as? ActivityResultRegistryOwner)?.activityResultRegistry === registry
    }
    LaunchedEffect(access, activity, registry) {
        if (registryOwnerActivity == null) {
            log.w(
                "ScreenCaptureConsentHost",
                "Terminal consent settlement unavailable: Activity and result registry do not match",
            )
        }
    }
    LifecycleResumeEffect(access, hostToken) {
        access.onHostResumed(hostToken)
        onPauseOrDispose {
            access.onHostInactive(hostToken)
        }
    }

    request?.let { current ->
        key(current.key) { ConsentRequestLauncher(access, hostToken, current.key, current.submitted, registryOwnerActivity) }
    }
}

@Composable
private fun ConsentRequestLauncher(
    access: ScreenCaptureAccessImpl,
    hostToken: Any,
    requestKey: String,
    submitted: Boolean,
    registryOwnerActivity: Activity?,
) {
    val contract = remember { ActivityResultContracts.StartActivityForResult() }
    val launcher = rememberLauncherForActivityResult(contract) { result -> access.deliverActivityResult(requestKey, result) }
    // All hosts can see submission. Only the submitting launcher or its restored instance owns the finishing check.
    val ownsLaunch = rememberSaveable(requestKey) { mutableStateOf(false) }
    DisposableEffect(access, registryOwnerActivity, requestKey) {
        onDispose {
            if (ownsLaunch.value && registryOwnerActivity?.isFinishing == true) access.abandonSubmittedRequest(requestKey)
        }
    }

    val settings: StreamingSettingsStore = koinInject()
    val log: Logger = koinInject(parametersHolder = remember(settings) { parametersOf(settings) })
    val persistenceScope = rememberCoroutineScope()
    var educationCompleted: Boolean? by remember(requestKey) { mutableStateOf(null) }
    var educationAcceptedThisRequest by remember(requestKey) { mutableStateOf(false) }
    val educationGateOpen = submitted || educationCompleted == true

    LaunchedEffect(settings, access, hostToken, requestKey) {
        if (submitted || educationCompleted != null || !access.canSubmit(requestKey, hostToken)) return@LaunchedEffect
        val previouslyCompleted = try {
            settings.read().screenCaptureEducationCompleted
        } catch (cause: Exception) {
            if (cause is CancellationException) throw cause
            coroutineContext.ensureActive()
            access.handleEducationReadFailure(requestKey, hostToken, cause)
            return@LaunchedEffect
        }
        coroutineContext.ensureActive()
        if (educationCompleted == null && access.canSubmit(requestKey, hostToken)) {
            educationCompleted = previouslyCompleted
        }
    }

    if (educationCompleted == false && !submitted) {
        ScreenCaptureEducationDialog(
            onContinue = {
                if (educationCompleted == false && access.canSubmit(requestKey, hostToken)) {
                    educationAcceptedThisRequest = true
                    educationCompleted = true
                    // Start the non-cancellable settings edit before disposal can cancel this scope.
                    persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            settings.markScreenCaptureEducationCompleted()
                        } catch (cause: Exception) {
                            if (cause is CancellationException) throw cause
                            log.e("ScreenCaptureConsentHost", "Failed to save screen capture education", cause)
                        }
                    }
                }
            },
            onDismiss = { access.declineEducation(requestKey, hostToken) },
        )
    }

    LaunchedEffect(access, hostToken, requestKey, launcher, educationGateOpen) {
        if (!educationGateOpen) return@LaunchedEffect
        coroutineContext.ensureActive()
        val intent = access.submit(requestKey, hostToken, educationAcceptedThisRequest) ?: return@LaunchedEffect
        ownsLaunch.value = true
        try {
            launcher.launch(intent)
        } catch (cause: Throwable) {
            // Cancellation or a synchronous result can settle the request before the launcher throws.
            if (!access.handleLaunchFailure(requestKey, cause) && (cause is CancellationException || cause !is Exception)) {
                throw cause
            }
        }
    }
}

@Composable
internal fun ScreenCaptureEducationDialog(onContinue: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onContinue) { Text(stringResource(R.string.core_continue)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.core_cancel)) }
        },
        title = { Text(stringResource(R.string.core_screen_capture_permission_required_title)) },
        text = {
            Text(
                text = stringResource(R.string.core_screen_capture_permission_education_message),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
    )
}
