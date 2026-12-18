package com.lindepuu.mibridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.lindepuu.mibridge.R
import com.lindepuu.mibridge.manager.BridgeManager
import com.lindepuu.mibridge.presentation.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Foreground service running in its own lightweight `:keepalive` process whose
 * only job is to HOLD a binder connection to Xiaomi's TransmitRXService
 * (`com.xiaomi.miwear.watchface`).
 *
 * Why this works:
 *  - Running in `:keepalive` keeps Compose UI memory out of this process
 *    (~15 MB RSS instead of ~75 MB), drastically reducing LMK kills.
 *  - Our process is foreground (has a notification), so WE are never frozen.
 *  - Android's cached-app freezer will not freeze a process that another,
 *    non-frozen process holds a binding to -> the Xiaomi watch-face process
 *    stays runnable, keeps its MiHealthService subscription, and the ~5s topic
 *    pushes keep refreshing the complications.
 *  - onBindingDied / onServiceDisconnected trigger a re-bind with backoff,
 *    which also re-creates the provider process if it was killed.
 *  - onNullBinding is treated as a HELD connection: TransmitRXService's
 *    onBind() returns null for actions it does not recognize, but the
 *    ServiceConnection stays registered in ActivityManager until we unbind -
 *    and a registered connection keeps the provider out of the freezer.
 *
 * There is deliberately no timer, no polling, and no screen-wake broadcast
 * loop. The binding IS the keep-alive.
 */
