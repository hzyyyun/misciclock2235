package com.musicclock.alarm

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.content.ContextCompat
import com.google.common.truth.Truth.assertThat
import com.musicclock.alarm.data.AlarmEntity
import com.musicclock.alarm.data.OccurrenceKind
import com.musicclock.alarm.data.OccurrenceState
import com.musicclock.alarm.data.RingPresentationMode
import com.musicclock.alarm.data.RingSoundMode
import com.musicclock.alarm.data.ScheduleType
import com.musicclock.alarm.ring.AlarmRingService
import com.musicclock.alarm.ring.RingSessionStore
import com.musicclock.alarm.ui.MainActivity
import com.musicclock.alarm.ui.UiTestTags
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlarmCrudUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository
        get() = (context.applicationContext as MusicClockApplication).container.repository
    private val label = "instrumented-crud-${System.currentTimeMillis()}"

    @After
    fun cleanUp() = runBlocking {
        repository.getRingingOccurrence()?.let { ringing ->
            ContextCompat.startForegroundService(
                context,
                AlarmRingService.actionIntent(
                    context,
                    AlarmRingService.ACTION_DISMISS,
                    ringing.id,
                ),
            )
        }
        repository.getAllAlarms()
            .filter { it.label == label || it.label.startsWith("$label-") }
            .forEach { repository.deleteAlarm(it.id) }
    }

    @Test
    fun createToggleEditAndDeleteAlarm() {
        composeRule.onNodeWithTag(UiTestTags.HOME_ADD_ALARM).performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_LABEL).performTextInput(label)
        composeRule.onNodeWithTag(UiTestTags.EDITOR_TIME).performScrollTo().performClick()
        composeRule.onNodeWithTag(UiTestTags.HOUR_WHEEL).assertIsDisplayed()
        composeRule.onNodeWithTag(UiTestTags.MINUTE_WHEEL).assertIsDisplayed()
        val initialTime = selectedTimeText()
        composeRule.onNodeWithTag(UiTestTags.HOUR_WHEEL)
            .performTouchInput { swipeUp(durationMillis = 500) }
        waitUntil { selectedTimeText() != initialTime }
        composeRule.waitForIdle()
        val selectedHour = selectedTimeText().substringBefore(":").toInt()
        composeRule.onNodeWithTag(UiTestTags.TIME_PICKER_CONFIRM).performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_SAVE).performScrollTo().performClick()

        val alarm = waitForAlarm()
        assertThat(alarm.hour).isEqualTo(selectedHour)
        composeRule.onNodeWithTag(UiTestTags.alarmRow(alarm.id))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(label).assertIsDisplayed()

        composeRule.onNodeWithTag(UiTestTags.alarmSwitch(alarm.id))
            .performScrollTo()
            .performClick()
        waitUntil { runBlocking { repository.getAlarm(alarm.id)?.enabled } == false }

        composeRule.onNodeWithTag(UiTestTags.alarmRow(alarm.id))
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_DELETE).performClick()
        composeRule.onNodeWithText("删除").performClick()
        waitUntil { runBlocking { repository.getAlarm(alarm.id) } == null }
    }

    @Test
    fun ringingControlsOnlyAppearOnMatchingAlarmAndStopTheRing() {
        val ringingAlarm = createAlarm("$label-ring")
        val otherAlarm = createAlarm("$label-other")
        val occurrence = runBlocking {
            repository.scheduleOccurrence(
                alarmId = ringingAlarm.id,
                triggerAtMillis = System.currentTimeMillis(),
            )
        }
        ContextCompat.startForegroundService(
            context,
            AlarmRingService.triggerIntent(context, occurrence.id),
        )
        waitUntil { RingSessionStore.state.value?.occurrenceId == occurrence.id }

        composeRule.onNodeWithTag(UiTestTags.alarmRow(ringingAlarm.id))
            .performScrollTo()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "正在响铃",
                ),
            )
        composeRule.onNodeWithTag(UiTestTags.alarmRow(otherAlarm.id))
            .performScrollTo()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "未响铃",
                ),
            )
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_RING_STOP).assertDoesNotExist()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_TIME).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "未响铃",
            ),
        )
        composeRule.onNodeWithContentDescription("返回").performClick()

        composeRule.onNodeWithTag(UiTestTags.alarmRow(ringingAlarm.id))
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_TIME).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                "正在响铃",
            ),
        )
        composeRule.onNodeWithTag(UiTestTags.EDITOR_RING_SNOOZE).assertIsDisplayed()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_RING_STOP)
            .assertIsDisplayed()
            .performClick()

        waitUntil {
            runBlocking {
                repository.getOccurrence(occurrence.id)?.state == OccurrenceState.DISMISSED
            }
        }
        waitUntil { RingSessionStore.state.value == null }
        composeRule.onNodeWithTag(UiTestTags.EDITOR_RING_STOP).assertDoesNotExist()
    }

    @Test
    fun editorPersistsIndependentSoundAndPresentationModes() {
        composeRule.onNodeWithTag(UiTestTags.HOME_ADD_ALARM).performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_LABEL).performTextInput(label)
        composeRule.onNodeWithTag(UiTestTags.EDITOR_SOUND_HEADSET)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_PRESENTATION_FULL_SCREEN)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_VIBRATION)
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag(UiTestTags.EDITOR_SAVE)
            .performScrollTo()
            .performClick()

        val alarm = waitForAlarm()

        assertThat(alarm.soundMode).isEqualTo(RingSoundMode.HEADSET_ONLY)
        assertThat(alarm.presentationMode).isEqualTo(RingPresentationMode.FULL_SCREEN)
        assertThat(alarm.vibrationEnabled).isFalse()
    }

    @Test
    fun appLaunchDoesNotResumePersistedRingingSession() {
        val alarm = createAlarm("$label-stale")
        val now = System.currentTimeMillis()
        val persistedRinging = runBlocking {
            repository.scheduleOccurrence(
                alarmId = alarm.id,
                triggerAtMillis = now,
            ).copy(
                state = OccurrenceState.RINGING,
                ringStartedAtMillis = now,
                autoStopAtMillis = now + 60_000L,
            )
        }
        runBlocking {
            (context.applicationContext as MusicClockApplication)
                .container.database
                .alarmDao()
                .upsertOccurrence(persistedRinging)
        }

        composeRule.runOnUiThread { composeRule.activity.recreate() }
        Thread.sleep(1_000L)

        assertThat(RingSessionStore.state.value).isNull()
    }

    @Test
    fun reopeningHomeDoesNotReplayMissedAlarms() {
        val now = System.currentTimeMillis()
        val weekly = createAlarm("$label-missed-weekly")
        val oneShot = runBlocking {
            val alarm = AlarmEntity(
                label = "$label-missed-one-shot",
                hour = 6,
                minute = 30,
                scheduleType = ScheduleType.ONE_SHOT,
                oneShotAtMillis = now - 5 * 60_000L,
                vibrationEnabled = false,
            )
            alarm.copy(id = repository.saveAlarm(alarm))
        }
        val weeklyOccurrence = runBlocking {
            repository.scheduleOccurrence(weekly.id, now - 5 * 60_000L)
        }
        val oneShotOccurrence = runBlocking {
            repository.scheduleOccurrence(oneShot.id, now - 5 * 60_000L)
        }
        val snoozeOccurrence = runBlocking {
            repository.scheduleOccurrence(
                alarmId = weekly.id,
                triggerAtMillis = now - 4 * 60_000L,
                kind = OccurrenceKind.SNOOZE,
                parentOccurrenceId = weeklyOccurrence.id,
            )
        }

        composeRule.runOnUiThread { composeRule.activity.recreate() }

        waitUntil {
            runBlocking {
                repository.getOccurrence(weeklyOccurrence.id)?.state == OccurrenceState.MISSED &&
                    repository.getOccurrence(oneShotOccurrence.id)?.state == OccurrenceState.MISSED &&
                    repository.getOccurrence(snoozeOccurrence.id)?.state == OccurrenceState.MISSED
            }
        }
        Thread.sleep(1_000L)

        assertThat(RingSessionStore.state.value).isNull()
        assertThat(runBlocking { repository.getRingingOccurrence() }).isNull()
        assertThat(runBlocking { repository.getAlarm(oneShot.id)?.enabled }).isFalse()
    }

    private fun createAlarm(alarmLabel: String): AlarmEntity = runBlocking {
        val alarm = AlarmEntity(
            label = alarmLabel,
            hour = 7,
            minute = 0,
            scheduleType = ScheduleType.WEEKLY,
            weekdaysMask = 0b1111111,
            snoozeEnabled = true,
            vibrationEnabled = false,
        )
        alarm.copy(id = repository.saveAlarm(alarm))
    }

    private fun waitForAlarm(): AlarmEntity {
        var result: AlarmEntity? = null
        waitUntil {
            result = runBlocking {
                repository.getAllAlarms().firstOrNull { it.label == label }
            }
            result != null
        }
        return requireNotNull(result)
    }

    private fun selectedTimeText(): String =
        composeRule.onNodeWithTag(UiTestTags.TIME_PICKER_VALUE)
            .fetchSemanticsNode()
            .config[SemanticsProperties.Text]
            .joinToString("") { it.text }

    private fun waitUntil(timeoutMillis: Long = 8_000L, condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis, condition)
    }
}
