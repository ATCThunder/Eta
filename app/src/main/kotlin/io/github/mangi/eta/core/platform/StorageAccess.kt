package io.github.mangi.eta.core.platform

import android.os.Environment

/** Android 12 在没有可用存储卷时可能直接读取空列表的第一项。查询失败时按未授权处理。 */
internal fun hasAllFilesAccess(
    check: () -> Boolean = { Environment.isExternalStorageManager() },
): Boolean = try {
    check()
} catch (_: IndexOutOfBoundsException) {
    false
} catch (_: SecurityException) {
    false
}
