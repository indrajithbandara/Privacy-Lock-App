package com.example

import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.os.PowerManager
import android.app.KeyguardManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.AppDatabase
import com.example.data.PrivacyRepository
import com.example.security.AppLockManager
import com.example.security.SecurityUtils
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

/** Exercises real Android window events against a separately installed, harmless fixture APK. */
@RunWith(AndroidJUnit4::class)
class ForegroundProtectionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val fixture = "com.example.protectionfixture"
    private lateinit var automation: UiAutomation

    private fun eventually(description: String, timeout: Long = 15_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(200)
        }
        fail("Timed out: $description")
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = automation.rootInActiveWindow ?: return emptyList()
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            result.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        visit(root)
        return result
    }

    private fun hasText(text: String) = nodes().any { it.text?.toString() == text }

    private fun awaitRealLock(prompt: String, timeout: Long = 15_000) {
        // A secure activity can be absent from UiAutomation's accessibility tree even
        // when its window is visible. Check actual resumed/focused lifecycle and rendered UI.
        eventually("foreground lock activity resumed and focused", timeout) {
            var focused = false
            instrumentation.runOnMainSync {
                focused = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).any { it is LockActivity && it.hasWindowFocus() }
            }
            focused
        }
        compose.waitUntil(timeoutMillis = 15_000) { compose.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(prompt).assertIsDisplayed()
    }

    private fun awaitFixtureContent() {
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        try {
            eventually("fixture access after authentication", 60_000) { hasText("Fixture content visible") }
        } catch (failure: AssertionError) {
            android.util.Log.i("ForegroundProtectionTest", "Restoration diagnostics: session=${AppLockManager.isPackageTemporarilyUnlocked(fixture)}, target=${AppLockManager.isForegroundTarget(fixture)}, fixtureWindow=${nodes().any { it.packageName?.toString() == fixture }}")
            throw failure
        }
    }
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return tapNode(node)
    }

    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        // Settings rows may omit click actions. Also use ordinary touches for the PIN keypad.
        if (!node.isVisibleToUser) return false
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.isEmpty) return false
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        return true
    }
    private fun clickText(text: String): Boolean = nodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == text }?.let(::clickNode) == true
    private fun clickSwitch(): Boolean = nodes().firstOrNull { it.className?.toString() == "android.widget.Switch" && it.isEnabled }?.let(::clickNode) == true
    private fun scrollForward(): Boolean {
        if (nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) return true
        val bounds = Rect().also { automation.rootInActiveWindow?.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false
        shell("input swipe ${bounds.centerX()} ${bounds.bottom * 3 / 4} ${bounds.centerX()} ${bounds.bottom / 4} 300")
        return true
    }
    private fun launchSettings() {
        shell("am start -W -a android.settings.ACCESSIBILITY_SETTINGS -f 0x10008000")
    }

    /** Exercise the visible, user-controlled Android Settings consent flow; no secure-setting writes. */
    private fun changeServiceThroughSettings(enable: Boolean) {
        if (SecurityUtils.isAccessibilityServiceEnabled(context) == enable) return
        val scenario = if (enable) ActivityScenario.launch(MainActivity::class.java) else null
        try {
            if (enable) {
                val disclosure = context.getString(R.string.accessibility_settings)
                // A configured PIN now gates MainActivity itself; authenticate
                // through the real gate before expecting protected screens.
                compose.waitUntil(timeoutMillis = 30_000) {
                    compose.onAllNodesWithText(disclosure).fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithTag("keypad_btn_2").fetchSemanticsNodes().isNotEmpty()
                }
                if (compose.onAllNodesWithText(disclosure).fetchSemanticsNodes().isEmpty()) {
                    enterPin("246810")
                    compose.waitUntil(timeoutMillis = 60_000) { compose.onAllNodesWithText(disclosure).fetchSemanticsNodes().isNotEmpty() }
                }
                compose.onNodeWithText(disclosure).assertIsDisplayed().performClick()
                compose.onNodeWithText(context.getString(R.string.accessibility_consent_open)).assertIsDisplayed().performClick()
                eventually("system settings opened") { nodes().any { it.packageName?.toString() == "com.android.settings" } }
            } else launchSettings()
            val name = context.getString(R.string.app_name)
            eventually("accessibility settings service list", 60_000) {
                if (hasText(name)) return@eventually true
                clickText("Downloaded apps") || clickText("Installed apps") || scrollForward()
                false
            }
            try {
                eventually("open service settings", 60_000) {
                    // The detail page shows a switch and a "Use <name>" row;
                    // the service name itself may not be clickable there.
                    if (nodes().any { it.className?.toString() == "android.widget.Switch" }) true
                    else if (clickText(name)) true
                    else { scrollForward(); false }
                }
            } catch (failure: AssertionError) {
                android.util.Log.i("ForegroundProtectionTest", "Settings diagnostics: visibleTexts=${nodes().mapNotNull { it.text?.toString() }.filter { it.isNotBlank() }.distinct().take(40)}")
                throw failure
            }
            eventually("service switch", 60_000) { clickSwitch() }
            eventually("system consent", 30_000) {
                if (SecurityUtils.isAccessibilityServiceEnabled(context) == enable) return@eventually true
                listOf("Allow", "OK", "Stop", "Turn off").any { clickText(it) }
                false
            }
            eventually("service connection state", 60_000) { AppLockManager.serviceConnected.value == enable }
            android.util.Log.i("ForegroundProtectionTest", "Service consent completed: $enable")
        } finally {
            // Do not close the launching activity while Android Settings is still in
            // its user consent flow; doing so can remove the Settings task on older APIs.
            scenario?.close()
        }
    }

    private fun shell(command: String) {
        automation.executeShellCommand(command).use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
        }
    }

    private fun launchFixture() {
        // Compose/Espresso may acquire UiAutomation during UI interactions. Always
        // reacquire the non-suppressing connection before a real external-app launch.
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        eventually("service remains connected before fixture launch", 60_000) { AppLockManager.serviceConnected.value }
        // The accessibility service can miss the first window event on a
        // slow emulator; relaunch the fixture until it is observed.
        var observed = false
        repeat(3) {
            if (!observed) {
                shell("am start -W -n $fixture/.FixtureActivity")
                // On older APIs UiAutomation can suppress other accessibility
                // services; disconnect it while waiting for the real service
                // to observe the fixture, then reconnect for assertions.
                runCatching { automation.javaClass.getMethod("destroy").invoke(automation) }
                val deadline = SystemClock.elapsedRealtime() + 20_000
                while (!observed && SystemClock.elapsedRealtime() < deadline) {
                    observed = AppLockManager.isForegroundTarget(fixture)
                    if (!observed) SystemClock.sleep(200)
                }
                automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            }
        }
        if (!observed) {
            android.util.Log.i("ForegroundProtectionTest", "Foreground diagnostics: connected=${AppLockManager.serviceConnected.value}, enabled=${SecurityUtils.isAccessibilityServiceEnabled(context)}, windowPackages=${nodes().mapNotNull { it.packageName?.toString() }.distinct()}")
            // A home press and relaunch produces a fresh window-state event.
            shell("input keyevent KEYCODE_HOME")
            SystemClock.sleep(1000)
            shell("am start -W -n $fixture/.FixtureActivity")
            runCatching { automation.javaClass.getMethod("destroy").invoke(automation) }
            try {
                eventually("service observed fixture foreground", 30_000) { AppLockManager.isForegroundTarget(fixture) }
            } finally {
                automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            }
        }
    }
    private fun enterPin(pin: String) {
        pin.forEachIndexed { index, digit ->
            // Interact with the real LockActivity Compose node, not a separate test activity
            // or a fake credential callback. Android window assertions remain external.
            compose.onNodeWithTag("keypad_btn_$digit").assertIsDisplayed().performTouchInput { click() }
            if (index < pin.lastIndex) {
                val expected = context.getString(R.string.auth_digits_entered, index + 1)
                // LockActivity renders the digit count as text; the app gate
                // dialog exposes it only as a content description.
                compose.waitUntil(timeoutMillis = 15_000) {
                    compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithContentDescription(expected).fetchSemanticsNodes().isNotEmpty()
                }
                android.util.Log.i("ForegroundProtectionTest", "Verified keypad length ${index + 1}")
            }
        }
    }

    @Test fun realForegroundPromptRejectsWrongPinAndRelocksAfterSwitch() = runBlocking {
        // This scenario manipulates only a disposable emulator with the dedicated fixture installed.
        assertTrue("Use a disposable emulator", Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.contains("sdk"))
        assertNotNull("Install the dedicated test fixture first", context.packageManager.getLaunchIntentForPackage(fixture))
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val db = AppDatabase.getDatabase(context)
        val repository = PrivacyRepository(db, context)
        val previous = repository.getConfigDirect()
        assertTrue("Use a fresh test installation", previous.hashedPin.isEmpty())
        val serviceWasEnabled = SecurityUtils.isAccessibilityServiceEnabled(context)
        assertFalse("Use a fresh emulator permission state", serviceWasEnabled)
        var failure: Throwable? = null
        var profileId: Long? = null
        try {
            assertTrue(repository.changePrimaryPin("", "246810"))
            repository.updateConfig { it.copy(autoLockTimeoutSeconds = 0, randomizeKeypad = false, biometricsEnabled = false) }
            repository.syncInstalledApps(context)
            assertTrue(AppLockManager.canProtect(context, fixture))
            repository.toggleAppLock(fixture, true)
            assertTrue(db.lockedAppDao().isEffectivelyLocked(fixture))
            changeServiceThroughSettings(true)
            launchFixture()
            val prompt = context.getString(R.string.auth_app_locked, "Protection test fixture")
            awaitRealLock(prompt)
            android.util.Log.i("ForegroundProtectionTest", "Observed actual foreground lock")
            enterPin("111111")
            val denial = context.getString(R.string.auth_denied)
            compose.waitUntil(timeoutMillis = 60_000) { compose.onAllNodesWithText(denial).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(denial).assertIsDisplayed()
            assertTrue(db.timelineEventDao().getAllEventsDirect().any { it.type == "AUTH_FAILURE" && it.appName == "Protection test fixture" })
            android.util.Log.i("ForegroundProtectionTest", "Rejected incorrect PIN and recorded event")
            SystemClock.sleep(1500)
            assertTrue("Lock prompt must preserve the actual protected foreground request", AppLockManager.isForegroundTarget(fixture))
            enterPin("246810")
            awaitFixtureContent()
            android.util.Log.i("ForegroundProtectionTest", "Authenticated and observed fixture")
            shell("input keyevent KEYCODE_HOME")
            eventually("leave fixture") { !AppLockManager.isForegroundTarget(fixture) }
            launchFixture()
            awaitRealLock(prompt)
            android.util.Log.i("ForegroundProtectionTest", "Observed relocking after application switch")
            // Profile-only protection must work even when the global timeout is longer.
            shell("input keyevent KEYCODE_HOME")
            repository.updateConfig { it.copy(autoLockTimeoutSeconds = 300) }
            repository.saveProfile(null, "Emulator fixture profile", setOf(fixture), true)
            val activeProfile = repository.profiles.first().single { it.name == "Emulator fixture profile" }
            profileId = activeProfile.id
            repository.setProfileActive(activeProfile.id, true)
            repository.toggleAppLock(fixture, false)
            assertTrue(db.lockedAppDao().isEffectivelyLocked(fixture))
            assertTrue(db.lockedAppDao().isImmediateProfileLock(fixture))
            launchFixture()
            awaitRealLock(prompt)
            enterPin("246810")
            awaitFixtureContent()
            shell("input keyevent KEYCODE_HOME")
            eventually("leave profile fixture") { !AppLockManager.isForegroundTarget(fixture) }
            launchFixture()
            awaitRealLock(prompt)
            android.util.Log.i("ForegroundProtectionTest", "Observed strict profile relock")

            // Disable the strict profile, then verify the actual supported 15-second
            // timed session expires while the protected fixture stays foreground.
            shell("input keyevent KEYCODE_HOME")
            eventually("leave strict profile prompt") { !AppLockManager.isForegroundTarget(fixture) }
            repository.setProfileActive(activeProfile.id, false)
            repository.toggleAppLock(fixture, true)
            repository.updateConfig { it.copy(autoLockTimeoutSeconds = 15) }
            assertFalse(db.lockedAppDao().isImmediateProfileLock(fixture))
            eventually("timed policy loaded") { AppLockManager.getAutoLockTimeoutSeconds(fixture) == 15 }
            launchFixture()
            awaitRealLock(prompt)
            enterPin("246810")
            awaitFixtureContent()
            awaitRealLock(prompt, 30_000)
            android.util.Log.i("ForegroundProtectionTest", "Observed timed foreground expiration")

            // Use the actual screen-off-only policy, not a simulated broadcast.
            shell("input keyevent KEYCODE_HOME")
            eventually("leave timed prompt") { !AppLockManager.isForegroundTarget(fixture) }
            repository.updateConfig { it.copy(autoLockTimeoutSeconds = -1) }
            eventually("screen-off policy loaded") { AppLockManager.getAutoLockTimeoutSeconds(fixture) == -1 }
            launchFixture()
            awaitRealLock(prompt)
            enterPin("246810")
            awaitFixtureContent()
            assertTrue(AppLockManager.isPackageTemporarilyUnlocked(fixture))
            val power = checkNotNull(context.getSystemService(PowerManager::class.java))
            val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
            assertFalse("Disposable emulator must have no secure device credential", keyguard.isDeviceSecure)
            shell("input keyevent KEYCODE_SLEEP")
            eventually("actual screen off") { !power.isInteractive }
            eventually("screen-off session cleared") { !AppLockManager.isPackageTemporarilyUnlocked(fixture) }
            shell("input keyevent KEYCODE_WAKEUP")
            eventually("actual screen awake") { power.isInteractive }
            if (keyguard.isKeyguardLocked) shell("input keyevent KEYCODE_MENU")
            eventually("unsecured emulator keyguard dismissed") { !keyguard.isKeyguardLocked }
            launchFixture()
            awaitRealLock(prompt)
            android.util.Log.i("ForegroundProtectionTest", "Observed screen-off relock")

            changeServiceThroughSettings(false)
            assertFalse(AppLockManager.serviceConnected.value)
            assertFalse(AppLockManager.isPackageTemporarilyUnlocked(fixture))
            changeServiceThroughSettings(true)
            launchFixture()
            awaitRealLock(prompt)
            android.util.Log.i("ForegroundProtectionTest", "Observed lock after visible permission restoration")
            changeServiceThroughSettings(false)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            // Restore disposable test state without changing any permission through privileged APIs.
            profileId?.let { repository.deleteProfile(it) }
            repository.toggleAppLock(fixture, false)
            db.securityConfigDao().insertConfig(previous)
            AppLockManager.clearTemporaryUnlocks()
            try {
                if (SecurityUtils.isAccessibilityServiceEnabled(context)) changeServiceThroughSettings(false)
                shell("input keyevent KEYCODE_HOME")
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}
