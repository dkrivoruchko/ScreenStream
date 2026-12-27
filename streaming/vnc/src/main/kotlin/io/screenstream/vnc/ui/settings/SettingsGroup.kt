package io.screenstream.vnc.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import io.screenstream.capture.ColorMode
import io.screenstream.capture.Mirror
import io.screenstream.capture.SourceRegion
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.StreamBehaviorSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController
import io.screenstream.vnc.ui.settings.access.CertificateSettingItem
import io.screenstream.vnc.ui.settings.access.CertificateTab
import io.screenstream.vnc.ui.settings.access.LoginLimitSettingItem
import io.screenstream.vnc.ui.settings.access.PasswordSettingItem
import io.screenstream.vnc.ui.settings.access.ProfileSettingItem
import io.screenstream.vnc.ui.settings.access.labelRes
import io.screenstream.vnc.ui.settings.automation.StopAfterAddressLossSettingItem
import io.screenstream.vnc.ui.settings.connection.NetworkFilterLabels
import io.screenstream.vnc.ui.settings.connection.NetworkFilterSettingItem
import io.screenstream.vnc.ui.settings.connection.PortSettingItem
import io.screenstream.vnc.ui.settings.connection.StreamNameSettingItem
import io.screenstream.vnc.ui.settings.images.CaptureAreaSettingItem
import io.screenstream.vnc.ui.settings.images.CropSettingItem
import io.screenstream.vnc.ui.settings.images.FrameRateSettingItem
import io.screenstream.vnc.ui.settings.images.MirrorSettingItem
import io.screenstream.vnc.ui.settings.images.RotationSettingItem
import io.screenstream.vnc.ui.settings.images.SizeSettingItem
import io.screenstream.vnc.ui.settings.images.labelRes

internal enum class SettingGroup(
    @param:StringRes val titleRes: Int,
    @param:DrawableRes val iconRes: Int,
    @param:StringRes val saveErrorRes: Int,
) {
    Image(R.string.vnc_pref_image_group, R.drawable.vnc_icon_image, R.string.vnc_pref_image_save_error),
    Automation(R.string.vnc_pref_automation_group, R.drawable.vnc_icon_automation, R.string.vnc_pref_automation_save_error),
    Connection(R.string.vnc_pref_connection_group, R.drawable.vnc_icon_lan, R.string.vnc_pref_connection_save_error),
    Access(R.string.vnc_pref_access_group, R.drawable.vnc_icon_access, R.string.vnc_pref_access_save_error),
}

