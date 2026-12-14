package com.example.security

/**
 * Which installed packages may be offered for protection.
 *
 * User-launchable system/OEM apps (e.g. Samsung Gallery, My Files) are
 * eligible: being pre-installed (FLAG_SYSTEM) is not a reason to hide an
 * app the user can open from the launcher. Only non-launchable background
 * components, disabled packages, home launchers, this app itself, and a
 * small set of security-critical system packages are excluded — locking
 * Settings/SystemUI/permission UI could trap the user out of the controls
 * needed to manage or disable protection.
 */
object AppDiscoveryPolicy {
    val securityCriticalPackages = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
    )

    fun isEligible(
        ownPackage: String,
        packageName: String,
        enabled: Boolean,
        hasLauncherActivity: Boolean,
        isHomeLauncher: Boolean,
    ): Boolean {
        if (packageName == ownPackage) return false
        if (packageName in securityCriticalPackages) return false
        if (!enabled) return false
        if (!hasLauncherActivity) return false
        if (isHomeLauncher) return false
        return true
    }
}
