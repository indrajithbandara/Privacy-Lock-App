package com.example.security

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.example.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

object AppLockManager {
    // Keeps track of currently unlocked packages temporarily (while session is alive)
    private val temporarilyUnlockedPackages = mutableSetOf<String>()
    
    // Tracks when each package was last unlocked to enforce timeouts
    private val unlockedTimestamps = mutableMapOf<String, Long>()

    // Quick cache of locked packages to avoid querying DB on every window change event
    private val lockedPackages = mutableSetOf<String>()

    private val _lockedAppsFlow = MutableStateFlow<Set<String>>(emptySet())
    val lockedAppsFlow = _lockedAppsFlow.asStateFlow()
    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected = _serviceConnected.asStateFlow()
    private val _sessionRevision = MutableStateFlow(0L)
    val sessionRevision = _sessionRevision.asStateFlow()

    fun reportServiceConnected(connected: Boolean): Unit = synchronized(foregroundStateLock) {
        _serviceConnected.value = connected
        if (!connected) clearTemporaryUnlocks()
    }

    private var isInitialized = false
    private var autoLockTimeoutSeconds = 0
    @Volatile private var immediateProfilePackages: Set<String> = emptySet()

    @Volatile private var foregroundTarget: String? = null
    @Volatile private var visibleLockPrompt: String? = null
    private val foregroundStateLock = Any()

    fun setForegroundTarget(packageName: String?): Unit = synchronized(foregroundStateLock) {
        val previous = foregroundTarget
        foregroundTarget = packageName
        if (previous != null && previous != packageName && getAutoLockTimeoutSeconds(previous) == 0) {
            lockPackage(previous)
        }
        if (previous != packageName) _sessionRevision.update { it + 1 }
    }

    fun isForegroundTarget(packageName: String): Boolean = foregroundTarget == packageName

    /** The lock activity belongs to this app; its internal window events are not app switches. */
    internal fun reportLockPromptVisible(packageName: String?): Unit = synchronized(foregroundStateLock) {
        visibleLockPrompt = packageName
    }

    internal fun hasVisibleLockPrompt(): Boolean = synchronized(foregroundStateLock) {
        visibleLockPrompt != null
    }

    /**
     * A completed authentication is valid for the still-current request:
     * either the protected package is still the recorded foreground target,
     * or its lock prompt is the one currently visible. The visible prompt
     * is authoritative on its own — transient system windows (biometric
     * UI, keyboard) must not invalidate an authentication the user just
     * completed on that prompt. A prompt for a different package, or no
     * prompt and a different foreground target, remains stale and denied.
     */
    fun grantForegroundSession(packageName: String): Boolean = synchronized(foregroundStateLock) {
        if (!_serviceConnected.value) return@synchronized false
        if (foregroundTarget != packageName && visibleLockPrompt != packageName) {
            return@synchronized false
        }
        foregroundTarget = packageName
        temporarilyUnlockPackage(packageName)
        true
    }

    /**
     * User-launchable apps are protectable whether user-installed or
     * pre-installed system/OEM apps (Samsung Gallery, My Files, ...).
     * See [AppDiscoveryPolicy] for the narrow exclusions.
     */
    fun canProtect(context: Context, packageName: String): Boolean {
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            AppDiscoveryPolicy.isEligible(
                ownPackage = context.packageName,
                packageName = packageName,
                enabled = info.enabled,
                hasLauncherActivity = pm.getLaunchIntentForPackage(packageName) != null,
                isHomeLauncher = pm.queryIntentActivities(home, 0)
                    .any { it.activityInfo.packageName == packageName },
            )
        } catch (_: Exception) { false }
    }

    @Synchronized
    fun init(context: Context) {
        if (isInitialized) return
        val db = AppDatabase.getDatabase(context)
        isInitialized = true
        CoroutineScope(Dispatchers.IO).launch {
            db.lockedAppDao().getEffectiveLocks().collect { apps ->
                val locked = apps.toSet()
                synchronized(lockedPackages) {
                    lockedPackages.clear()
                    lockedPackages.addAll(locked)
                }
                if (_lockedAppsFlow.value != locked) clearTemporaryUnlocks()
                _lockedAppsFlow.value = locked
            }
        }
        CoroutineScope(Dispatchers.IO).launch {
            db.lockedAppDao().getImmediateProfileLocks().collect { packages ->
                val updated = packages.toSet()
                if (immediateProfilePackages != updated) {
                    immediateProfilePackages = updated
                    clearTemporaryUnlocks()
                }
            }
        }
        CoroutineScope(Dispatchers.IO).launch {
            db.securityConfigDao().getConfig().collect { config ->
                if (config != null) {
                    val changed = synchronized(this@AppLockManager) {
                        val changed = autoLockTimeoutSeconds != config.autoLockTimeoutSeconds
                        autoLockTimeoutSeconds = config.autoLockTimeoutSeconds
                        changed
                    }
                    if (changed) clearTemporaryUnlocks()
                }
            }
        }
    }

    fun getAutoLockTimeoutSeconds(packageName: String? = null): Int {
        if (packageName != null && packageName in immediateProfilePackages) return 0
        return synchronized(this) {
            autoLockTimeoutSeconds
        }
    }

    fun isPackageLocked(packageName: String): Boolean {
        return synchronized(lockedPackages) {
            lockedPackages.contains(packageName)
        }
    }

    fun isPackageTemporarilyUnlocked(packageName: String): Boolean {
        return synchronized(temporarilyUnlockedPackages) {
            if (!temporarilyUnlockedPackages.contains(packageName)) return false
            val timeout = getAutoLockTimeoutSeconds(packageName)
            if (timeout > 0) {
                val unlockTime = unlockedTimestamps[packageName] ?: return false
                val elapsed = (android.os.SystemClock.elapsedRealtime() - unlockTime) / 1000
                if (elapsed >= timeout) {
                    temporarilyUnlockedPackages.remove(packageName)
                    unlockedTimestamps.remove(packageName)
                    return false
                }
            }
            return true
        }
    }

    internal fun temporarilyUnlockPackage(packageName: String) {
        synchronized(temporarilyUnlockedPackages) {
            temporarilyUnlockedPackages.add(packageName)
            unlockedTimestamps[packageName] = android.os.SystemClock.elapsedRealtime()
        }
        _sessionRevision.update { it + 1 }
    }

    /** Remaining time for an existing timed session, independent of wall-clock changes. */
    fun remainingSessionMillis(packageName: String): Long? = synchronized(temporarilyUnlockedPackages) {
        val timeout = getAutoLockTimeoutSeconds(packageName)
        if (timeout <= 0 || packageName !in temporarilyUnlockedPackages) return@synchronized null
        val started = unlockedTimestamps[packageName] ?: return@synchronized null
        (timeout * 1000L - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L)
    }

    fun lockPackage(packageName: String) {
        synchronized(temporarilyUnlockedPackages) {
            temporarilyUnlockedPackages.remove(packageName)
            unlockedTimestamps.remove(packageName)
        }
        _sessionRevision.update { it + 1 }
    }

    fun clearTemporaryUnlocks() {
        synchronized(temporarilyUnlockedPackages) {
            temporarilyUnlockedPackages.clear()
            unlockedTimestamps.clear()
        }
        _sessionRevision.update { it + 1 }
    }
}
