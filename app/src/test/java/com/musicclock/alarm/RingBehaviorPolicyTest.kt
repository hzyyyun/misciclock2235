package com.musicclock.alarm

import com.google.common.truth.Truth.assertThat
import com.musicclock.alarm.data.RingBehaviorPolicy
import com.musicclock.alarm.data.RingSoundMode
import org.junit.Test

class RingBehaviorPolicyTest {
    @Test
    fun defaultOutputAlwaysAttemptsSoundAndRespectsVibration() {
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.DEFAULT, true, false))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(true, true))
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.DEFAULT, false, true))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(true, false))
    }

    @Test
    fun headsetOnlyUsesSoundOnlyWhenHeadsetIsConnected() {
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.HEADSET_ONLY, false, true))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(true, false))
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.HEADSET_ONLY, true, false))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(false, true))
    }

    @Test
    fun mutedModeNeverRequestsSound() {
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.MUTED, false, true))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(false, false))
        assertThat(RingBehaviorPolicy.resolve(RingSoundMode.MUTED, true, true))
            .isEqualTo(com.musicclock.alarm.data.RingBehavior(false, true))
    }
}