/** Row order and searchable labels. Never index values from a user's settings. */
internal enum class Setting(
    val group: SettingGroup,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val extraTermResIds: List<Int> = emptyList(),
) {
    CaptureArea(
        SettingGroup.Image, R.string.vnc_pref_image_region, R.string.vnc_pref_image_region_summary,
        SourceRegion.entries.map { it.labelRes },
    ),
    Crop(
        SettingGroup.Image, R.string.vnc_pref_image_crop, R.string.vnc_pref_image_crop_summary,
        listOf(
            R.string.vnc_pref_image_crop_enabled, R.string.vnc_pref_image_crop_purpose,
            R.string.vnc_pref_image_crop_left, R.string.vnc_pref_image_crop_right,
            R.string.vnc_pref_image_crop_top, R.string.vnc_pref_image_crop_bottom,
        ),
    ),
    Size(
        SettingGroup.Image, R.string.vnc_pref_image_size, R.string.vnc_pref_image_size_summary,
        listOf(
            R.string.vnc_pref_image_size_scale, R.string.vnc_pref_image_size_target, R.string.vnc_pref_image_size_scale_label,
            R.string.vnc_pref_image_size_width_label, R.string.vnc_pref_image_size_height_label,
            R.string.vnc_pref_image_size_stretch, R.string.vnc_pref_image_size_fit_description,
            R.string.vnc_pref_image_size_stretch_value, R.string.vnc_pref_image_size_stretch_description,
        ),
    ),
    Rotate(
        SettingGroup.Image, R.string.vnc_pref_image_rotation, R.string.vnc_pref_image_rotation_summary,
        listOf(R.string.vnc_pref_image_rotation_search_terms),
    ),
    MirrorImage(
        SettingGroup.Image, R.string.vnc_pref_image_mirror, R.string.vnc_pref_image_mirror_summary,
        Mirror.entries.map { it.labelRes },
    ),
    Grayscale(SettingGroup.Image, R.string.vnc_pref_image_grayscale, R.string.vnc_pref_image_grayscale_summary),
    FrameRate(
        SettingGroup.Image, R.string.vnc_pref_image_rate, R.string.vnc_pref_image_rate_summary,
        listOf(
            R.string.vnc_pref_value_automatic, R.string.vnc_pref_image_rate_auto_description,
            R.string.vnc_pref_image_rate_fps, R.string.vnc_pref_image_rate_fps_label, R.string.vnc_pref_image_rate_fps_description,
            R.string.vnc_pref_image_rate_interval, R.string.vnc_pref_image_rate_interval_label, R.string.vnc_pref_image_rate_interval_description,
            R.string.vnc_pref_image_rate_fps_help, R.string.vnc_pref_image_rate_interval_help,
        ),
    ),
    AddressLossTimeout(
        SettingGroup.Automation, R.string.vnc_pref_automation_address_loss_timeout, R.string.vnc_pref_automation_address_loss_timeout_summary,
        listOf(R.string.vnc_pref_automation_address_loss_timeout_label, R.string.vnc_pref_automation_address_loss_timeout_help),
    ),
    KeepAwake(SettingGroup.Automation, R.string.vnc_pref_automation_keep_awake, R.string.vnc_pref_automation_keep_awake_summary),
    StopOnScreenOff(SettingGroup.Automation, R.string.vnc_pref_automation_stop_on_screen_off, R.string.vnc_pref_automation_stop_on_screen_off_summary),
    ViewerWarnings(SettingGroup.Automation, R.string.vnc_pref_automation_viewer_warnings, R.string.vnc_pref_automation_viewer_warnings_summary),

    NetworkFilter(
        SettingGroup.Connection, R.string.vnc_pref_connection_filter, R.string.vnc_pref_connection_filter_summary,
        listOf(
            R.string.vnc_pref_connection_filter_ip_version, R.string.vnc_pref_connection_filter_network_type,
            R.string.vnc_pref_connection_filter_address_type, R.string.vnc_pref_connection_filter_search_terms,
        ) + NetworkFilterLabels.familyLabelResIds.values + NetworkFilterLabels.interfaceLabelResIds.values + NetworkFilterLabels.categoryLabelResIds.values,
    ),
    Port(
        SettingGroup.Connection, R.string.vnc_pref_connection_tcp_port, R.string.vnc_pref_connection_tcp_port_summary,
        listOf(R.string.vnc_pref_connection_tcp_port_label),
    ),
    StreamName(
        SettingGroup.Connection, R.string.vnc_pref_connection_stream_name, R.string.vnc_pref_connection_stream_name_summary,
        listOf(R.string.vnc_pref_connection_stream_name_label, R.string.vnc_pref_connection_stream_name_help),
    ),

    Profile(
        SettingGroup.Access, R.string.vnc_pref_access_profile, R.string.vnc_pref_access_profile_summary,
        AccessProfile.entries.map { it.labelRes } + listOf(R.string.vnc_username, R.string.vnc_password),
    ),
    Password(
        SettingGroup.Access, R.string.vnc_pref_access_password, R.string.vnc_pref_access_password_summary,
        listOf(
            R.string.vnc_pref_access_policy_permanent, R.string.vnc_pref_access_policy_new_on_module_start,
            R.string.vnc_pref_access_policy_permanent_short, R.string.vnc_pref_access_policy_new_on_module_start_short,
            R.string.vnc_pref_access_policy_permanent_help, R.string.vnc_pref_access_policy_new_on_module_start_help,
            R.string.vnc_pref_access_password_vnc_auth_label, R.string.vnc_pref_access_password_x509_plain_label,
            R.string.vnc_pref_access_password_regenerate,
        ),
    ),
    LoginLimit(
        SettingGroup.Access, R.string.vnc_pref_access_login_limit, R.string.vnc_pref_access_login_limit_summary,
        listOf(R.string.vnc_pref_access_login_limit_label, R.string.vnc_pref_access_login_limit_help),
    ),
    HidePassword(SettingGroup.Access, R.string.vnc_pref_access_hide_password_on_start, R.string.vnc_pref_access_hide_password_on_start_summary),
    Certificate(
        SettingGroup.Access, R.string.vnc_pref_access_certificate, R.string.vnc_pref_access_certificate_summary,
        listOf(
            R.string.vnc_profile_x509_plain, R.string.vnc_certificate_fingerprint, R.string.vnc_certificate_pin, R.string.vnc_certificate_pem,
            R.string.vnc_copy_label, R.string.vnc_pref_access_certificate_regenerate, R.string.vnc_pref_access_certificate_replace,
        ) + CertificateTab.entries.flatMap { listOf(it.titleRes, it.copyRes) },
    ),
}

