package com.musicclock.alarm

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.common.truth.Truth.assertThat
import com.musicclock.alarm.alarm.AlarmScheduler
import com.musicclock.alarm.data.AlarmEntity
import com.musicclock.alarm.data.AppRepository
import com.musicclock.alarm.data.OccurrenceKind
import com.musicclock.alarm.data.OccurrenceState
import com.musicclock.alarm.data.OccurrenceEntity
import com.musicclock.alarm.data.RingSoundMode
import com.musicclock.alarm.data.ScheduleType
import com.musicclock.alarm.ring.AlarmRingService
import com.musicclock.alarm.ring.AlarmNotifications
import com.musicclock.alarm.ring.RingSessionStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlarmServiceInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container
        get() = (context.applicationContext as MusicClockApplication).container
    private val repository: AppRepository
        get() = container.repository
    private val scheduler: AlarmScheduler
        get() = container.alarmScheduler
    private val testAlarmIds = mutableListOf<Long>()

    @After
    fun cleanUp() {
        runBlocking {
            val ringing = repository.getRingingOccurrence()
            if (ringing != null) {
                context.startService(
                    AlarmRingService.actionIntent(context, AlarmRingService.ACTION_DISMISS, ringing.id),
                )
                waitFor { repository.getOccurrence(ringing.id)?.state == OccurrenceState.DISMISSED }
            }
            testAlarmIds.forEach { alarmId ->
                scheduler.cancelAllPending(alarmId)
                repository.deleteAlarm(alarmId)
            }
            context.stopService(Intent(context, AlarmRingService::class.java))
        }
    }

    @Test
    fun snoozeCreatesIndependentFiveMinuteOccurrence() {
        runBlocking {
            val alarm = createAlarm("instrumented-snooze")
            val parent = repository.scheduleOccurrence(alarm.id, System.currentTimeMillis())
            startRing(parent.id)

            waitFor { repository.getRingingOccurrence()?.id == parent.id }
            assertThat(RingSessionStore.state.value?.snoozeEnabled).isTrue()

            val beforeSnooze = System.currentTimeMillis()
            context.startService(
                AlarmRingService.actionIntent(context, AlarmRingService.ACTION_SNOOZE, parent.id),
            )

            waitFor {
                repository.getScheduledSnoozesForAlarm(alarm.id)
                    .any { it.parentOccurrenceId == parent.id }
            }
            assertThat(repository.getOccurrence(parent.id)?.state).isEqualTo(OccurrenceState.SNOOZED)
            val snooze = repository.getScheduledSnoozesForAlarm(alarm.id)
                .first { it.parentOccurrenceId == parent.id }
            assertThat(snooze.kind).isEqualTo(OccurrenceKind.SNOOZE)
            assertThat(snooze.triggerAtMillis - beforeSnooze)
                .isAtLeast(4 * 60 * 1000L + 50 * 1000L)
            assertThat(snooze.triggerAtMillis - beforeSnooze)
                .isAtMost(5 * 60 * 1000L + 10 * 1000L)
        }
    }

    @Test
    fun secondAlarmQueuesAndPromotesAfterDismissal() {
        runBlocking {
            val firstAlarm = createAlarm("instrumented-queue-first")
            val secondAlarm = createAlarm("instrumented-queue-second")
            val first = repository.scheduleOccurrence(
                firstAlarm.id,
                System.currentTimeMillis(),
            )
            val second = repository.scheduleOccurrence(
                secondAlarm.id,
                System.currentTimeMillis(),
            )

            startRing(first.id)
            waitFor { repository.getRingingOccurrence()?.id == first.id }
            startRing(second.id)
            waitFor { repository.getOccurrence(second.id)?.state == OccurrenceState.QUEUED }

            context.startService(
                AlarmRingService.actionIntent(context, AlarmRingService.ACTION_DISMISS, first.id),
            )
            waitFor { repository.getRingingOccurrence()?.id == second.id }
            assertThat(repository.getOccurrence(first.id)?.state).isEqualTo(OccurrenceState.DISMISSED)
            assertThat(repository.getOccurrence(second.id)?.state).isEqualTo(OccurrenceState.RINGING)
        }
    }

    @Test
    fun exactAlarmBroadcastStartsForegroundRingingService() {
        runBlocking {
            grantExactAlarmAppOp()
            waitFor(timeoutMillis = 5_000L) { scheduler.canScheduleExactAlarms() }
            assertThat(scheduler.canScheduleExactAlarms()).isTrue()
            val wantedTriggerAt = System.currentTimeMillis() + 15_000L
            val alarm = createAlarm("instrumented-exact", wantedTriggerAt)
            val occurrence = requireNotNull(scheduler.scheduleNext(alarm))

            waitFor(timeoutMillis = 45_000L) {
                repository.getRingingOccurrence()?.id == occurrence.id
            }
            assertThat(repository.getOccurrence(occurrence.id)?.state)
                .isEqualTo(OccurrenceState.RINGING)
            assertThat(occurrence.triggerAtMillis).isEqualTo(wantedTriggerAt)
        }
    }

    @Test
    fun exactAlarmTriggersWhileScreenIsOff() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        runBlocking {
            grantExactAlarmAppOp()
            waitFor(timeoutMillis = 5_000L) { scheduler.canScheduleExactAlarms() }
            val alarm = createAlarm(
                "instrumented-screen-off",
                System.currentTimeMillis() + 15_000L,
            )
            val occurrence = requireNotNull(scheduler.scheduleNext(alarm))

            device.sleep()
            try {
                waitFor(timeoutMillis = 45_000L) {
                    repository.getRingingOccurrence()?.id == occurrence.id
                }
            } finally {
                device.wakeUp()
                device.pressMenu()
            }
        }
    }

    @Test
    fun dismissStopsPlaybackForegroundServiceAndNotification() {
        runBlocking {
            val beganAt = System.currentTimeMillis()
            val ringing = createPersistedRingingOccurrence(
                beganAt = beganAt,
                autoStopAt = beganAt + 60_000L,
            )
            startRing(ringing.id)
            waitFor { RingSessionStore.state.value?.occurrenceId == ringing.id }

            context.startService(
                AlarmRingService.actionIntent(context, AlarmRingService.ACTION_DISMISS, ringing.id),
            )

            waitFor { repository.getOccurrence(ringing.id)?.state == OccurrenceState.DISMISSED }
            waitFor { RingSessionStore.state.value == null }
            waitFor { !isRingServiceRunning() }
            assertThat(hasRingingNotification()).isFalse()
        }
    }

    @Test
    fun expiredPersistedDeadlineNeverStartsPlayback() {
        runBlocking {
            val now = System.currentTimeMillis()
            val expired = createPersistedRingingOccurrence(
                beganAt = now - 20_000L,
                autoStopAt = now - 1_000L,
            )
            startRing(expired.id)

            waitFor { repository.getOccurrence(expired.id)?.state == OccurrenceState.MISSED }
            waitFor { RingSessionStore.state.value == null }
            waitFor { !isRingServiceRunning() }
            assertThat(hasRingingNotification()).isFalse()
        }
    }

    @Test
    fun futureOccurrenceBroadcastNeverStartsPlayback() {
        runBlocking {
            val alarm = createAlarm(
                "instrumented-future",
                System.currentTimeMillis() + 60 * 60 * 1000L,
            )
            val occurrence = repository.scheduleOccurrence(
                alarmId = alarm.id,
                triggerAtMillis = System.currentTimeMillis() + 60 * 60 * 1000L,
            )

            startRing(occurrence.id)

            delay(500L)
            waitFor { !isRingServiceRunning() }
            assertThat(repository.getOccurrence(occurrence.id)?.state)
                .isEqualTo(OccurrenceState.SCHEDULED)
            assertThat(RingSessionStore.state.value).isNull()
            assertThat(hasRingingNotification()).isFalse()
        }
    }

    @Test
    fun mutedAlarmKeepsSessionWithoutStartingSoundOrVibration() {
        runBlocking {
            val created = createAlarm("instrumented-muted")
            val alarm = created.copy(
                soundMode = RingSoundMode.MUTED,
                vibrationEnabled = false,
            )
            repository.saveAlarm(alarm)
            val occurrence = repository.scheduleOccurrence(
                alarmId = alarm.id,
                triggerAtMillis = System.currentTimeMillis(),
            )

            startRing(occurrence.id)

            waitFor { RingSessionStore.state.value?.occurrenceId == occurrence.id }
            assertThat(RingSessionStore.state.value?.audioStatus).isEqualTo("静音模式")
            assertThat(RingSessionStore.state.value?.routeFailed).isFalse()
        }
    }

    @Test
    fun shortPersistedDeadlineStopsRingAndService() {
        runBlocking {
            val now = System.currentTimeMillis()
            val ringing = createPersistedRingingOccurrence(
                beganAt = now,
                autoStopAt = now + 2_000L,
            )
            startRing(ringing.id)
            waitFor { RingSessionStore.state.value?.occurrenceId == ringing.id }

            waitFor(timeoutMillis = 10_000L) {
                repository.getOccurrence(ringing.id)?.state == OccurrenceState.MISSED
            }
            waitFor { RingSessionStore.state.value == null }
            waitFor { !isRingServiceRunning() }
            assertThat(hasRingingNotification()).isFalse()
        }
    }

    private suspend fun createAlarm(
        labelPrefix: String,
        triggerAtMillis: Long = System.currentTimeMillis() + 60_000L,
    ): AlarmEntity {
        val now = System.currentTimeMillis()
        val alarm = AlarmEntity(
            label = "$labelPrefix-$now",
            hour = 7,
            minute = 0,
            scheduleType = ScheduleType.ONE_SHOT,
            oneShotAtMillis = triggerAtMillis,
            snoozeEnabled = true,
            vibrationEnabled = false,
        )
        val id = repository.saveAlarm(alarm)
        testAlarmIds += id
        return alarm.copy(id = id)
    }

    private suspend fun createPersistedRingingOccurrence(
        beganAt: Long,
        autoStopAt: Long,
    ): OccurrenceEntity {
        val alarm = createAlarm("instrumented-persisted-ring", beganAt)
        val scheduled = repository.scheduleOccurrence(
            alarmId = alarm.id,
            triggerAtMillis = beganAt,
        )
        val ringing = scheduled.copy(
            state = OccurrenceState.RINGING,
            ringStartedAtMillis = beganAt,
            autoStopAtMillis = autoStopAt,
        )
        container.database.alarmDao().upsertOccurrence(ringing)
        return ringing
    }

    private fun startRing(occurrenceId: String) {
        ContextCompat.startForegroundService(
            context,
            AlarmRingService.triggerIntent(context, occurrenceId),
        )
    }

    private fun grantExactAlarmAppOp() {
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(
                "cmd appops set com.musicclock.alarm SCHEDULE_EXACT_ALARM allow",
            )
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    @Suppress("DEPRECATION")
    private fun isRingServiceRunning(): Boolean =
        context.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .any {
                it.service.packageName == context.packageName &&
                    it.service.className == AlarmRingService::class.java.name
            }

    private fun hasRingingNotification(): Boolean =
        context.getSystemService(NotificationManager::class.java)
            .activeNotifications
            .any { it.id == AlarmNotifications.RING_NOTIFICATION_ID }

    private fun waitFor(timeoutMillis: Long = 10_000L, condition: suspend () -> Boolean) {
        runBlocking {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return@runBlocking
                delay(100L)
            }
            check(condition()) { "Timed out waiting for instrumented condition" }
        }
    }
}
