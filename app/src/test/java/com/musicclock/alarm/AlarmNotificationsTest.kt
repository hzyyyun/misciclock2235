package com.musicclock.alarm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.musicclock.alarm.data.RingPresentationMode
import com.musicclock.alarm.ring.AlarmNotifications
import com.musicclock.alarm.ring.RingUiState
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AlarmNotificationsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notifications = AlarmNotifications(context)

    @Test
    fun bannerModeDoesNotSetFullScreenIntent() {
        val notification = notifications.ringing(state(RingPresentationMode.BANNER))

        assertThat(notification.fullScreenIntent).isNull()
    }

    @Test
    fun fullScreenModeSetsFullScreenIntentWhenPermitted() {
        val notification = notifications.ringing(state(RingPresentationMode.FULL_SCREEN))

        assertThat(notification.fullScreenIntent).isNotNull()
    }

    private fun state(mode: RingPresentationMode) = RingUiState(
        occurrenceId = "occurrence-1",
        alarmId = 1L,
        alarmLabel = "测试闹钟",
        hour = 7,
        minute = 0,
        routeLabel = "未连接耳机",
        audioStatus = "静音模式",
        snoozeEnabled = true,
        presentationMode = mode,
    )
}
