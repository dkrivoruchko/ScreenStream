package info.dvkr.screenstream

import androidx.activity.ComponentActivity
import androidx.lifecycle.withResumed
import info.dvkr.screenstream.review.attachAppReview
import info.dvkr.screenstream.security.PlaySecurityProvider
import io.screenstream.shared.logging.Logger
import io.screenstream.verifier.fieldtest.attachVerifierPrefetch
import org.koin.android.ext.android.get
import org.koin.core.parameter.parametersOf

internal suspend fun attachStoreServices(activity: ComponentActivity) {
    attachAppReview(activity)
    if (!activity.get<PlaySecurityProvider>().awaitReady()) return
    activity.lifecycle.withResumed {
        if (activity.isFinishing) return@withResumed
        val app = activity.application
        attachVerifierPrefetch(
            application = app,
            issuer = app.getString(R.string.verifier_issuer).trim(),
            cloudProjectNumber = app.getString(R.string.cloud_project_number).trim(),
        ) { failure ->
            app.get<Logger> { parametersOf(app) }.e("VerifierPrefetch", failure.message.orEmpty(), failure)
        }
    }
}