class KeepAliveService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** True between bindService() success and onServiceConnected() / onNullBinding(). */
    @Volatile
    private var bindingInFlight = false

    @Volatile
    private var connected = false

    @Volatile
    private var retryCount = 0

    @Volatile
    private var destroyed = false

    private var connection: ServiceConnection? = null
    private var timeoutJob: Job? = null
    private var rebindJob: Job? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "Xiaomi TransmitRXService connected: $name")
            timeoutJob?.cancel()
            connected = true
            bindingInFlight = false
            retryCount = 0
            recordState(connected = true, binding = false, error = null)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The provider process died or was restarted. Re-bind proactively
            // with BIND_AUTO_CREATE to resurrect the process immediately.
            Log.w(TAG, "Xiaomi TransmitRXService disconnected: $name")
            timeoutJob?.cancel()
            connected = false
            bindingInFlight = false
            recordState(connected = false, binding = false, error = "Disconnected; rebinding")
            scheduleRebind(0)
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "Binding died (provider process killed): $name")
            dropConnection()
            recordState(connected = false, binding = false, error = "Binding died; rebinding")
            scheduleRebind(0)
        }

        override fun onNullBinding(name: ComponentName?) {
            // TransmitRXService returned null from onBind(). The connection is
            // still registered in ActivityManager (and still pins the provider
            // out of the freezer) as long as we do NOT unbind - so hold it.
            Log.i(TAG, "Null binding from $name (connection held in ActivityManager)")
            timeoutJob?.cancel()
            connected = true
            bindingInFlight = false
            retryCount = 0
            recordState(connected = true, binding = false, error = null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "KeepAliveService created")
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val source = intent?.getStringExtra(EXTRA_SOURCE) ?: "unknown"
        Log.i(TAG, "onStartCommand (source=$source)")

        if (BridgeManager.isBridgeEnabled(this)) {
            // A manual tap forces a clean re-bind even if we think we are
            // already connected (stale state recovery).
            if (source == "manual") {
                dropConnection()
                retryCount = 0
            }
            scheduleRebind(0, freshUri = (source == "manual"))
        } else {
            Log.i(TAG, "Bridge disabled by user; stopping self")
            stopSelf()
        }
        // If the system kills us, we want to be restarted - the binding dies
        // with us, so this service must come back.
        return START_STICKY
    }

    override fun onDestroy() {
        Log.w(TAG, "KeepAliveService destroyed - dropping Xiaomi binding")
        destroyed = true
        rebindJob?.cancel()
        dropConnection()
        recordState(running = false, connected = false, binding = false, error = null)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------------------------------------------------------------- foreground

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_MIN   // not shown on the watch face
                ).apply {
                    description = getString(R.string.notif_channel_desc)
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
            )
        }

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(getString(R.string.notif_running_title))
            .setContentText(getString(R.string.notif_running_text))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
        }
    }

    // ---------------------------------------------------------------- binding

    private fun scheduleRebind(delayMs: Long, freshUri: Boolean = false) {
        if (destroyed) return
        rebindJob?.cancel()
        rebindJob = serviceScope.launch {
            if (delayMs > 0) delay(delayMs.milliseconds)
            if (destroyed) return@launch
            bindXiaomi(freshUri)
        }
    }

    private fun bindXiaomi(freshUri: Boolean = false) {
        if (!BridgeManager.isBridgeEnabled(this)) return

        if (!isXiaomiWatchfaceInstalled()) {
            Log.w(TAG, "Xiaomi watchface package not installed; will retry later")
            recordState(connected = false, binding = false, error = "Xiaomi watchface not installed")
            scheduleRebind(RETRY_WHEN_MISSING_MS)
            return
        }

        if (bindingInFlight || connected) return

        // Use a fresh query token on manual rebinds / timeout retries so
        // ActivityManager never reuses a stale IntentBindRecord (hasBound=false).
        val uriString = if (freshUri || retryCount > 0) {
            "${BridgeManager.TRANSMIT_URI}?t=${System.currentTimeMillis()}"
        } else {
            BridgeManager.TRANSMIT_URI
        }

        val intent = Intent(BridgeManager.TRANSMIT_ACTION).apply {
            data = uriString.toUri()
            component = ComponentName(
                BridgeManager.WATCHFACE_PACKAGE,
                BridgeManager.TRANSMIT_SERVICE_CLASS
            )
        }

        try {
            dropConnection()   // clear any stale connection object first
            bindingInFlight = true
            connection = conn
            // Keep BIND_IMPORTANT so LMK doesn't kill com.xiaomi.miwear.watchface
            // under memory pressure (a process death drops MiHealthService subscriptions).
            val ok = bindService(
                intent,
                conn,
                BIND_AUTO_CREATE or BIND_IMPORTANT
            )
            if (!ok) {
                Log.e(TAG, "bindService returned false (provider missing or not visible)")
                bindingInFlight = false
                connection = null
                retryCount++
                recordState(connected = false, binding = false, error = "bindService returned false")
                scheduleRebind(backoffMs(), freshUri = true)
            } else {
                Log.i(TAG, "bindService accepted; waiting for callback")
                recordState(connected = false, binding = true, error = null)
                scheduleConnectionTimeout()
            }
        } catch (t: Throwable) {
            bindingInFlight = false
            connection = null
            Log.e(TAG, "bindService threw", t)
            retryCount++
            recordState(connected = false, binding = false, error = "${t.javaClass.simpleName}: ${t.message}")
            scheduleRebind(backoffMs(), freshUri = true)
        }
    }

    private fun backoffMs(): Long = when {
        retryCount <= 1 -> 5_000L
        retryCount <= 3 -> 30_000L
        else -> 5 * 60_000L
    }

    /** If neither onServiceConnected nor onNullBinding arrives within 30s after
     *  bindService(), assume the request stalled and retry with backoff + fresh URI. */
    private fun scheduleConnectionTimeout() {
        timeoutJob?.cancel()
        timeoutJob = serviceScope.launch {
            delay(30.seconds)
            if (destroyed) return@launch
            if (bindingInFlight && !connected) {
                Log.w(TAG, "Connection timeout; rebinding with backoff")
                dropConnection()
                retryCount++
                recordState(connected = false, binding = false, error = "Connection timeout; retrying")
                scheduleRebind(backoffMs(), freshUri = true)
            }
        }
    }

    private fun dropConnection() {
        timeoutJob?.cancel()
        timeoutJob = null
        connection?.let {
            try {
                unbindService(it)
            } catch (_: IllegalArgumentException) {
                // was not bound - fine
            }
        }
        connection = null
        connected = false
        bindingInFlight = false
    }

    // ---------------------------------------------------------------- helpers

    private fun isXiaomiWatchfaceInstalled(): Boolean =
        BridgeManager.isPackageInstalled(this, BridgeManager.WATCHFACE_PACKAGE)

    private fun recordState(
        connected: Boolean,
        binding: Boolean,
        error: String?,
        running: Boolean = !destroyed
    ) {
        BridgeManager.recordServiceState(
            context = this,
            running = running,
            connected = connected,
            binding = binding,
            error = error
        )
    }

    companion object {
        private const val TAG = "MiBridge"
        const val EXTRA_SOURCE = "extra_source"
        const val CHANNEL_ID = "mi_bridge_keepalive"
        const val NOTIFICATION_ID = 1001
        const val RETRY_WHEN_MISSING_MS = 15 * 60_000L

        fun start(context: Context, source: String) {
            val intent = Intent(context, KeepAliveService::class.java)
                .putExtra(EXTRA_SOURCE, source)
            try {
                context.startForegroundService(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "startForegroundService failed (source=$source): ${t.message}")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KeepAliveService::class.java))
        }
    }
}
