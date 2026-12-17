package io.screenstream.core.compose

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import io.screenstream.core.permission.RuntimePermissions

/**
 * Provides the Activity's [RuntimePermissions], usually from [RuntimePermissionHost]. Reading the
 * value without a provider throws [IllegalStateException]. Services and other code outside the UI can
 * check [RuntimePermission.isGranted][io.screenstream.core.permission.RuntimePermission.isGranted]
 * with a `Context`.
 */
public val LocalRuntimePermissions: ProvidableCompositionLocal<RuntimePermissions> = staticCompositionLocalOf {
    error("RuntimePermissions is not provided")
}
