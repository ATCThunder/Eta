package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.ui.app.executionNotificationPermissionRequired
import io.github.mangi.eta.ui.app.shouldRequestExecutionNotificationPermission
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionNotificationPermissionTest {
    @Test
    fun postNotificationsRequestOnlyStartsAtApi33() {
        assertFalse(executionNotificationPermissionRequired(31))
        assertFalse(executionNotificationPermissionRequired(32))
        assertTrue(executionNotificationPermissionRequired(33))
        assertTrue(executionNotificationPermissionRequired(34))
        assertTrue(executionNotificationPermissionRequired(36))
    }

    @Test
    fun android12And13RequestDecisionIsNoOpBelowApi33() {
        assertFalse(shouldRequestExecutionNotificationPermission(sdkInt = 31, granted = false, requestedBefore = false))
        assertFalse(shouldRequestExecutionNotificationPermission(sdkInt = 32, granted = false, requestedBefore = false))
        assertTrue(shouldRequestExecutionNotificationPermission(sdkInt = 33, granted = false, requestedBefore = false))
        assertFalse(shouldRequestExecutionNotificationPermission(sdkInt = 33, granted = true, requestedBefore = false))
        assertFalse(shouldRequestExecutionNotificationPermission(sdkInt = 33, granted = false, requestedBefore = true))
    }
}
