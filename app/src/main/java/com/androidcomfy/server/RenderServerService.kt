package com.androidcomfy.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class RenderServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var httpServer: LocalHttpServer? = null
    private var snapshotObserverJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var renderWakeLock: PowerManager.WakeLock? = null
    private var activePort: Int = DEFAULT_PORT

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServerRuntime.ensureInitialized(this)
        createNotificationChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        renderWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidComfy::RenderWakeLock").apply {
            setReferenceCounted(false)
        }
        ServerRuntime.wakeLockAcquireCallback = {
            renderWakeLock?.let { wl ->
                if (!wl.isHeld) {
                    wl.acquire(30L * 60L * 1000L)
                }
            }
        }
        ServerRuntime.wakeLockReleaseCallback = {
            renderWakeLock?.let { wl ->
                if (wl.isHeld) {
                    wl.release()
                }
            }
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AndroidComfy::WifiLock").apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServerAndSelf()
            return START_NOT_STICKY
        }

        activePort = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
        val notification = buildNotification(ServerRuntime.queue.snapshot.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (httpServer == null) {
            wifiLock?.let { if (!it.isHeld) it.acquire() }
            val srv = LocalHttpServer(
                queue = ServerRuntime.queue,
                imageStore = ServerRuntime.imageStore,
                telemetryProvider = ServerRuntime.telemetryProvider,
                engine = ServerRuntime.engine,
                port = activePort,
                defaultVaeTilingProvider = { ServerRuntime.defaultVaeTiling.value },
            )
            srv.start()
            httpServer = srv
            ServerRuntime.queue.setServerState(running = true, port = activePort)
            observeSnapshot()
        }

        return START_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (ServerRuntime.isInitialized()) {
            ServerRuntime.engine.onTrimMemory(level)
        }
    }

    override fun onDestroy() {
        stopServerInternal()
        ServerRuntime.wakeLockAcquireCallback = null
        ServerRuntime.wakeLockReleaseCallback = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeSnapshot() {
        snapshotObserverJob?.cancel()
        snapshotObserverJob = serviceScope.launch {
            ServerRuntime.queue.snapshot.collectLatest { snap ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildNotification(snap))
            }
        }
    }

    private fun stopServerAndSelf() {
        stopServerInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopServerInternal() {
        snapshotObserverJob?.cancel()
        snapshotObserverJob = null
        httpServer?.stop()
        httpServer = null
        ServerRuntime.queue.setServerState(running = false, port = activePort)
        wifiLock?.let { if (it.isHeld) it.release() }
        renderWakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AndroidComfy Render Server",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps local HTTP image generation server active in background"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(snap: ServerSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RenderServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val statusText = if (snap.activeJobId != null) {
            val stepText = if (snap.totalSteps > 0) {
                "Pass ${snap.samplePass.coerceAtLeast(1)} — ${snap.completedSteps}/${snap.totalSteps}"
            } else {
                snap.stage ?: "preparing"
            }
            "Rendering ${snap.activeJobId}: $stepText (queued: ${snap.queueDepth})"
        } else {
            "Listening on port $activePort — idle"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AndroidComfy Server")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "androidcomfy_server"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.androidcomfy.server.action.START"
        const val ACTION_STOP = "com.androidcomfy.server.action.STOP"
        const val EXTRA_PORT = "port"
        const val DEFAULT_PORT = 8188

        fun start(context: Context, port: Int = DEFAULT_PORT) {
            val intent = Intent(context, RenderServerService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PORT, port)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RenderServerService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
