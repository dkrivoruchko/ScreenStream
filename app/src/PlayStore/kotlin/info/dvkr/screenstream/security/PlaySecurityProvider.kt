package info.dvkr.screenstream.security

import android.content.Context
import android.os.Build
import com.google.android.gms.common.GooglePlayServicesNotAvailableException
import com.google.android.gms.common.GooglePlayServicesRepairableException
import com.google.android.gms.security.ProviderInstaller
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.parameter.parametersOf

/**
 * Installs the [Google Play services TLS provider](https://developer.android.com/privacy-and-security/security-gms-provider)
 * for this process on Android 7–11 (API 24–30). Older platform providers can reject valid P-384 server certificates.
 *
 * Installation runs in the background and must finish before the verifier creates its HTTP client,
 * which may otherwise keep the old provider. Only the verifier field test waits. It skips verification
 * if installation fails.
 */
@Singleton(createdAtStart = true)
internal class PlaySecurityProvider(context: Context) : KoinComponent {
    // Installation affects the whole process and must survive Activity recreation.
    private val installation: Deferred<Boolean>? = if (Build.VERSION.SDK_INT in Build.VERSION_CODES.N..Build.VERSION_CODES.R) {
        val log = get<Logger> { parametersOf(this) }
        CoroutineScope(Dispatchers.IO).async {
            try {
                ProviderInstaller.installIfNeeded(context)
                true
            } catch (failure: Exception) {
                val code = when (failure) {
                    is GooglePlayServicesRepairableException -> failure.connectionStatusCode
                    is GooglePlayServicesNotAvailableException -> failure.errorCode
                    else -> null
                }
                log.e("installIfNeeded", "Provider installation failed, type=${failure.javaClass.simpleName}, code=$code")
                false
            }
        }
    } else null

    suspend fun awaitReady(): Boolean = installation?.await() ?: true
}
