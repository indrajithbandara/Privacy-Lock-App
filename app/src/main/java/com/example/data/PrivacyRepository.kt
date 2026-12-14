package com.example.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.security.AppLockManager
import com.example.security.AuthenticationGate
import com.example.security.AuthenticationResult
import com.example.security.PinCredentials
import com.example.security.CredentialEnvelope
import com.example.security.SecurityUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import androidx.room.withTransaction

class PrivacyRepository(private val db: AppDatabase, private val context: Context) {

    private val appDao = db.lockedAppDao()
    private val configDao = db.securityConfigDao()
    private val eventDao = db.timelineEventDao()
    private val selfieDao = db.intruderSelfieDao()
    private val retentionPreferences = context.getSharedPreferences("event_retention", Context.MODE_PRIVATE)

    fun eventRetentionLimit(): Int = retentionPreferences.getInt("limit", 0).takeIf { it in setOf(0, 100, 500, 1000) } ?: 0

    suspend fun setEventRetentionLimit(limit: Int) {
        require(limit in setOf(0, 100, 500, 1000))
        withContext(Dispatchers.IO) {
            check(retentionPreferences.edit().putInt("limit", limit).commit())
            if (limit > 0) eventDao.retainNewestEvents(limit)
        }
    }

    val allApps: Flow<List<LockedApp>> = appDao.getAllApps()
    val securityConfig: Flow<SecurityConfig?> = configDao.getConfig()
    val timelineEvents: Flow<List<TimelineEvent>> = eventDao.getEvents()
    val intruderSelfies: Flow<List<IntruderSelfie>> = selfieDao.getSelfies()
    val profiles = db.protectionProfileDao().observeProfiles()
    val profileMembers = db.protectionProfileDao().observeMembers()
    val effectiveLocks = appDao.getEffectiveLocks()

    suspend fun saveProfile(id: Long?, name: String, packages: Set<String>, immediateRelock: Boolean) {
        val normalized = name.trim()
        require(normalized.length in 1..60)
        val eligible = withContext(Dispatchers.IO) { packages.filter { AppLockManager.canProtect(context, it) } }
        require(eligible.size == packages.size)
        db.withTransaction {
            check(configDao.getConfigDirect()?.hashedPin?.isNotEmpty() == true)
            val dao = db.protectionProfileDao()
            val profileId = if (id == null) dao.insert(ProtectionProfile(name = normalized, forceImmediateRelock = immediateRelock)) else {
                checkNotNull(dao.get(id))
                dao.rename(id, normalized)
                dao.setImmediateRelock(id, immediateRelock)
                id
            }
            dao.clearMembers(profileId)
            dao.insertMembers(eligible.map { ProfileApp(profileId, it) })
            logEvent(if (id == null) "PROFILE_CREATED" else "PROFILE_UPDATED", normalized)
        }
        AppLockManager.clearTemporaryUnlocks()
    }

    suspend fun setProfileActive(id: Long, active: Boolean) {
        db.withTransaction {
            check(configDao.getConfigDirect()?.hashedPin?.isNotEmpty() == true)
            val profile = checkNotNull(db.protectionProfileDao().get(id))
            db.protectionProfileDao().setActive(id, active)
            logEvent(if (active) "PROFILE_ACTIVATED" else "PROFILE_DEACTIVATED", profile.name)
        }
        AppLockManager.clearTemporaryUnlocks()
    }

    suspend fun deleteProfile(id: Long) {
        db.withTransaction {
            check(configDao.getConfigDirect()?.hashedPin?.isNotEmpty() == true)
            val profile = checkNotNull(db.protectionProfileDao().get(id))
            db.protectionProfileDao().delete(id)
            logEvent("PROFILE_DELETED", profile.name)
        }
        AppLockManager.clearTemporaryUnlocks()
    }

    suspend fun getApp(packageName: String): LockedApp? = appDao.getApp(packageName)

    suspend fun getConfigDirect(): SecurityConfig {
        configDao.initializeConfig(SecurityConfig())
        return checkNotNull(configDao.getConfigDirect())
    }

    suspend fun updateConfig(transform: (SecurityConfig) -> SecurityConfig) {
        db.withTransaction {
            val current = configDao.getConfigDirect() ?: SecurityConfig()
            configDao.insertConfig(transform(current).copy(hashedPin = current.hashedPin))
        }
    }

