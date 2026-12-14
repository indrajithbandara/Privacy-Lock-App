package com.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.security.AppLockManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProtectionSessionTest {
    @Test fun staleForegroundAuthenticationCannotGrantSession() {
        val connected = AppLockManager.serviceConnected.value
        AppLockManager.clearTemporaryUnlocks()
        AppLockManager.reportServiceConnected(true)
        try {
            AppLockManager.setForegroundTarget("fixture.first")
            AppLockManager.setForegroundTarget("fixture.second")
            assertFalse(AppLockManager.grantForegroundSession("fixture.first"))
            assertFalse(AppLockManager.isPackageTemporarilyUnlocked("fixture.first"))
            assertTrue(AppLockManager.grantForegroundSession("fixture.second"))
            AppLockManager.reportServiceConnected(false)
            assertFalse(AppLockManager.isPackageTemporarilyUnlocked("fixture.second"))
            assertFalse(AppLockManager.grantForegroundSession("fixture.second"))
        } finally {
            AppLockManager.clearTemporaryUnlocks()
            AppLockManager.setForegroundTarget(null)
            AppLockManager.reportServiceConnected(connected)
        }
    }

    @Test fun visibleLockPromptSurvivesTransientForegroundOverwrite() {
        // Regression: on Samsung devices the lock prompt's own window event
        // (or the biometric system UI) overwrote the foreground target, so
        // correct PIN/fingerprint authentication was rejected as stale and
        // the protected app closed to the home screen instead of unlocking.
        val connected = AppLockManager.serviceConnected.value
        AppLockManager.clearTemporaryUnlocks()
        AppLockManager.reportServiceConnected(true)
        try {
            AppLockManager.setForegroundTarget("fixture.first")
            AppLockManager.reportLockPromptVisible("fixture.first")
            AppLockManager.setForegroundTarget("com.android.systemui")
            assertTrue(AppLockManager.grantForegroundSession("fixture.first"))
            assertTrue(AppLockManager.isPackageTemporarilyUnlocked("fixture.first"))
            assertTrue(AppLockManager.isForegroundTarget("fixture.first"))
            // A different package with no visible prompt is still stale.
            assertFalse(AppLockManager.grantForegroundSession("fixture.second"))
        } finally {
            AppLockManager.reportLockPromptVisible(null)
            AppLockManager.clearTemporaryUnlocks()
            AppLockManager.setForegroundTarget(null)
            AppLockManager.reportServiceConnected(connected)
        }
    }

    @Test fun switchingTargetRevokesImmediateSession() {
        AppLockManager.clearTemporaryUnlocks()
        AppLockManager.setForegroundTarget("fixture.first")
        try {
            AppLockManager.temporarilyUnlockPackage("fixture.first")
            assertTrue(AppLockManager.isPackageTemporarilyUnlocked("fixture.first"))
            AppLockManager.setForegroundTarget("fixture.second")
            assertFalse(AppLockManager.isPackageTemporarilyUnlocked("fixture.first"))
            assertFalse(AppLockManager.isForegroundTarget("fixture.first"))
            assertTrue(AppLockManager.isForegroundTarget("fixture.second"))
        } finally {
            AppLockManager.clearTemporaryUnlocks()
            AppLockManager.setForegroundTarget(null)
        }
    }

    @Test fun sessionResetAndOwnerControlsRemainAccessible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AppLockManager.temporarilyUnlockPackage("fixture.first")
        AppLockManager.clearTemporaryUnlocks()
        assertFalse(AppLockManager.isPackageTemporarilyUnlocked("fixture.first"))
        assertFalse(AppLockManager.canProtect(context, context.packageName))
        assertFalse(AppLockManager.canProtect(context, "com.android.settings"))
        // Pre-installed OEM apps must be protectable when present/launchable.
        for (pkg in listOf("com.sec.android.gallery3d", "com.sec.android.app.myfiles")) {
            if (context.packageManager.getLaunchIntentForPackage(pkg) != null) {
                assertTrue(AppLockManager.canProtect(context, pkg))
            }
        }
    }
}
