package com.kreativekoala.echonote.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kreativekoala.echonote.MainActivity
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason

class RecordingForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "recording_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.kreativekoala.echonote.STOP_RECORDING"

        fun startIntent(context: Context): Intent =
            Intent(context, RecordingForegroundService::class.java)

        fun stopIntent(context: Context): Intent =
            Intent(context, RecordingForegroundService::class.java).also { it.action = ACTION_STOP }

        /** A recording is going on. The service stops itself on start if this is already false. */
        @Volatile private var active = false
        /** The service has called startForeground, so stopService is safe (before that it crashes the app). */
        @Volatile private var inForeground = false

        /** A refusal by the system (app not allowed to start a foreground service) must not crash a recording that is running. */
        fun start(context: Context) {
            active = true
            ForegroundStart.attempt { ContextCompat.startForegroundService(context, startIntent(context)) }
        }

        /** A service that has not reached startForeground yet is left to stop itself in [onStartCommand]. */
        fun stop(context: Context) {
            active = false
            if (inForeground) {
                // Cleared now, not only in onDestroy: a new recording may start before the old service is destroyed.
                inForeground = false
                context.stopService(startIntent(context))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent is the system restarting a sticky service after it killed the process: the recorder died with the process,
        // so there is nothing to keep in the foreground. Stop instead of showing a notification for a recording that is not running.
        if (intent == null || intent.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val allowed = ForegroundStart.attempt(onRefused = { reportRefused(it) }) {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        if (!allowed) {
            // The recorder keeps running without the service; do not crash the app and do not ask to be restarted.
            stopSelf()
            return START_NOT_STICKY
        }
        inForeground = true
        if (!active) {
            // The recording was stopped before the service got here; the startForeground promise is kept, so stopping is safe now.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Not sticky: the recorder lives in the app process, so a restart after the process was killed has nothing to resume.
        return START_NOT_STICKY
    }

    private fun reportRefused(e: Exception) {
        FailureReporter.failure(ReportFlow.RECORDING_START, e, ReportReason.EXCEPTION, mapOf("stage" to "start"))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        inForeground = false
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.recording_notification_title))
            .setContentText(getString(R.string.recording_notification_text))
            .setSmallIcon(R.drawable.ic_mic_notification)
            .setContentIntent(openIntent)
            .addAction(
                R.drawable.ic_stop_notification,
                getString(R.string.recording_notification_stop),
                stopPendingIntent
            )
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.recording_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.recording_channel_description)
                setSound(null, null)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }
}
