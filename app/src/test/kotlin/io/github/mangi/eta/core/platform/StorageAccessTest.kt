package io.github.mangi.eta.core.platform

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageAccessTest {
    @Test
    fun missingPrimaryVolumeDoesNotBreakPermissionChecks() {
        assertFalse(hasAllFilesAccess { throw ArrayIndexOutOfBoundsException(0) })
    }

    @Test
    fun deniedStorageQueryDoesNotGrantAccess() {
        assertFalse(hasAllFilesAccess { throw SecurityException() })
    }

    @Test
    fun reflectsCurrentGrantWithoutCaching() {
        var granted = false
        val check = { granted }
        assertFalse(hasAllFilesAccess(check))
        granted = true
        assertTrue(hasAllFilesAccess(check))
        granted = false
        assertFalse(hasAllFilesAccess(check))
    }
}
