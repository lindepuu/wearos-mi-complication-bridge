package com.lindepuu.mibridge.presentation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.lindepuu.mibridge.manager.BridgeManager
import com.lindepuu.mibridge.service.KeepAliveService

class MainActivity : ComponentActivity() {

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BridgeManager.ACTION_STATUS_CHANGED) {
                BridgeManager.notifyStatusChanged()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // One-time setup: opening the app once after install starts the
        // keep-alive. Everything after this is automatic (boot, rebinds).
        if (BridgeManager.isBridgeEnabled(this)) {
            KeepAliveService.start(this, "app_open")
        }

        setContent {
            val statusVersion by BridgeManager.statusVersion.collectAsState()
            MiBridgeScreen(statusVersion = statusVersion)
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(BridgeManager.ACTION_STATUS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (BridgeManager.isBridgeEnabled(this) && !BridgeManager.getSnapshot(this).bound) {
            KeepAliveService.start(this, "app_open")
        }
        BridgeManager.notifyStatusChanged()
    }

    override fun onStop() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onStop()
    }
}
