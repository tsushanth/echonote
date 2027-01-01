package com.kreativekoala.echonote.service

/**
 * Bookkeeping for a service started with startForegroundService, free of Android calls so it can be unit tested
 * (port of ReadAloud's ledger, ListenAI #394, fix h-e3e87c38d9).
 *
 * Every startForegroundService is a promise: the service must reach startForeground before it is stopped, or Android kills
 * the app with ForegroundServiceDidNotStartInTimeException. That holds for each start, also a second one sent while the
 * service is already in the foreground from the first (record, stop, record again, stop again, quickly). So stopService is
 * used only when the service is in the foreground and no start is still on its way; otherwise the service stops itself
 * (stopSelf(startId)) once it has kept the last promise.
 */
internal class ForegroundStartLedger {
    /** The work the service protects (a recording, a transcription run) is going on. */
    var active = false
        private set
    /** The service has called startForeground and was not destroyed since. */
    var inForeground = false
        private set
    /** Starts accepted by Android whose onStartCommand (and its startForeground) has not run yet. */
    var pendingStarts = 0
        private set

    /** The work started; the caller sends startForegroundService next. */
    @Synchronized fun begin() { active = true }

    /** startForegroundService was accepted: the service owes a startForeground call for it. */
    @Synchronized fun startRequested() { pendingStarts++ }

    /** The work ended. True when the caller should stopService now. */
    @Synchronized fun end(): Boolean {
        active = false
        if (!inForeground || pendingStarts > 0) return false
        // Cleared now, not only in onDestroy: new work may start before the old service is destroyed.
        inForeground = false
        return true
    }

    /** onStartCommand for a promised start ran startForeground (or tried to: [allowed] false when it was refused). True: stop the service. */
    @Synchronized fun onStartHandled(allowed: Boolean): Boolean {
        if (pendingStarts > 0) pendingStarts--
        if (allowed) inForeground = true
        return !allowed || !active
    }

    @Synchronized fun onServiceDestroyed() {
        inForeground = false
        pendingStarts = 0
    }
}
