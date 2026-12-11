package com.fiio.m11atmossimple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.util.concurrent.CopyOnWriteArrayList

object AtmosDiagnostics {
    var serviceRunning: Boolean = false
    var surroundEnabled: Boolean = true
    var surroundWidthPercent: Int = 60
    var activeSessions: MutableSet<Int> = linkedSetOf()
    var lastBoundPlayerSession: Int? = null
    var virtualizerSupported: Boolean? = null
    var lastError: String = "None"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        listeners.forEach { it.invoke() }
    }
}

class AtmosService : Service() {

    companion object {
        const val ACTION_START = "com.fiio.m11atmossimple.ACTION_START"
        const val ACTION_UPDATE = "com.fiio.m11atmossimple.ACTION_UPDATE"
        const val ACTION_STOP = "com.fiio.m11atmossimple.ACTION_STOP"
        const val EXTRA_ENABLED = "extra_enabled"
        const val EXTRA_WIDTH = "extra_width"

        private const val CHANNEL_ID = "m11_atmos_simple_channel"
        private const val NOTIFICATION_ID = 701
        private const val EFFECT_PRIORITY = 10000
    }

    private val virtualizers = mutableMapOf<Int, Virtualizer>()
    private var receiverRegistered = false

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            if (sessionId < 0) return

            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    AtmosDiagnostics.lastBoundPlayerSession = sessionId
                    attachVirtualizerToSession(sessionId)
                    applyVirtualizerParameters()
                    updateNotification()
                    AtmosDiagnostics.notifyChanged()
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    releaseSession(sessionId)
                    updateNotification()
                    AtmosDiagnostics.notifyChanged()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        AtmosDiagnostics.serviceRunning = true

        // Attach to Global Output Mix (Session 0)
        attachVirtualizerToSession(0)
        applyVirtualizerParameters()

        // Listen for third-party media players (FiiO Music, Poweramp, Spotify, etc.)
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(sessionReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(sessionReceiver, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            AtmosDiagnostics.lastError = "Receiver registration failed: ${e.message}"
        }

        updateNotification()
        AtmosDiagnostics.notifyChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            if (intent.hasExtra(EXTRA_ENABLED)) {
                AtmosDiagnostics.surroundEnabled = intent.getBooleanExtra(EXTRA_ENABLED, true)
            }
            if (intent.hasExtra(EXTRA_WIDTH)) {
                AtmosDiagnostics.surroundWidthPercent =
                    intent.getIntExtra(EXTRA_WIDTH, 50).coerceIn(0, 100)
            }

            if (intent.action == ACTION_STOP) {
                AtmosDiagnostics.surroundEnabled = false
                applyVirtualizerParameters()
                stopForeground(true)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!virtualizers.containsKey(0)) {
            attachVirtualizerToSession(0)
        }
        applyVirtualizerParameters()
        updateNotification()
        AtmosDiagnostics.notifyChanged()

        return START_STICKY
    }

    private fun attachVirtualizerToSession(sessionId: Int) {
        if (virtualizers.containsKey(sessionId)) return

        val virtualizer: Virtualizer? = try {
            Virtualizer(EFFECT_PRIORITY, sessionId)
        } catch (e: Exception) {
            AtmosDiagnostics.lastError = "Virtualizer init error (session $sessionId): ${e.message}"
            null
        }

        if (virtualizer == null) {
            if (AtmosDiagnostics.virtualizerSupported == null) {
                AtmosDiagnostics.virtualizerSupported = false
            }
            return
        }

        try {
            val supported = virtualizer.strengthSupported
            AtmosDiagnostics.virtualizerSupported = supported
        } catch (e: Exception) {
            AtmosDiagnostics.virtualizerSupported = false
            AtmosDiagnostics.lastError = "strengthSupported check failed: ${e.message}"
        }

        try {
            virtualizer.forceVirtualizationMode(Virtualizer.VIRTUALIZATION_MODE_BINAURAL)
        } catch (_: Exception) {
            // Some Android 7 HALs ignore forceVirtualizationMode; safe to continue
        }

        virtualizers[sessionId] = virtualizer
        AtmosDiagnostics.activeSessions.add(sessionId)
    }

    private fun applyVirtualizerParameters() {
        val enabled = AtmosDiagnostics.surroundEnabled
        val strength: Short = (AtmosDiagnostics.surroundWidthPercent * 10)
            .coerceIn(0, 1000)
            .toShort()

        virtualizers.forEach { (sessionId, virtualizer) ->
            try {
                virtualizer.enabled = enabled
            } catch (e: Exception) {
                AtmosDiagnostics.lastError = "Enable failed (session $sessionId): ${e.message}"
            }

            try {
                if (virtualizer.strengthSupported) {
                    virtualizer.setStrength(strength)
                }
            } catch (e: Exception) {
                AtmosDiagnostics.lastError = "setStrength failed (session $sessionId): ${e.message}"
            }
        }
    }

    private fun releaseSession(sessionId: Int) {
        if (sessionId == 0) return
        val v = virtualizers.remove(sessionId) ?: return
        try {
            v.enabled = false
        } catch (_: Exception) {
        }
        try {
            v.release()
        } catch (_: Exception) {
        }
        AtmosDiagnostics.activeSessions.remove(sessionId)
        if (AtmosDiagnostics.lastBoundPlayerSession == sessionId) {
            AtmosDiagnostics.lastBoundPlayerSession = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "M11 Atmos Simple Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps system-wide Virtualizer active in background"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            pendingFlags
        )

        val statusText = if (AtmosDiagnostics.surroundEnabled) {
            "Surround ON (${AtmosDiagnostics.surroundWidthPercent}%) · Sessions: ${formatSessions()}"
        } else {
            "Surround OFF"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_atmos_notification)
            .setContentTitle("M11 Atmos Simple")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun formatSessions(): String {
        return if (AtmosDiagnostics.activeSessions.isEmpty()) {
            "None"
        } else {
            AtmosDiagnostics.activeSessions.joinToString(", ")
        }
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            AtmosDiagnostics.lastError = "Notification update failed: ${e.message}"
        }
    }

    override fun onDestroy() {
        AtmosDiagnostics.serviceRunning = false
        if (receiverRegistered) {
            try {
                unregisterReceiver(sessionReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }

        virtualizers.values.forEach { virtualizer ->
            try {
                virtualizer.enabled = false
            } catch (_: Exception) {
            }
            try {
                virtualizer.release()
            } catch (_: Exception) {
            }
        }
        virtualizers.clear()
        AtmosDiagnostics.activeSessions.clear()
        AtmosDiagnostics.notifyChanged()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}