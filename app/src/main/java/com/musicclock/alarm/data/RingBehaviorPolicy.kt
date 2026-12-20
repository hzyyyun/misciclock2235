package com.musicclock.alarm.data

data class RingBehavior(
    val playSound: Boolean,
    val vibrate: Boolean,
)

object RingBehaviorPolicy {
    fun resolve(
        soundMode: RingSoundMode,
        vibrationEnabled: Boolean,
        headsetConnected: Boolean,
    ): RingBehavior = RingBehavior(
        playSound = when (soundMode) {
            RingSoundMode.DEFAULT -> true
            RingSoundMode.HEADSET_ONLY -> headsetConnected
            RingSoundMode.MUTED -> false
        },
        vibrate = vibrationEnabled,
    )
}
