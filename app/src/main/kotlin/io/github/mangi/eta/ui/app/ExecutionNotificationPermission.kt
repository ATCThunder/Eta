package io.github.mangi.eta.ui.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import io.github.mangi.eta.core.platform.PlatformCapabilities

/** POST_NOTIFICATIONS 是 Android 13（API 33）起的运行时权限；Android 12 不调用权限请求。 */
internal fun executionNotificationPermissionRequired(sdkInt: Int): Boolean =
    PlatformCapabilities { sdkInt }.supportsNotificationRuntimePermission

internal fun shouldRequestExecutionNotificationPermission(
    sdkInt: Int,
    granted: Boolean,
    requestedBefore: Boolean,
): Boolean =
    executionNotificationPermissionRequired(sdkInt) && !granted && !requestedBefore

/** 在用户启动后台任务时首次询问；拒绝通知不阻止任务，后续可从权限页手动设置。 */
@Composable
internal fun rememberExecutionNotificationRequest(): () -> Unit {
    if (!executionNotificationPermissionRequired(Build.VERSION.SDK_INT)) return {}
    val context = LocalContext.current
    val preferences = remember(context.applicationContext) {
        context.applicationContext.getSharedPreferences("eta_execution_notifications", Context.MODE_PRIVATE)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    return {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        val requestedBefore = preferences.getBoolean("requested", false)
        if (shouldRequestExecutionNotificationPermission(Build.VERSION.SDK_INT, granted, requestedBefore)) {
            preferences.edit().putBoolean("requested", true).apply()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
