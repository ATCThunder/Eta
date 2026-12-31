package io.github.mangi.eta.core.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformCapabilitiesTest {
    private fun capabilities(sdk: Int): PlatformCapabilities = PlatformCapabilities { sdk }

    @Test
    fun coreProfileIsAvailableFromApi31() {
        val expectedProfile = CoreFeatureProfile(
            chat = true,
            skills = true,
            textOverlayAssistant = true,
            memory = true,
        )
        for (sdk in listOf(31, 32, 33, 34, 36, 37)) {
            val caps = capabilities(sdk)
            assertTrue("API $sdk core", caps.supportsAndroid12Core)
            assertTrue("API $sdk skills", caps.supportsSkillsCore)
            assertTrue("API $sdk overlay", caps.supportsTextOverlayAssistant)
            assertTrue("API $sdk memory", caps.supportsMemoryCore)
            assertEquals("API $sdk profile", expectedProfile, caps.coreProfile)
            assertTrue("API $sdk profile available", caps.coreProfile.available)
            assertEquals(sdk, caps.sdkInt)
        }

        val belowCore = capabilities(30)
        assertFalse(belowCore.supportsAndroid12Core)
        assertFalse(belowCore.coreProfile.available)
    }

    @Test
    fun android12UsesSystemLanguageAndSkipsTheShaderWave() {
        for (sdk in listOf(31, 32, 33, 34)) {
            val caps = capabilities(sdk)
            assertTrue(caps.supportsTextOverlayAssistant)
            assertEquals("API $sdk app language", sdk >= 33, caps.supportsAppLocales)
            assertEquals("API $sdk shader wave", sdk >= 33, caps.supportsAssistantWave)
        }
    }

    @Test
    fun notificationPermissionAndPredictiveBackRequireApi33() {
        assertFalse(capabilities(31).supportsNotificationRuntimePermission)
        assertFalse(capabilities(31).supportsPredictiveBack)
        assertFalse(capabilities(32).supportsNotificationRuntimePermission)
        assertFalse(capabilities(32).supportsPredictiveBack)
        assertTrue(capabilities(33).supportsNotificationRuntimePermission)
        assertTrue(capabilities(33).supportsPredictiveBack)
        assertTrue(capabilities(34).supportsNotificationRuntimePermission)
        assertTrue(capabilities(34).supportsPredictiveBack)
        assertTrue(capabilities(37).supportsNotificationRuntimePermission)
        assertTrue(capabilities(37).supportsPredictiveBack)
    }

    @Test
    fun specialUseForegroundServiceAndExtendedRuntimeRequireApi34() {
        for (sdk in listOf(31, 32, 33)) {
            val caps = capabilities(sdk)
            assertFalse("API $sdk special use FGS", caps.supportsSpecialUseForegroundService)
            assertFalse("API $sdk extended", caps.supportsExtendedRuntime)
            assertFalse("API $sdk extended profile", caps.extendedProfile.available)
            assertFalse(caps.extendedProfile.mcpServer)
            assertFalse(caps.extendedProfile.terminal)
            assertFalse(caps.extendedProfile.root)
            assertFalse(caps.extendedProfile.skillsPrewarm)
        }
        for (sdk in listOf(34, 36, 37)) {
            val caps = capabilities(sdk)
            assertTrue("API $sdk special use FGS", caps.supportsSpecialUseForegroundService)
            assertTrue("API $sdk extended", caps.supportsExtendedRuntime)
            assertTrue("API $sdk extended profile", caps.extendedProfile.available)
            assertTrue(caps.extendedProfile.scheduledTasks)
            assertTrue(caps.extendedProfile.mcpServer)
            assertTrue(caps.extendedProfile.terminal)
            assertTrue(caps.extendedProfile.root)
            assertTrue(caps.extendedProfile.speech)
            assertTrue(caps.extendedProfile.mindPulse)
            assertTrue(caps.extendedProfile.linuxEnvironment)
            assertTrue(caps.extendedProfile.skillsPrewarm)
            assertTrue(caps.extendedProfile.browser)
            assertTrue(caps.extendedProfile.guiVirtualDisplay)
            assertTrue(caps.extendedProfile.xposedIntegration)
        }
    }

    @Test
    fun nodeIdentityAndPerWindowCaptureHaveSeparateApiBoundaries() {
        for (sdk in listOf(31, 32, 33, 34, 36)) {
            val caps = capabilities(sdk)
            assertEquals("API $sdk node identity", sdk >= 33, caps.supportsAccessibilityNodeUniqueId)
            assertEquals("API $sdk directional scroll", sdk >= 34, caps.supportsDirectionalScroll)
            assertEquals("API $sdk window capture", sdk >= 34, caps.supportsAccessibilityWindowScreenshot)
        }
    }

    @Test
    fun appFunctionsAndLiveUpdatesRequireApi36() {
        for (sdk in listOf(31, 32, 33, 34)) {
            val caps = capabilities(sdk)
            assertFalse("API $sdk AppFunctions", caps.supportsAppFunctions)
            assertFalse("API $sdk Live Updates", caps.supportsLiveUpdates)
        }
        for (sdk in listOf(36, 37)) {
            val caps = capabilities(sdk)
            assertTrue("API $sdk AppFunctions", caps.supportsAppFunctions)
            assertTrue("API $sdk Live Updates", caps.supportsLiveUpdates)
        }
    }

    @Test
    fun localNetworkPermissionRequiresApi37() {
        for (sdk in listOf(31, 32, 33, 34, 36)) {
            assertFalse("API $sdk local network", capabilities(sdk).supportsLocalNetworkPermission)
        }
        assertTrue(capabilities(37).supportsLocalNetworkPermission)
    }

    @Test
    fun availabilityReportsStableReasonAndErrorCode() {
        val api31AppFunctions = capabilities(31).availability(UnsupportedFeature.APP_FUNCTIONS)
        assertFalse(api31AppFunctions.supported)
        assertEquals(36, api31AppFunctions.requiredApiLevel)
        assertEquals(31, api31AppFunctions.currentSdkInt)
        assertEquals(UnsupportedReason.PLATFORM_VERSION_TOO_LOW, api31AppFunctions.reason)
        assertEquals("UNSUPPORTED_PLATFORM_FEATURE", api31AppFunctions.errorCode)

        val api37AppFunctions = capabilities(37).availability(UnsupportedFeature.APP_FUNCTIONS)
        assertTrue(api37AppFunctions.supported)
        assertNull(api37AppFunctions.reason)
        assertNull(api37AppFunctions.errorCode)

        val api33Core = capabilities(33).availability(UnsupportedFeature.SKILLS_CORE)
        assertTrue(api33Core.supported)
        val api33Extended = capabilities(33).availability(UnsupportedFeature.EXTENDED_RUNTIME)
        assertFalse(api33Extended.supported)
        assertEquals(UnsupportedReason.PLATFORM_VERSION_TOO_LOW, api33Extended.reason)
        assertTrue(capabilities(34).isSupported(UnsupportedFeature.EXTENDED_RUNTIME))
        assertTrue(capabilities(34).isSupported(UnsupportedFeature.SPECIAL_USE_FOREGROUND_SERVICE))
        assertFalse(capabilities(34).isSupported(UnsupportedFeature.LOCAL_NETWORK_PERMISSION))
        assertTrue(capabilities(37).isSupported(UnsupportedFeature.LOCAL_NETWORK_PERMISSION))
    }
}