@Composable
internal fun SettingsGroup(
    group: SettingGroup,
    settings: VncSettings.Data,
    setupEditable: Boolean,
    certificate: CertificateDetails?,
    @StringRes certificateWarning: Int?,
    visibleSettings: Set<Setting>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    submit: (errorMessageRes: Int, edit: suspend UiController.() -> Boolean) -> Unit,
    attempt: StreamingModule.CaptureAttemptId?,
) {
    fun save(edit: suspend UiController.() -> Boolean) = submit(group.saveErrorRes, edit)
    fun updateImage(transform: ImageSettings.() -> ImageSettings) = save { editLive { copy(image = this.image.transform()) } }
    fun updateBehavior(transform: StreamBehaviorSettings.() -> StreamBehaviorSettings) = save { editLive { copy(behavior = this.behavior.transform()) } }

    val image = settings.image
    val behavior = settings.behavior
    val effectiveAccess = settings.access
    val lockedByStream = attempt != null
    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = group,
        modifier = Modifier.fillMaxWidth(),
    ) {
        var first = true
        for (setting in Setting.entries) {
            if (setting.group != group || (visibleSettings != null && setting !in visibleSettings)) continue
            if (!first) HorizontalDivider()
            first = false
            key(setting) {
                when (setting) {
                    Setting.CaptureArea -> CaptureAreaSettingItem(image.sourceRegion, ::updateImage)
                    Setting.Crop -> CropSettingItem(image.cropEnabled, image.cropInsets, ::updateImage)
                    Setting.Size -> SizeSettingItem(image, ::updateImage)
                    Setting.Rotate -> RotationSettingItem(image.rotation, ::updateImage)
                    Setting.MirrorImage -> MirrorSettingItem(image.mirror, ::updateImage)
                    Setting.Grayscale -> SettingSwitchItem(setting, R.drawable.vnc_icon_filter_b_and_w, image.colorMode == ColorMode.Grayscale) {
                        updateImage { copy(colorMode = if (colorMode == ColorMode.Grayscale) ColorMode.Color else ColorMode.Grayscale) }
                    }

                    Setting.FrameRate -> FrameRateSettingItem(image.frameRate, ::updateImage)
                    Setting.AddressLossTimeout -> StopAfterAddressLossSettingItem(behavior.addressLossTimeoutSeconds, ::updateBehavior)
                    Setting.KeepAwake -> SettingSwitchItem(setting, R.drawable.vnc_icon_bedtime_off, behavior.keepScreenAwake) {
                        updateBehavior { copy(keepScreenAwake = !keepScreenAwake) }
                    }

                    Setting.StopOnScreenOff -> SettingSwitchItem(setting, R.drawable.vnc_icon_screen_lock_portrait, behavior.stopOnScreenOff) {
                        updateBehavior { copy(stopOnScreenOff = !stopOnScreenOff) }
                    }

                    Setting.ViewerWarnings -> SettingSwitchItem(setting, R.drawable.vnc_icon_wifi_notification, behavior.warnOnViewerDisconnect) {
                        updateBehavior { copy(warnOnViewerDisconnect = !warnOnViewerDisconnect) }
                    }

                    Setting.NetworkFilter -> NetworkFilterSettingItem(settings.network.filter) { newFilter ->
                        save { editLive { copy(network = network.copy(filter = newFilter)) } }
                    }

                    Setting.Port -> PortSettingItem(settings.network.port, setupEditable, lockedByStream) { newPort ->
                        save { editSetup { copy(network = network.copy(port = newPort)) } }
                    }

                    Setting.StreamName -> StreamNameSettingItem(settings.name) { newName ->
                        save { editLive { copy(name = newName) } }
                    }

                    Setting.Profile -> ProfileSettingItem(effectiveAccess.profile, setupEditable) { profile ->
                        save { editSetup { copy(access = this.access.copy(profile = profile)) } }
                    }

                    Setting.Password -> PasswordSettingItem(effectiveAccess, setupEditable, attempt) { transform ->
                        save { editSetup { copy(access = this.access.transform()) } }
                    }

                    Setting.LoginLimit -> LoginLimitSettingItem(
                        effectiveAccess.limitFailedLogins, effectiveAccess.blockMinutes, setupEditable, lockedByStream,
                    ) { transform ->
                        save { editSetup { copy(access = this.access.transform()) } }
                    }

                    Setting.HidePassword -> SettingSwitchItem(setting, R.drawable.vnc_icon_visibility_off, effectiveAccess.hidePasswordOnCaptureStart) {
                        save { editLive { copy(access = this.access.copy(hidePasswordOnCaptureStart = !this.access.hidePasswordOnCaptureStart)) } }
                    }

                    Setting.Certificate -> CertificateSettingItem(certificate, certificateWarning, setupEditable) {
                        submit(R.string.vnc_pref_access_certificate_regenerate_error) { regenerateCertificate() }
                    }
                }
            }
        }
    }
}