    suspend fun changePrimaryPin(currentPin: String, newPin: String): Boolean {
        if (PinCredentials.isWeakPin(newPin)) return false
        val configuration = getConfigDirect()
        val stored = configuration.hashedPin
        if (stored.isNotEmpty()) {
            val result = AuthenticationGate.authenticate(context, configuration.failedAttemptLimit) {
                val decoded = CredentialEnvelope.unwrap(stored) ?: return@authenticate false
                if (!PinCredentials.verify(currentPin, decoded)) return@authenticate false
                val replacement = SecurityUtils.hashPin(newPin)
                configDao.replacePin(stored, replacement) == 1
            }
            if (result.attempted && !result.accepted) logAuthenticationFailure()
            if (result.accepted) AppLockManager.clearTemporaryUnlocks()
            return result.accepted
        }
        val replacement = withContext(Dispatchers.Default) { SecurityUtils.hashPin(newPin) }
        return configDao.replacePin(stored, replacement) == 1
    }

    suspend fun verifyPrimaryPin(pin: String, appName: String? = null): AuthenticationResult {
        val configuration = configDao.getConfigDirect() ?: return AuthenticationResult(false)
        val stored = configuration.hashedPin
        if (stored.isEmpty()) return AuthenticationResult(false)
        val result = AuthenticationGate.authenticate(context, configuration.failedAttemptLimit) {
            val decoded = CredentialEnvelope.unwrap(stored) ?: return@authenticate false
            if (!PinCredentials.verify(pin, decoded)) return@authenticate false
            if ((!CredentialEnvelope.isWrapped(stored) || PinCredentials.isLegacy(decoded)) && !PinCredentials.isWeakPin(pin)) {
                val upgraded = SecurityUtils.hashPin(pin)
                return@authenticate configDao.replacePin(stored, upgraded) == 1
            }
            configDao.getConfigDirect()?.hashedPin == stored
        }
        if (result.attempted && !result.accepted) {
            logAuthenticationFailure(appName)
            if (result.retryAfterSeconds >= 30) {
                logEvent("AUTH_LOCKOUT", "Temporary PIN authentication lockout.", appName)
            }
        }
        return result
    }

    suspend fun toggleAppLock(packageName: String, isLocked: Boolean) {
        if (isLocked && (getConfigDirect().hashedPin.isEmpty() || !AppLockManager.canProtect(context, packageName))) return
        appDao.updateAppLockStatus(packageName, isLocked)
        val app = appDao.getApp(packageName)
        val status = if (isLocked) "locked" else "unlocked"
        logEvent(
            type = "CONFIG",
            description = "Protection preference for '${app?.name ?: packageName}' changed to $status.",
            appName = app?.name
        )
    }

    suspend fun toggleAppFavorite(packageName: String, isFavorite: Boolean) {
        appDao.updateAppFavoriteStatus(packageName, isFavorite)
    }

    suspend fun toggleAppPinned(packageName: String, isPinned: Boolean) {
        appDao.updateAppPinnedStatus(packageName, isPinned)
    }

    suspend fun logEvent(type: String, description: String, appName: String? = null) {
        db.withTransaction {
            eventDao.insertEvent(
                TimelineEvent(
                    type = type,
                    description = description,
                    appName = appName
                )
            )
            val limit = eventRetentionLimit()
            if (limit > 0) eventDao.retainNewestEvents(limit)
        }
    }

    suspend fun logAuthenticationFailure(appName: String? = null) {
        logEvent("AUTH_FAILURE", "Incorrect PIN entered.", appName)
    }

    suspend fun deleteIntruderSelfie(id: Int) {
        selfieDao.deleteSelfie(id)
    }

    suspend fun clearAllTimeline() {
        eventDao.clearAllEvents()
    }

    suspend fun clearAllSelfies() {
        selfieDao.clearAllSelfies()
    }

