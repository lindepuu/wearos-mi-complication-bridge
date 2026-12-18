package com.lindepuu.mibridge.manager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.lindepuu.mibridge.service.KeepAliveService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

/**
 * Small coordinator: user toggle and multi-process-safe status snapshot.
 *
 * State is stored in an atomic properties file under device-protected storage
 * (instead of SharedPreferences, which caches per-process) so the UI process
 * and the lightweight `:keepalive` process always see fresh values—including
 * during Direct Boot (`LOCKED_BOOT_COMPLETED`).
 */
object BridgeManager {

    private const val TAG = "MiBridge"

    const val WATCHFACE_PACKAGE = "com.xiaomi.miwear.watchface"
    const val TRANSMIT_SERVICE_CLASS = "com.xiaomi.miwear.transmit.TransmitRXService"
    const val TRANSMIT_ACTION = "com.xiaomi.miwear.transmit.receive.service"
    const val TRANSMIT_URI = "miwear://transmit/miwear/watchface/cpc"

    const val ACTION_STATUS_CHANGED = "com.lindepuu.mibridge.ACTION_STATUS_CHANGED"
    private const val KEEPALIVE_PROCESS_SUFFIX = ":keepalive"

    private const val LEGACY_PREFS_NAME = "mi_bridge_prefs"
    private const val STATE_FILE_NAME = "bridge_state.properties"

    private const val KEY_ENABLED = "bridge_enabled"
    private const val KEY_SERVICE_RUNNING = "service_running"
    private const val KEY_BOUND = "bound"
    private const val KEY_BINDING = "binding_in_flight"
    private const val KEY_LAST_EVENT_MS = "last_event_ms"
    private const val KEY_LAST_ERROR = "last_error"

    private val fileLock = Any()

    private val _statusVersion = MutableStateFlow(0L)
    val statusVersion: StateFlow<Long> = _statusVersion.asStateFlow()

    fun notifyStatusChanged() {
        _statusVersion.value += 1L
    }

    fun broadcastStatusChanged(context: Context) {
        notifyStatusChanged()
        val intent = Intent(ACTION_STATUS_CHANGED).setPackage(context.packageName)
        context.applicationContext.sendBroadcast(intent)
    }

    // ---------------------------------------------------------------- storage

    private fun stateFile(context: Context): File {
        val storageContext = context.applicationContext.createDeviceProtectedStorageContext()
        return File(storageContext.filesDir, STATE_FILE_NAME)
    }

    private fun loadProperties(context: Context): Properties = synchronized(fileLock) {
        val props = Properties()
        val file = stateFile(context)
        if (file.exists()) {
            try {
                FileInputStream(file).use { props.load(it) }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed reading state file: ${t.message}")
            }
        } else {
            // One-time migration from legacy SharedPreferences toggle if present.
            try {
                val storageContext = context.applicationContext.createDeviceProtectedStorageContext()
                val legacy = storageContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                if (legacy.contains(KEY_ENABLED)) {
                    props.setProperty(KEY_ENABLED, legacy.getBoolean(KEY_ENABLED, true).toString())
                }
            } catch (_: Throwable) {
            }
        }
        props
    }

    private fun updateProperties(context: Context, mutate: (Properties) -> Unit) = synchronized(fileLock) {
        val props = loadProperties(context)
        mutate(props)
        val file = stateFile(context)
        val tmp = File(file.parentFile, "$STATE_FILE_NAME.tmp")
        try {
            FileOutputStream(tmp).use { props.store(it, null) }
            if (!tmp.renameTo(file)) {
                FileOutputStream(file).use { props.store(it, null) }
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed writing state file: ${t.message}")
            tmp.delete()
        }
    }

    fun recordServiceState(
        context: Context,
        running: Boolean,
        connected: Boolean,
        binding: Boolean,
        error: String?
    ) {
        updateProperties(context) { props ->
            props.setProperty(KEY_SERVICE_RUNNING, running.toString())
            props.setProperty(KEY_BOUND, connected.toString())
            props.setProperty(KEY_BINDING, binding.toString())
            props.setProperty(KEY_LAST_EVENT_MS, System.currentTimeMillis().toString())
            if (error != null) {
                props.setProperty(KEY_LAST_ERROR, error)
            } else {
                props.remove(KEY_LAST_ERROR)
            }
        }
        broadcastStatusChanged(context)
    }

    // ---------------------------------------------------------------- toggle

    fun isBridgeEnabled(context: Context): Boolean =
        loadProperties(context).getProperty(KEY_ENABLED)?.toBooleanStrictOrNull() ?: true

    fun setBridgeEnabled(context: Context, enabled: Boolean) {
        updateProperties(context) { props ->
            props.setProperty(KEY_ENABLED, enabled.toString())
            if (!enabled) {
                props.setProperty(KEY_SERVICE_RUNNING, "false")
                props.setProperty(KEY_BOUND, "false")
                props.setProperty(KEY_BINDING, "false")
                props.remove(KEY_LAST_ERROR)
            }
        }
        if (enabled) {
            KeepAliveService.start(context, "toggle_on")
        } else {
            KeepAliveService.stop(context)
        }
        notifyStatusChanged()
    }

    // ---------------------------------------------------------------- status

    fun isPackageInstalled(context: Context, packageName: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Throwable) {
        false
    }

    fun isKeepAliveProcessRunning(context: Context): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val target = "${context.packageName}$KEEPALIVE_PROCESS_SUFFIX"
        am?.runningAppProcesses?.any { it.processName == target } == true
    } catch (_: Throwable) {
        false
    }

    data class BridgeSnapshot(
        val watchfaceInstalled: Boolean,
        val serviceRunning: Boolean,
        val bound: Boolean,
        val bindingInFlight: Boolean,
        val enabled: Boolean,
        val lastEventAtMs: Long,
        val lastError: String?
    )

    fun getSnapshot(context: Context): BridgeSnapshot {
        val props = loadProperties(context)
        val persistedRunning = props.getProperty(KEY_SERVICE_RUNNING)?.toBooleanStrictOrNull() ?: false
        val running = persistedRunning && isKeepAliveProcessRunning(context)
        val enabled = props.getProperty(KEY_ENABLED)?.toBooleanStrictOrNull() ?: true
        val persistedBound = props.getProperty(KEY_BOUND)?.toBooleanStrictOrNull() ?: false
        val persistedBinding = props.getProperty(KEY_BINDING)?.toBooleanStrictOrNull() ?: false
        return BridgeSnapshot(
            watchfaceInstalled = isPackageInstalled(context, WATCHFACE_PACKAGE),
            serviceRunning = running,
            bound = running && persistedBound,
            bindingInFlight = running && persistedBinding,
            enabled = enabled,
            lastEventAtMs = props.getProperty(KEY_LAST_EVENT_MS)?.toLongOrNull() ?: 0L,
            lastError = props.getProperty(KEY_LAST_ERROR)
        )
    }
}
