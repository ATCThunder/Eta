package io.github.mangi.eta.ui.app

import android.content.pm.ApplicationInfo
import android.os.Build
import io.github.mangi.eta.core.AndroidAgentLogger
import org.lsposed.hiddenapibypass.HiddenApiBypass

internal object PredictiveBackController {
    private const val METHOD_NAME = "setEnableOnBackInvokedCallback"

    /** Predictive Back 仅在 Android 13（API 33）及以上存在；低版本保留系统默认返回动画。 */
    internal fun supportsPredictiveBack(sdkInt: Int): Boolean =
        sdkInt >= Build.VERSION_CODES.TIRAMISU

    fun apply(
        applicationInfo: ApplicationInfo,
        enabled: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (!supportsPredictiveBack(sdkInt)) return false
        return runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/content/pm/ApplicationInfo;->$METHOD_NAME",
            )
            ApplicationInfo::class.java.getDeclaredMethod(
                METHOD_NAME,
                Boolean::class.javaPrimitiveType,
            ).apply {
                isAccessible = true
                invoke(applicationInfo, enabled)
            }
        }.fold(
            onSuccess = { true },
            onFailure = {
                AndroidAgentLogger.warn("Predictive back setting could not be applied")
                false
            },
        )
    }
}