    private fun getCategoryForApp(appInfo: android.content.pm.ApplicationInfo): String {
        if ((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) {
            return "System"
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return when (appInfo.category) {
                android.content.pm.ApplicationInfo.CATEGORY_SOCIAL -> "Social"
                android.content.pm.ApplicationInfo.CATEGORY_GAME -> "Games"
                android.content.pm.ApplicationInfo.CATEGORY_NEWS -> "News"
                android.content.pm.ApplicationInfo.CATEGORY_MAPS -> "Maps"
                android.content.pm.ApplicationInfo.CATEGORY_IMAGE,
                android.content.pm.ApplicationInfo.CATEGORY_VIDEO,
                android.content.pm.ApplicationInfo.CATEGORY_AUDIO -> "Media"
                android.content.pm.ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Finance"
                else -> "Utilities"
            }
        }
        return "Utilities"
    }

    private fun getFallbackIconName(packageName: String): String {
        return when {
            packageName.contains("whatsapp", ignoreCase = true) -> "whatsapp"
            packageName.contains("discord", ignoreCase = true) -> "discord"
            packageName.contains("gmail", ignoreCase = true) -> "gmail"
            packageName.contains("message", ignoreCase = true) -> "messages"
            packageName.contains("chrome", ignoreCase = true) -> "chrome"
            packageName.contains("pay", ignoreCase = true) || packageName.contains("wallet", ignoreCase = true) -> "google_pay"
            packageName.contains("chase", ignoreCase = true) -> "chase"
            packageName.contains("binance", ignoreCase = true) -> "binance"
            packageName.contains("photo", ignoreCase = true) || packageName.contains("gallery", ignoreCase = true) -> "gallery"
            packageName.contains("setting", ignoreCase = true) -> "settings"
            packageName.contains("play", ignoreCase = true) || packageName.contains("vending", ignoreCase = true) -> "play_store"
            else -> "android"
        }
    }

    suspend fun syncInstalledApps(context: Context) {
        val pm = context.packageManager
        // Discover every user-launchable app: user-installed, pre-installed
        // system/OEM (e.g. Samsung Gallery/My Files), Galaxy Store, Play
        // and sideloaded. The manifest <queries> MAIN/LAUNCHER intent makes
        // these visible under Android 11+ package-visibility rules without
        // QUERY_ALL_PACKAGES. Union the launcher-activity query with the
        // installed-applications list so OEM apps are not missed, then keep
        // only packages that actually have a launcher entry.
        val installedApps = try {
            val byPackage = linkedMapOf<String, android.content.pm.ApplicationInfo>()
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(launcher, 0).forEach { resolveInfo ->
                val info = resolveInfo.activityInfo.applicationInfo
                byPackage[info.packageName] = info
            }
            pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
                .forEach { byPackage.putIfAbsent(it.packageName, it) }
            byPackage.values.filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        } catch (e: Exception) {
            return
        }

        val currentAppsMap = appDao.getAllAppsDirect().associateBy { it.packageName }
        val configuration = configDao.getConfigDirect()
        val autoLock = configuration?.lockNewlyInstalledApps == true && configuration.hashedPin.isNotEmpty()
        val newAppsList = mutableListOf<LockedApp>()

        for (appInfo in installedApps) {
            // Skip our own app package to avoid infinite blocking loops
            if (appInfo.packageName == context.packageName) {
                continue
            }

            val name = appInfo.loadLabel(pm).toString()
            val category = getCategoryForApp(appInfo)

            val existing = currentAppsMap[appInfo.packageName]
            val isLocked = existing?.isLocked ?: (autoLock && AppLockManager.canProtect(context, appInfo.packageName))
            val isFavorite = existing?.isFavorite ?: false
            val isPinned = existing?.isPinned ?: false
            val iconName = existing?.iconName ?: getFallbackIconName(appInfo.packageName)

            newAppsList.add(
                LockedApp(
                    packageName = appInfo.packageName,
                    name = name,
                    category = category,
                    isLocked = isLocked,
                    isFavorite = isFavorite,
                    isPinned = isPinned,
                    iconName = iconName
                )
            )
        }

        db.withTransaction {
            newAppsList.forEach { app ->
                appDao.insertNewApp(app)
                appDao.updateAppMetadata(app.packageName, app.name, app.category, app.iconName)
            }
        }
        val installedPackages = newAppsList.map { it.packageName }.toSet()
        for (existing in currentAppsMap.values) {
            if (existing.name.endsWith(" (Demo)") && existing.packageName !in installedPackages) {
                appDao.deleteApp(existing.packageName)
            }
        }
        // Ordinary refreshes are not security events.
    }

    /**
     * Synchronizes device apps and initializes configuration.
     */
    suspend fun prepopulateIfNeeded(context: Context) {
        // Run full sync with installed apps
        syncInstalledApps(context)

        // Prepopulate default config too
        configDao.initializeConfig(SecurityConfig())
    }
}
