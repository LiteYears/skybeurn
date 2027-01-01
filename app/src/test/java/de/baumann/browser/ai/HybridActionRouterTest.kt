package de.baumann.browser.ai

import de.baumann.browser.ai.shizuku.ShizukuConnection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridActionRouterTest {

    private fun router(
        browserResult: ActionResult = ActionResult.Success("browser ok"),
        deviceResult: ActionResult = ActionResult.Success("device ok")
    ): HybridActionRouter {
        val shizuku = ShizukuConnection { }
        return HybridActionRouter(
            shizuku = shizuku,
            browserExecutor = { browserResult },
            deviceExecutor = { deviceResult }
        )
    }

    @Test
    fun browserNavigate_validHttps_routesToBrowserExecutor() = runTest {
        val result = router().execute(
            AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://example.com"))
        )
        assertTrue(result is ActionResult.Success)
    }

    @Test
    fun browserNavigate_javascriptScheme_rejectedByValidator() = runTest {
        val result = router().execute(
            AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "javascript:alert(1)"))
        )
        assertTrue(result is ActionResult.Rejected)
    }

    @Test
    fun deviceSettingChange_requiresLocalConfirmationEvenWhenModelSetsFalse() = runTest {
        val action = AgentAction.Device(
            capability = DeviceCapability.CHANGE_APPROVED_SETTING,
            arguments = mapOf("key" to "screen_brightness", "value" to "120"),
            requiresShizuku = true,
            requiresUserConfirmation = false
        )
        val result = router().execute(action, userConfirmed = false)
        assertEquals(ActionResult.NeedsUserConfirmation, result)
    }

    @Test
    fun deviceSettingChange_disallowedKey_rejected() = runTest {
        val action = AgentAction.Device(
            capability = DeviceCapability.CHANGE_APPROVED_SETTING,
            arguments = mapOf("key" to "adb_enabled", "value" to "0"),
            requiresShizuku = true
        )
        val result = router().execute(action, userConfirmed = true)
        assertTrue(result is ActionResult.Rejected)
    }

    @Test
    fun deviceAction_notMarkedForShizuku_rejected() = runTest {
        val action = AgentAction.Device(
            capability = DeviceCapability.LIST_LAUNCHABLE_APPS,
            requiresShizuku = false
        )
        val result = router().execute(action)
        assertTrue(result is ActionResult.Rejected)
    }

    @Test
    fun deviceAction_withoutBinderAccess_needsShizukuPermission() = runTest {
        val action = AgentAction.Device(
            capability = DeviceCapability.OPEN_INSTALLED_APP,
            arguments = mapOf("package" to "com.android.settings")
        )
        val result = router().execute(action)
        assertEquals(ActionResult.NeedsShizukuPermission, result)
    }

    @Test
    fun argumentValidator_rejectsBadPackageNames() {
        val err = ActionArgumentValidator.validateDevice(
            AgentAction.Device(
                capability = DeviceCapability.OPEN_INSTALLED_APP,
                arguments = mapOf("package" to "rm -rf /")
            )
        )
        assertNotNull(err)
        assertNull(
            ActionArgumentValidator.validateDevice(
                AgentAction.Device(
                    capability = DeviceCapability.OPEN_INSTALLED_APP,
                    arguments = mapOf("package" to "com.android.chrome")
                )
            )
        )
    }

    @Test
    fun redactSensitiveArgs_masksSecrets() {
        val redacted = ActionArgumentValidator.redactSensitiveArgs(
            mapOf("selector" to "#pw", "password" to "superSecret123", "api_key" to "nvapi-xyz")
        )
        assertEquals("#pw", redacted["selector"])
        assertEquals("••••••", redacted["password"])
        assertEquals("••••••", redacted["api_key"])
        assertFalse(redacted.values.any { it.contains("superSecret") || it.contains("nvapi") })
    }

    @Test
    fun clickAt_validNormalizedCoords_routesToBrowser() = runTest {
        val result = router().execute(
            AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.42", "y" to "0.78"))
        )
        assertTrue(result is ActionResult.Success)
    }

    @Test
    fun clickAt_outOfBounds_rejected() = runTest {
        val result = router().execute(
            AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "1.5", "y" to "0.5"))
        )
        assertTrue(result is ActionResult.Rejected)
    }

    @Test
    fun clickElement_withTextFallback_allowed() = runTest {
        val result = router().execute(
            AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("text" to "Sign Up"))
        )
        assertTrue(result is ActionResult.Success)
    }

    @Test
    fun selectOption_validArgs_allowed_andMissingValueRejected() = runTest {
        val ok = router().execute(
            AgentAction.Browser(BrowserOperation.SELECT_OPTION, mapOf("elementId" to "4", "value" to "United States"))
        )
        assertTrue(ok is ActionResult.Success)

        val bad = router().execute(
            AgentAction.Browser(BrowserOperation.SELECT_OPTION, mapOf("elementId" to "4"))
        )
        assertTrue(bad is ActionResult.Rejected)
    }

    @Test
    fun pressKey_validKeyAllowed_invalidRejected() = runTest {
        val ok = router().execute(
            AgentAction.Browser(BrowserOperation.PRESS_KEY, mapOf("key" to "Escape"))
        )
        assertTrue(ok is ActionResult.Success)

        val bad = router().execute(
            AgentAction.Browser(BrowserOperation.PRESS_KEY, mapOf("key" to "FormatDisk"))
        )
        assertTrue(bad is ActionResult.Rejected)
    }

    @Test
    fun scroll_horizontalAndNestedContainer_allowed() = runTest {
        val ok = router().execute(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "right", "containerId" to "2"))
        )
        assertTrue(ok is ActionResult.Success)

        val bad = router().execute(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "containerId" to "-1"))
        )
        assertTrue(bad is ActionResult.Rejected)
    }
}
