package com.kreativekoala.echonote.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.kreativekoala.echonote.MainActivity
import com.kreativekoala.echonote.R

/**
 * Transcription notifications (owner-approved 2026-12-25):
 * - while a run goes on: an ongoing "Transcribing…" notice with no body, posted by [TranscribingService] (a foreground service,
 *   so Android keeps the process alive); if the system refuses the service (app already in the background) the same notice is
 *   posted as a plain ongoing one;
 * - when a run finishes while the app is not on screen: "Transcript ready" / "\"{title}\" is transcribed. Tap to read it.",
 *   which opens that recording. Off switch: Settings (SettingsRepository.transcriptReadyNotif).
 * Each shown notice logs notif_shown {kind}; a tap logs notif_opened {kind}. No titles or text are logged.
 */
object TranscriptNotifier {
    const val KIND_READY = "transcript_ready"
    const val KIND_TRANSCRIBING = "transcribing"
    const val EXTRA_NOTIF_KIND = "com.kreativekoala.echonote.NOTIF_KIND"

    private const val CHANNEL_PROGRESS = "transcription_progress"
    private const val CHANNEL_READY = "transcript_ready"
    internal const val ID_PROGRESS = 7101

    /** A run is going on. The service stops itself on start if this is already false (stopService before startForeground crashes). */
    @Volatile internal var active = false
    /** The service has called startForeground and may be stopped with stopService. */
    @Volatile internal var serviceForeground = false
    private const val ID_READY_BASE = 7200

    /** True when the app has a visible screen now (then the player shows the result itself and no notice is needed). */
    fun appInForeground(): Boolean = try {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    } catch (_: Throwable) {
        true
    }

    fun canPost(c: Context): Boolean =
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(c).areNotificationsEnabled()

    private fun ensureChannels(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, c.getString(R.string.playback_transcribing), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_READY, c.getString(R.string.notif_transcript_ready_title), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openIntent(c: Context, recordingId: String?, kind: String, requestCode: Int): PendingIntent {
        val i = Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_NOTIF_KIND, kind)
        if (recordingId != null) i.putExtra(MainActivity.EXTRA_OPEN_RECORDING_ID, recordingId)
        return PendingIntent.getActivity(c, requestCode, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    internal fun progressNotification(c: Context, recordingId: String?): Notification {
        ensureChannels(c)
        return NotificationCompat.Builder(c, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_mic_notification)
            .setContentTitle(c.getString(R.string.playback_transcribing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .setContentIntent(openIntent(c, recordingId, KIND_TRANSCRIBING, ID_PROGRESS))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** A run started: keep the process in the foreground with the ongoing notice. Never throws. */
    fun runStarted(c: Context, recordingId: String) {
        try {
            active = true
            val i = Intent(c, TranscribingService::class.java).putExtra(TranscribingService.EXTRA_RECORDING_ID, recordingId)
            val started = ForegroundStart.attempt { ContextCompat.startForegroundService(c, i) }
            if (!started && canPost(c)) {
                @Suppress("MissingPermission")
                NotificationManagerCompat.from(c).notify(ID_PROGRESS, progressNotification(c, recordingId))
            }
            if (canPost(c)) Funnel.notifShown(KIND_TRANSCRIBING)
        } catch (_: Throwable) { }
    }

    /** No run is left: drop the ongoing notice and the service. Never throws. */
    fun allRunsEnded(c: Context) {
        active = false
        if (serviceForeground) try { c.stopService(Intent(c, TranscribingService::class.java)) } catch (_: Throwable) { }
        try { NotificationManagerCompat.from(c).cancel(ID_PROGRESS) } catch (_: Throwable) { }
    }

    /** A transcript was saved. Posts "Transcript ready" only when the app is not on screen and the switch is on. */
    fun transcriptReady(c: Context, recordingId: String, title: String, switchOn: Boolean) {
        try {
            if (!shouldPostReady(switchOn, appInForeground(), canPost(c))) return
            ensureChannels(c)
            val req = ID_READY_BASE + (recordingId.hashCode() and 0x3FF)
            val n = NotificationCompat.Builder(c, CHANNEL_READY)
                .setSmallIcon(R.drawable.ic_mic_notification)
                .setContentTitle(c.getString(R.string.notif_transcript_ready_title))
                .setContentText(c.getString(R.string.notif_transcript_ready_body, title))
                .setAutoCancel(true)
                .setContentIntent(openIntent(c, recordingId, KIND_READY, req))
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            @Suppress("MissingPermission") // canPost checked above
            NotificationManagerCompat.from(c).notify(req, n)
            Funnel.notifShown(KIND_READY)
        } catch (_: Throwable) { }
    }

    /** Pure rule, unit tested. */
    fun shouldPostReady(switchOn: Boolean, appVisible: Boolean, permitted: Boolean): Boolean = switchOn && !appVisible && permitted

    /** MainActivity: a launch from one of these notices logs notif_opened once. */
    fun onLaunchIntent(intent: Intent?) {
        val kind = intent?.getStringExtra(EXTRA_NOTIF_KIND) ?: return
        intent.removeExtra(EXTRA_NOTIF_KIND)
        if (kind == KIND_READY || kind == KIND_TRANSCRIBING) Funnel.notifOpened(kind)
    }
}

/**
 * Keeps the app process in the foreground while a transcription runs. Type shortService on Android 14+ (no extra permission
 * or Play declaration; the system allows about 3 minutes, after which [onTimeout] leaves the notice as a plain ongoing one and
 * the run goes on as before); on Android 13 and older an ordinary foreground service.
 */
class TranscribingService : Service() {
    companion object { const val EXTRA_RECORDING_ID = "recording_id" }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = TranscriptNotifier.progressNotification(this, intent?.getStringExtra(EXTRA_RECORDING_ID))
        val ok = ForegroundStart.attempt {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(TranscriptNotifier.ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } else {
                startForeground(TranscriptNotifier.ID_PROGRESS, n)
            }
        }
        if (ok) TranscriptNotifier.serviceForeground = true
        if (!ok || !TranscriptNotifier.active) {
            // Refused, or the run already ended before the service got here.
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        TranscriptNotifier.serviceForeground = false
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        // shortService time is up: stop being a foreground service but keep the ongoing notice until the run ends.
        try { stopForeground(STOP_FOREGROUND_DETACH) } catch (_: Throwable) { }
        stopSelf()
    }
}

/** Android 13+ notification permission: asked once, when the first recording stops (not at launch). */
object NotifPermissionAsk {
    private const val PREFS = "notif_permission_ask"
    private const val KEY_ASKED = "asked_at_first_stop"

    fun shouldAsk(c: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false)

    fun markAsked(c: Context) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED, true).apply() }
}
