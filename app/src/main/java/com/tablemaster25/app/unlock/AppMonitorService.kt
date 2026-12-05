package com.tablemaster25.app.unlock

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.tablemaster25.app.MainActivity
import com.tablemaster25.app.R
import com.tablemaster25.app.TableMasterApp
import kotlinx.coroutines.*

class AppMonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var lastPromptPackage: String = ""
    private var lastPromptTime: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val app = application as TableMasterApp
            scope.launch {
                app.repository.updateSettings { it.copy(appLockEnabled = false) }
                stopSelf()
            }
            return START_NOT_STICKY
        }

        startAsForeground()
        startMonitoringLoop()
        return START_STICKY
    }

    private fun startAsForeground() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Math To Unlock Guard",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Monitors user-selected distracting apps to present a quick multiplication challenge."
        }
        mgr.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, AppMonitorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MATH TO UNLOCK Active")
            .setContentText("Protecting your focus. Tap Stop anytime to disable.")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Disable", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            val app = application as TableMasterApp
            val usageManager = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager

            while (isActive) {
                delay(1200)
                val settings = app.database.userSettingsDao().getSettings()
                if (settings?.appLockEnabled != true) {
                    stopSelf()
                    break
                }
                if (!hasUsageAccessPermission(this@AppMonitorService)) continue

                val fgPkg = queryForegroundPackage(usageManager) ?: continue
                if (isSystemOrEmergencyPackage(fgPkg, packageName)) continue

                val protectedApp = app.database.protectedAppDao().getByPackage(fgPkg)
                if (protectedApp != null && protectedApp.isProtected) {
                    val now = System.currentTimeMillis()
                    val isTemporarilyUnlocked = protectedApp.unlockedUntilMillis > now
                    val debounced = fgPkg == lastPromptPackage && (now - lastPromptTime) < 4000L
                    if (!isTemporarilyUnlocked && !debounced) {
                        lastPromptPackage = fgPkg
                        lastPromptTime = now
                        val challengeIntent = Intent(this@AppMonitorService, MathUnlockChallengeActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            putExtra(MathUnlockChallengeActivity.EXTRA_PKG, protectedApp.packageName)
                            putExtra(MathUnlockChallengeActivity.EXTRA_APP_NAME, protectedApp.appName)
                        }
                        runCatching { startActivity(challengeIntent) }
                    }
                }
            }
        }
    }

    private fun queryForegroundPackage(usm: UsageStatsManager): String? {
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 5000L, now)
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                latestPkg = event.packageName
            }
        }
        return latestPkg
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "tm25_app_monitor"
        const val NOTIF_ID = 2025
        const val ACTION_STOP = "com.tablemaster25.app.STOP_UNLOCK_GUARD"

        private val protectedSystemKeywords = listOf(
            "dialer", "telecom", "phone", "emergency", "settings", "systemui", "permissioncontroller", "launcher"
        )

        fun isSystemOrEmergencyPackage(pkg: String, selfPackage: String): Boolean {
            if (pkg == selfPackage || pkg.startsWith(selfPackage)) return true
            val lower = pkg.lowercase()
            return protectedSystemKeywords.any { lower.contains(it) }
        }

        fun hasUsageAccessPermission(context: Context): Boolean {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun hasOverlayPermission(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
