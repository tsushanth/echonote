package com.kreativekoala.echonote.ui.settings

/**
 * The "Transcript ready" switch against the real notification permission (unresponsive-tap audit round 2, 2026-12-29).
 * It used to show On while Android blocked the app's notifications, so turning it on did nothing a person could see.
 */
object NotifSwitch {
    enum class TurnOn { SET, ASK_PERMISSION, OPEN_SETTINGS }

    /** The switch shows On only when the setting is on and Android lets the app post. */
    fun shown(pref: Boolean, canPost: Boolean): Boolean = pref && canPost

    /** The setting is on but Android blocks notifications: say so under the switch, with a settings link. */
    fun blocked(pref: Boolean, canPost: Boolean): Boolean = pref && !canPost

    /** What turning the switch on does. [canAsk]: Android 13+ and the permission dialog may still be shown. */
    fun onTurnOn(canPost: Boolean, canAsk: Boolean): TurnOn = when {
        canPost -> TurnOn.SET
        canAsk -> TurnOn.ASK_PERMISSION
        else -> TurnOn.OPEN_SETTINGS
    }
}
