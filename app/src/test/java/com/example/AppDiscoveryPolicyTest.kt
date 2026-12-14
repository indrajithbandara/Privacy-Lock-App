package com.example

import com.example.security.AppDiscoveryPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDiscoveryPolicyTest {
    private fun eligible(pkg: String, enabled: Boolean = true, launcher: Boolean = true, home: Boolean = false) =
        AppDiscoveryPolicy.isEligible("com.example.untouched", pkg, enabled, launcher, home)

    @Test fun samsungPreinstalledAppsAreEligible() {
        assertTrue(eligible("com.sec.android.gallery3d"))
        assertTrue(eligible("com.sec.android.app.myfiles"))
    }

    @Test fun userInstalledAndSideloadedAppsAreEligible() {
        assertTrue(eligible("com.whatsapp"))
        assertTrue(eligible("org.example.sideloaded"))
    }

    @Test fun nonLaunchableBackgroundComponentsExcluded() {
        assertFalse(eligible("com.sec.android.gallery3d", launcher = false))
        assertFalse(eligible("com.android.providers.media", launcher = false))
    }

    @Test fun disabledOwnHomeAndSecurityCriticalExcluded() {
        assertFalse(eligible("com.sec.android.app.myfiles", enabled = false))
        assertFalse(eligible("com.example.untouched"))
        assertFalse(eligible("com.sec.android.app.launcher", home = true))
        assertFalse(eligible("com.android.settings"))
        assertFalse(eligible("com.android.systemui"))
        assertFalse(eligible("com.android.permissioncontroller"))
    }
}
