package com.kreativekoala.echonote.update

/** Which Play update flow to start. */
enum class UpdateFlow { FLEXIBLE, IMMEDIATE }

/**
 * Pure decision logic for the Google Play in-app update prompt. No Android types, so it runs on the JVM.
 */
object UpdatePromptPolicy {
    const val PLAY_INSTALLER = "com.android.vending"

    /** An update must have been out for this many days (as Play reports it) before we ask. Unknown staleness is allowed. */
    const val MIN_STALENESS_DAYS = 2

    /** The same version code is never prompted twice inside this window. */
    const val REPROMPT_WINDOW_MILLIS = 7L * 24 * 60 * 60 * 1000

    /** Updates at or above this Play priority (0..5, set in the Play Console or API) may use the blocking flow. */
    const val IMMEDIATE_MIN_PRIORITY = 4

    /** The blocking IMMEDIATE flow is off. Flip only with a deliberate product decision. */
    const val IMMEDIATE_ENABLED = false

    /**
     * True when the app should start the update flow now.
     *
     * @param installerIsPlay the installing package is [PLAY_INSTALLER]; in-app updates only exist for Play installs.
     * @param updateAvailable Play reports a newer version.
     * @param flexibleAllowed Play says the flow we are about to start is allowed for this update.
     * @param stalenessDays days since the update reached Play, or null when Play does not say.
     * @param versionCode the available (new) version code.
     * @param lastPromptedVersion the version code we last prompted for, or 0 for never.
     * @param lastPromptedAtMillis when we last prompted, epoch millis (ignored when [lastPromptedVersion] is 0).
     * @param canInterrupt false while a prompt would hurt (recording, playback, first run, consent).
     */
    fun shouldPrompt(
        installerIsPlay: Boolean,
        updateAvailable: Boolean,
        flexibleAllowed: Boolean,
        stalenessDays: Int?,
        versionCode: Int,
        lastPromptedVersion: Int,
        lastPromptedAtMillis: Long,
        nowMillis: Long,
        canInterrupt: Boolean = true,
    ): Boolean {
        if (!installerIsPlay) return false
        if (!updateAvailable || !flexibleAllowed) return false
        if (stalenessDays != null && stalenessDays < MIN_STALENESS_DAYS) return false
        if (lastPromptedVersion == versionCode) {
            val elapsed = nowMillis - lastPromptedAtMillis
            // A clock set back (negative elapsed) must not silence the prompt for good, so only 0 <= elapsed < window blocks.
            if (elapsed in 0 until REPROMPT_WINDOW_MILLIS) return false
        }
        return canInterrupt
    }

    /** IMMEDIATE only for high-priority updates and only while [IMMEDIATE_ENABLED]; everything else is FLEXIBLE. */
    fun chooseFlow(updatePriority: Int, immediateEnabled: Boolean = IMMEDIATE_ENABLED): UpdateFlow =
        if (immediateEnabled && updatePriority >= IMMEDIATE_MIN_PRIORITY) UpdateFlow.IMMEDIATE else UpdateFlow.FLEXIBLE
}
