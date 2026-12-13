package com.example.security

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.example.LockActivity
import com.example.data.AppDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import android.os.PowerManager

class AppAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Job? = null
    private var sessionObserver: Job? = null
    private var registered = false
    private var lastActivePackage: String? = null

    private fun clearState() {
        pending?.cancel()
        pending = null
        lastActivePackage = null
        AppLockManager.clearTemporaryUnlocks()
        AppLockManager.setForegroundTarget(null)
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) clearState()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        clearState()
        sessionObserver?.cancel()
        sessionObserver = scope.launch {
            AppLockManager.sessionRevision.collectLatest {
                val target = lastActivePackage ?: return@collectLatest
                val remaining = AppLockManager.remainingSessionMillis(target) ?: return@collectLatest
                delay(remaining)
                val interactive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
                if (interactive && lastActivePackage == target && AppLockManager.serviceConnected.value) evaluateForeground(target)
            }
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { AppLockManager.init(applicationContext) }
                AppLockManager.reportServiceConnected(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppLockManager.reportServiceConnected(false)
            }
        }
        if (!registered) {
            ContextCompat.registerReceiver(this, screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val name = event.packageName?.toString() ?: return
        // Our own windows (the lock prompt) and transient system overlays
        // (biometric prompt, permission dialog, keyboard) are not app
        // switches. Treating them as foreground changes overwrote the
        // protected package as the foreground target, so a successful
        // authentication was then rejected as "stale" and the user was
        // sent home instead of into the unlocked app. The window event
        // for the lock prompt can also arrive before onResume() marks it
        // visible, so the class/visibility check alone was not enough.
        if (name == packageName || name in TRANSIENT_OVERLAY_PACKAGES ||
            name == currentInputMethodPackage()) return

        evaluateForeground(name)
    }

    private fun currentInputMethodPackage(): String? =
        android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
        )?.let { android.content.ComponentName.unflattenFromString(it)?.packageName }

    private companion object {
        val TRANSIENT_OVERLAY_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.biometrics.app.setting"
        )
    }

    private fun evaluateForeground(name: String) {
        pending?.cancel()
        val previous = lastActivePackage
        lastActivePackage = name
        AppLockManager.setForegroundTarget(name)
        pending = scope.launch {
            try {
                val db = withContext(Dispatchers.IO) { AppDatabase.getDatabase(applicationContext) }
                val configuration = db.securityConfigDao().getConfigDirect()
                AppLockManager.reportServiceConnected(true)
                if (previous != null && previous != name && (configuration?.autoLockTimeoutSeconds == 0 || db.lockedAppDao().isImmediateProfileLock(previous))) {
                    AppLockManager.lockPackage(previous)
                }
                if (!AppLockManager.canProtect(applicationContext, name)) return@launch
                // Read the current row instead of treating an empty asynchronous cache as authoritative.
                val record = db.lockedAppDao().getApp(name)
                if (record == null && configuration?.lockNewlyInstalledApps == true && configuration.hashedPin.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        com.example.data.PrivacyRepository(db, applicationContext).syncInstalledApps(applicationContext)
                    }
                }
                if (lastActivePackage != name || !db.lockedAppDao().isEffectivelyLocked(name) ||
                    AppLockManager.isPackageTemporarilyUnlocked(name)) return@launch
                startActivity(Intent(this@AppAccessibilityService, LockActivity::class.java).apply {
                    putExtra("TARGET_PACKAGE_NAME", name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Platform or database errors leave protection degraded; do not trap the device owner.
                AppLockManager.reportServiceConnected(false)
            }
        }
    }

    override fun onInterrupt() {
        clearState()
        AppLockManager.reportServiceConnected(false)
    }

    override fun onDestroy() {
        clearState()
        AppLockManager.reportServiceConnected(false)
        scope.cancel()
        if (registered) unregisterReceiver(screenOffReceiver)
        registered = false
        super.onDestroy()
    }
}
