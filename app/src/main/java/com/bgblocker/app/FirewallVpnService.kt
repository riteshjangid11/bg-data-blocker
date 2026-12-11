package com.bgblocker.app

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.util.concurrent.Executors

class FirewallVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.bgblocker.app.START"
        const val ACTION_STOP = "com.bgblocker.app.STOP"
        const val ACTION_REFRESH = "com.bgblocker.app.REFRESH"
        const val ACTION_STATE_CHANGED = "com.bgblocker.app.STATE_CHANGED"

        private const val CHANNEL_ID = "bg_blocker_channel"
        private const val NOTIF_ID = 1001
        private const val POLL_MS = 1000L

        // Keep core telephony/UI untouched so calls, VoLTE, and lockscreen never break
        private val CORE_SAFE_PACKAGES = setOf(
            "android",
            "com.android.phone",
            "com.android.systemui",
            "com.android.providers.telephony"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var vpnInterface: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private var lastBlockedSet: Set<String> = emptySet()
    private var lastForegroundPkg: String? = null
    private var lastStatusText: String = ""
    private var launcherPackages: Set<String> = emptySet()
    private var isScreenOn = true
    private var isRunning = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Immediately pause blocking when screen turns off so ongoing commands/downloads continue
                    isScreenOn = false
                    handler.removeCallbacks(pollRunnable)
                    pauseFirewallNow("PAUSED • Screen off (BG allowed)")
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    if (isDeviceLocked()) {
                        // Stay paused while on lock screen
                        pauseFirewallNow("PAUSED • Lock screen (BG allowed)")
                    } else {
                        handler.removeCallbacks(pollRunnable)
                        scheduleRuleUpdate(wideScan = true)
                        handler.postDelayed(pollRunnable, POLL_MS)
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    // Unlocked: scan wide window first so the currently open app is detected before blocking
                    isScreenOn = true
                    handler.removeCallbacks(pollRunnable)
                    scheduleRuleUpdate(wideScan = true)
                    handler.postDelayed(pollRunnable, POLL_MS)
                }
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning || !isScreenOn) return
            if (isDeviceLocked()) {
                pauseFirewallNow("PAUSED • Lock screen (BG allowed)")
                return
            }
            scheduleRuleUpdate(wideScan = false)
            handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenOn = pm.isInteractive
        launcherPackages = findLauncherPackages()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFirewall()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                if (isRunning) {
                    launcherPackages = findLauncherPackages()
                    scheduleRuleUpdate(wideScan = false)
                }
                return START_STICKY
            }
            else -> {
                startFirewall()
                return START_STICKY
            }
        }
    }

    private fun startFirewall() {
        isRunning = true
        Prefs.setEnabled(this, true)
        launcherPackages = findLauncherPackages()
        startForegroundCompat("Starting background data blocker...")
        broadcastState("Starting background data blocker...")

        if (!isScreenOn || isDeviceLocked()) {
            pauseFirewallNow("PAUSED • Screen locked (BG allowed)")
        } else {
            scheduleRuleUpdate(wideScan = true)
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, POLL_MS)
        }
    }

    private fun stopFirewall() {
        isRunning = false
        Prefs.setEnabled(this, false)
        Prefs.setLastStatus(this, null)
        handler.removeCallbacks(pollRunnable)
        worker.execute {
            closeVpn()
            lastBlockedSet = emptySet()
            lastStatusText = ""
        }
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun pauseFirewallNow(reason: String) {
        worker.execute {
            if (!isRunning) return@execute
            if (vpnInterface != null || lastBlockedSet.isNotEmpty()) {
                closeVpn()
                lastBlockedSet = emptySet()
            }
            publishStatusIfChanged(reason)
        }
    }

    private fun scheduleRuleUpdate(wideScan: Boolean) {
        worker.execute {
            if (!isRunning) return@execute

            // 1. Pause completely whenever screen is off or locked
            if (!isScreenOn || isDeviceLocked()) {
                if (vpnInterface != null || lastBlockedSet.isNotEmpty()) {
                    closeVpn()
                    lastBlockedSet = emptySet()
                }
                publishStatusIfChanged("PAUSED • Screen locked (BG allowed)")
                return@execute
            }

            // 2. Detect foreground app BEFORE blocking anything
            val activeFg = detectForegroundPackage(wideScan)

            // 3. Pause completely whenever not inside any app (Home screen / System UI / unknown)
            if (activeFg == null || launcherPackages.contains(activeFg) || activeFg == "com.android.systemui") {
                if (vpnInterface != null || lastBlockedSet.isNotEmpty()) {
                    closeVpn()
                    lastBlockedSet = emptySet()
                }
                publishStatusIfChanged("PAUSED • Home screen (BG allowed)")
                return@execute
            }

            // 4. Inside an active app: block every background app except activeFg & allowed list
            val allowedBg = Prefs.getAllowedBgApps(this)
            val includeSystem = Prefs.isIncludeSystem(this)

            val blockedSet = HashSet<String>()
            val installed = getInstalledAppsCompat()

            for (app in installed) {
                val pkg = app.packageName
                if (pkg == packageName || CORE_SAFE_PACKAGES.contains(pkg)) continue
                if (launcherPackages.contains(pkg)) continue

                val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val isLaunchable = packageManager.getLaunchIntentForPackage(pkg) != null

                if (!includeSystem && isSystem && !isUpdatedSystem && !isLaunchable) {
                    continue
                }

                if (allowedBg.contains(pkg)) continue
                if (pkg == activeFg) continue

                blockedSet.add(pkg)
            }

            val label = getAppLabel(activeFg)
            val statusText = "ACTIVE • $label online (${blockedSet.size} blocked)"

            if (blockedSet == lastBlockedSet && (blockedSet.isEmpty() || vpnInterface != null)) {
                publishStatusIfChanged(statusText)
                return@execute
            }

            lastBlockedSet = blockedSet
            rebuildBlackholeVpn(blockedSet)
            publishStatusIfChanged(statusText)
        }
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = pm?.isInteractive ?: isScreenOn
        return !interactive || km.isKeyguardLocked
    }

    private fun findLauncherPackages(): Set<String> {
        val result = HashSet<String>()
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(homeIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(homeIntent, 0)
        }
        for (ri in matches) {
            ri.activityInfo?.packageName?.let { result.add(it) }
        }
        val defaultResolve = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.resolveActivity(homeIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        defaultResolve?.activityInfo?.packageName?.let { result.add(it) }
        return result
    }

    private fun getInstalledAppsCompat(): List<ApplicationInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledApplications(0)
        }
    }

    private fun detectForegroundPackage(wideWindow: Boolean): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return lastForegroundPkg
        val end = System.currentTimeMillis()
        val windowMs = if (wideWindow || lastForegroundPkg == null) 30 * 60 * 1000L else 5_000L
        val start = end - windowMs

        var latestPkg = queryLatestResumedPkg(usm, start, end)
        if (latestPkg == null && !wideWindow && lastForegroundPkg == null) {
            latestPkg = queryLatestResumedPkg(usm, end - 30 * 60 * 1000L, end)
        }

        if (latestPkg != null) {
            lastForegroundPkg = latestPkg
        }
        return lastForegroundPkg
    }

    private fun queryLatestResumedPkg(usm: UsageStatsManager, start: Long, end: Long): String? {
        val events = usm.queryEvents(start, end)
        val event = UsageEvents.Event()
        var latestPkg: String? = null

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val isResumed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                event.eventType == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (isResumed && !event.packageName.isNullOrEmpty()) {
                latestPkg = event.packageName
            }
        }
        return latestPkg
    }

    private fun rebuildBlackholeVpn(blockedPackages: Set<String>) {
        if (blockedPackages.isEmpty()) {
            closeVpn()
            return
        }

        val builder = Builder()
            .setSession("BG Data Blocker")
            .addAddress("10.111.222.1", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:1:fd00:1::1", 128)
            .addRoute("::", 0)
            .setBlocking(true)

        var addedCount = 0
        for (pkg in blockedPackages) {
            try {
                builder.addAllowedApplication(pkg)
                addedCount++
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }

        if (addedCount == 0) {
            closeVpn()
            return
        }

        val newInterface = try {
            builder.establish()
        } catch (_: Exception) {
            null
        } ?: return

        val oldInterface = vpnInterface
        vpnInterface = newInterface
        drainThread?.interrupt()
        try {
            oldInterface?.close()
        } catch (_: Exception) {
        }

        // Lightweight blackhole drainer so TUN buffer never stalls
        drainThread = Thread {
            val buffer = ByteArray(4096)
            try {
                FileInputStream(newInterface.fileDescriptor).use { input ->
                    while (!Thread.currentThread().isInterrupted && isRunning) {
                        if (input.read(buffer) < 0) break
                    }
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun closeVpn() {
        drainThread?.interrupt()
        drainThread = null
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    private fun publishStatusIfChanged(statusText: String) {
        if (statusText == lastStatusText) return
        lastStatusText = statusText
        updateNotification(statusText)
        broadcastState(statusText)
    }

    private fun broadcastState(statusText: String) {
        Prefs.setLastStatus(this, statusText)
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    private fun getAppLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("BG Data Blocker")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Background Data Firewall",
            NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    override fun onRevoke() {
        stopFirewall()
        super.onRevoke()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        handler.removeCallbacks(pollRunnable)
        closeVpn()
        worker.shutdownNow()
        super.onDestroy()
    }
}
