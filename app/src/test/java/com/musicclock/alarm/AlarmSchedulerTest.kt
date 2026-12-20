package com.musicclock.alarm

import android.app.AlarmManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.musicclock.alarm.alarm.AlarmScheduler
import com.musicclock.alarm.data.AlarmEntity
import com.musicclock.alarm.data.AppDatabase
import com.musicclock.alarm.data.AppRepository
import com.musicclock.alarm.data.OccurrenceKind
import com.musicclock.alarm.data.OccurrenceState
import com.musicclock.alarm.data.ScheduleType
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlarmSchedulerTest {
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: AppRepository
    private lateinit var scheduler: AlarmScheduler
    private lateinit var alarmManager: AlarmManager
    private val zone = ZoneId.of("UTC")
    private val now = LocalDateTime.of(2026, 11, 24, 7, 0)
        .atZone(zone)
        .toInstant()
        .toEpochMilli()

    @Before
    fun setUp() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AppRepository(
            dao = database.alarmDao(),
            clock = { now },
        )
        scheduler = AlarmScheduler(
            context = context,
            repository = repository,
            clock = { now },
            zoneId = { zone },
        )
        alarmManager = context.getSystemService(AlarmManager::class.java)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun appResumeSkipsStaleAlarmsAndSchedulesOnlyNextWeeklyOccurrence() = runTest {
        val weeklyId = repository.saveAlarm(
            AlarmEntity(
                label = "weekly",
                hour = 6,
                minute = 30,
                scheduleType = ScheduleType.WEEKLY,
                weekdaysMask = 0b1111111,
            ),
        )
        val oneShotId = repository.saveAlarm(
            AlarmEntity(
                label = "one-shot",
                hour = 6,
                minute = 30,
                scheduleType = ScheduleType.ONE_SHOT,
                oneShotAtMillis = now - 30 * 60_000L,
            ),
        )
        val staleWeekly = repository.scheduleOccurrence(weeklyId, now - 30 * 60_000L)
        val staleOneShot = repository.scheduleOccurrence(oneShotId, now - 30 * 60_000L)
        val staleSnooze = repository.scheduleOccurrence(
            alarmId = weeklyId,
            triggerAtMillis = now - 15 * 60_000L,
            kind = OccurrenceKind.SNOOZE,
            parentOccurrenceId = staleWeekly.id,
        )

        scheduler.reconcileStaleOccurrences()

        assertThat(repository.getOccurrence(staleWeekly.id)?.state)
            .isEqualTo(OccurrenceState.MISSED)
        assertThat(repository.getOccurrence(staleOneShot.id)?.state)
            .isEqualTo(OccurrenceState.MISSED)
        assertThat(repository.getOccurrence(staleSnooze.id)?.state)
            .isEqualTo(OccurrenceState.MISSED)
        assertThat(repository.getAlarm(oneShotId)?.enabled).isFalse()

        val nextWeekly = repository.getScheduledOccurrencesForAlarm(weeklyId).single()
        assertThat(nextWeekly.triggerAtMillis).isGreaterThan(now)
        assertThat(shadowOf(alarmManager).scheduledAlarms.map { it.triggerAtMs })
            .containsExactly(nextWeekly.triggerAtMillis)
    }

    @Test
    fun occurrenceWithinResumeGraceIsLeftUntouched() = runTest {
        val weeklyId = repository.saveAlarm(
            AlarmEntity(
                label = "near-due",
                hour = 6,
                minute = 30,
                scheduleType = ScheduleType.WEEKLY,
                weekdaysMask = 0b1111111,
            ),
        )
        val nearDue = repository.scheduleOccurrence(
            alarmId = weeklyId,
            triggerAtMillis = now - AlarmScheduler.STALE_OCCURRENCE_GRACE_MILLIS / 2,
        )

        scheduler.reconcileStaleOccurrences()

        assertThat(repository.getOccurrence(nearDue.id)?.state)
            .isEqualTo(OccurrenceState.SCHEDULED)
        assertThat(shadowOf(alarmManager).scheduledAlarms).isEmpty()
    }

    @Test
    fun fullRescheduleNeverRegistersPastInstances() = runTest {
        val weeklyId = repository.saveAlarm(
            AlarmEntity(
                label = "full-reschedule",
                hour = 6,
                minute = 30,
                scheduleType = ScheduleType.WEEKLY,
                weekdaysMask = 0b1111111,
            ),
        )
        val overdue = repository.scheduleOccurrence(weeklyId, now - 60_000L)
        val overdueSnooze = repository.scheduleOccurrence(
            alarmId = weeklyId,
            triggerAtMillis = now - 30_000L,
            kind = OccurrenceKind.SNOOZE,
            parentOccurrenceId = overdue.id,
        )

        scheduler.rescheduleAll()

        assertThat(repository.getOccurrence(overdue.id)?.state)
            .isEqualTo(OccurrenceState.MISSED)
        assertThat(repository.getOccurrence(overdueSnooze.id)?.state)
            .isEqualTo(OccurrenceState.MISSED)
        assertThat(shadowOf(alarmManager).scheduledAlarms)
            .isNotEmpty()
        assertThat(
            shadowOf(alarmManager).scheduledAlarms.all { it.triggerAtMs > now },
        ).isTrue()
    }
}
