package com.musicclock.alarm.ring

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import com.musicclock.alarm.MusicClockApplication
import com.musicclock.alarm.alarm.AlarmScheduler
import com.musicclock.alarm.audio.AudioRouteController
import com.musicclock.alarm.audio.BuiltInToneGenerator
import com.musicclock.alarm.audio.HeadsetSafePlayer
import com.musicclock.alarm.audio.PlaybackEvent
import com.musicclock.alarm.audio.VibrationController
import com.musicclock.alarm.data.AlarmEntity
import com.musicclock.alarm.data.AlarmTimingPolicy
import com.musicclock.alarm.data.AppRepository
import com.musicclock.alarm.data.OccurrenceEntity
import com.musicclock.alarm.data.OccurrenceKind
import com.musicclock.alarm.data.OccurrenceState
import com.musicclock.alarm.data.RingBehaviorPolicy
import com.musicclock.alarm.data.RingDurationPolicy
import com.musicclock.alarm.data.RingSoundMode
import com.musicclock.alarm.data.ScheduleType
import com.musicclock.alarm.data.SettingsRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AlarmRingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repository: AppRepository
    private lateinit var scheduler: AlarmScheduler
    private lateinit var settings: SettingsRepository
    private lateinit var notifications: AlarmNotifications
    private lateinit var player: HeadsetSafePlayer
    private lateinit var vibration: VibrationController
    private lateinit var routeController: AudioRouteController
    private var deviceCallback: android.media.AudioDeviceCallback? = null

    private var activeOccurrence: OccurrenceEntity? = null
    private var activeAlarm: AlarmEntity? = null
    private var timeoutJob: Job? = null
    private var fallbackAttempted = false
    private var foregroundStarted = false
    private var soundRequested = false
    private val triggerMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        val container = (application as MusicClockApplication).container
        repository = container.repository
        scheduler = container.alarmScheduler
        settings = container.settings
        notifications = AlarmNotifications(this).also { it.createChannels() }
        player = HeadsetSafePlayer(this)
        vibration = VibrationController(this)
        routeController = AudioRouteController(this)
        deviceCallback = routeController.registerDeviceCallback(mainHandler()) {
            player.verifyRouteAfterDeviceChange()
            serviceScope.launch { reevaluateHeadsetOnlyAudio() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action) {
            ACTION_TRIGGER -> {
                val occurrenceId = intent.getStringExtra(EXTRA_OCCURRENCE_ID)
                if (occurrenceId != null) {
                    serviceScope.launch { processTrigger(occurrenceId) }
                }
            }

            ACTION_DISMISS -> {
                val occurrenceId = intent.getStringExtra(EXTRA_OCCURRENCE_ID)
                serviceScope.launch { dismiss(occurrenceId) }
            }

            ACTION_SNOOZE -> {
                val occurrenceId = intent.getStringExtra(EXTRA_OCCURRENCE_ID)
                serviceScope.launch { snooze(occurrenceId) }
            }

            ACTION_RETRY_AUDIO -> {
                serviceScope.launch {
                    activeOccurrence?.let { occurrence ->
                        activeAlarm?.let { alarm ->
                            startRing(occurrence, alarm, retry = true)
                        }
                    }
                }
            }

            null -> serviceScope.launch { recoverSession() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        timeoutJob?.cancel()
        player.stop()
        vibration.stop()
        soundRequested = false
        deviceCallback?.let { routeController.unregisterDeviceCallback(it) }
        RingSessionStore.update(null)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun processTrigger(occurrenceId: String) = triggerMutex.withLock {
        if (activeOccurrence?.id == occurrenceId) return@withLock
        val occurrenceIdValue = occurrenceId
        val occurrence = repository.getOccurrence(occurrenceIdValue) ?: run {
            stopIfIdle()
            return@withLock
        }
        val now = System.currentTimeMillis()
        if (!AlarmTimingPolicy.isDue(occurrence.triggerAtMillis, now)) {
            Log.w(
                TAG,
                "Ignoring early trigger occurrence=${occurrence.id} " +
                    "triggerAt=${occurrence.triggerAtMillis} now=$now",
            )
            stopIfIdle()
            return@withLock
        }

        val alarm = repository.getAlarm(occurrence.alarmId) ?: run {
            repository.setOccurrenceState(occurrence.id, OccurrenceState.MISSED)
            promoteNext()
            return@withLock
        }

        if (occurrence.state == OccurrenceState.RINGING) {
            startRing(occurrence, alarm)
            return@withLock
        }
        if (occurrence.state != OccurrenceState.SCHEDULED &&
            occurrence.state != OccurrenceState.QUEUED
        ) {
            stopIfIdle()
            return@withLock
        }
        val claimed = repository.claimOccurrence(
            id = occurrence.id,
            requestedDurationMillis = ringDurationFor(alarm),
        ) ?: run {
            stopIfIdle()
            return@withLock
        }
        if (occurrence.state == OccurrenceState.SCHEDULED) {
            advanceRecurringAlarm(alarm, claimed)
        }

        when (claimed.state) {
            OccurrenceState.RINGING -> startRing(claimed, alarm)
            OccurrenceState.QUEUED -> updateQueuedNotification(alarm)
            else -> stopIfIdle()
        }
    }

    private suspend fun recoverSession() = triggerMutex.withLock {
        if (activeOccurrence != null) return@withLock

        val persisted = repository.getRingingOccurrence()
        if (persisted != null) {
            val alarm = repository.getAlarm(persisted.alarmId)
            if (alarm == null) {
                repository.setOccurrenceState(persisted.id, OccurrenceState.MISSED)
            } else {
                startRing(persisted, alarm)
                return@withLock
            }
        }

        val next = claimNextQueuedForRing()
        val alarm = next?.let { repository.getAlarm(it.alarmId) }
        if (next == null || alarm == null) {
            stopIfIdle()
            return@withLock
        }
        startRing(next, alarm)
    }

    private suspend fun advanceRecurringAlarm(alarm: AlarmEntity, occurrence: OccurrenceEntity) {
        if (occurrence.kind != OccurrenceKind.SCHEDULED) return
        when (alarm.scheduleType) {
            ScheduleType.ONE_SHOT -> repository.saveAlarm(alarm.copy(enabled = false))
            ScheduleType.WEEKLY -> scheduler.scheduleNext(alarm)
        }
    }

    private suspend fun startRing(
        occurrence: OccurrenceEntity,
        alarm: AlarmEntity,
        retry: Boolean = false,
        useBuiltIn: Boolean = false,
    ) {
        val timedOccurrence = repository.ensureRingTiming(occurrence)
        if (timedOccurrence == null) {
            finishActive(promoteNext = true)
            return
        }
        val now = System.currentTimeMillis()
        val autoStopAt = timedOccurrence.autoStopAtMillis
            ?: run {
                repository.setOccurrenceState(timedOccurrence.id, OccurrenceState.MISSED)
                finishActive(promoteNext = true)
                return
            }
        if (autoStopAt <= now) {
            expireOccurrence(
                occurrence = timedOccurrence,
                alarm = alarm,
                reason = "deadline elapsed before playback",
            )
            return
        }

        activeOccurrence = timedOccurrence
        activeAlarm = alarm
        timeoutJob?.cancel()
        player.stop()
        vibration.stop()
        if (!retry) fallbackAttempted = false

        val headset = routeController.connectedHeadset()
        val behavior = RingBehaviorPolicy.resolve(
            soundMode = alarm.soundMode,
            vibrationEnabled = alarm.vibrationEnabled,
            headsetConnected = headset != null,
        )
        val routeLabel = headset?.productName?.toString()?.ifBlank { "已连接耳机" } ?: "未连接耳机"
        val audioStatus = initialAudioStatus(alarm, headset != null)
        RingSessionStore.update(
            RingUiState(
                occurrenceId = timedOccurrence.id,
                alarmId = alarm.id,
                alarmLabel = alarm.label,
                hour = alarm.hour,
                minute = alarm.minute,
                routeLabel = routeLabel,
                audioStatus = audioStatus,
                snoozeEnabled = alarm.snoozeEnabled,
                presentationMode = alarm.presentationMode,
            ),
        )
        publishRingingNotification()

        soundRequested = behavior.playSound
        if (behavior.vibrate) vibration.startAlarmPattern()

        if (behavior.playSound) {
            serviceScope.launch {
                val maxVolume = settings.maxVolumePercent.first() / 100f
                if (activeOccurrence?.id != timedOccurrence.id) return@launch
                val playbackHeadset = routeController.connectedHeadset()
                val playbackBehavior = RingBehaviorPolicy.resolve(
                    soundMode = alarm.soundMode,
                    vibrationEnabled = alarm.vibrationEnabled,
                    headsetConnected = playbackHeadset != null,
                )
                if (!playbackBehavior.playSound) {
                    soundRequested = false
                    updateHeadsetFallbackStatus(alarm, playbackHeadset != null)
                    return@launch
                }
                val soundFile = resolveSoundFile(alarm, useBuiltIn)
                if (soundFile == null) {
                    onDecodeFailure("铃声文件不存在或无法读取")
                    return@launch
                }
                if (activeOccurrence?.id != timedOccurrence.id) return@launch
                val remaining = (autoStopAt - System.currentTimeMillis()).coerceAtLeast(0L)
                player.play(
                    file = soundFile,
                    headset = playbackHeadset,
                    maxGain = maxVolume,
                    maxDurationMillis = remaining,
                ) { event ->
                    onPlaybackEvent(event, alarm, timedOccurrence.id)
                }
            }
        }

        timeoutJob = serviceScope.launch {
            val remaining = (autoStopAt - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(remaining)
            if (activeOccurrence?.id == timedOccurrence.id) {
                expireOccurrence(
                    occurrence = timedOccurrence,
                    alarm = alarm,
                    reason = "watchdog deadline reached",
                )
            }
        }
        Log.i(
            TAG,
            "Ring started occurrence=${timedOccurrence.id} startedAt=${timedOccurrence.ringStartedAtMillis} " +
                "autoStopAt=$autoStopAt remainingMillis=${autoStopAt - now}",
        )
    }

    private suspend fun ringDurationFor(alarm: AlarmEntity): Long {
        val ringtoneDuration = alarm.ringtoneId
            ?.let { repository.getRingtone(it)?.durationMs }
            ?: 0L
        return RingDurationPolicy.effectiveDurationMillis(alarm, ringtoneDuration)
    }

    private fun initialAudioStatus(alarm: AlarmEntity, headsetConnected: Boolean): String =
        when (alarm.soundMode) {
            RingSoundMode.DEFAULT -> if (headsetConnected) {
                "正在确认耳机路由，暂时静音"
            } else {
                "使用系统默认闹铃输出"
            }

            RingSoundMode.HEADSET_ONLY -> if (headsetConnected) {
                "正在确认耳机路由，暂时静音"
            } else if (alarm.vibrationEnabled) {
                "未连接耳机，当前仅震动"
            } else {
                "未连接耳机，当前静音"
            }

            RingSoundMode.MUTED -> if (alarm.vibrationEnabled) {
                "静音模式，震动已开启"
            } else {
                "静音模式"
            }
        }

    private fun updateHeadsetFallbackStatus(alarm: AlarmEntity, headsetConnected: Boolean) {
        val headset = routeController.connectedHeadset()
        RingSessionStore.patch {
            it.copy(
                routeLabel = headset?.productName?.toString()?.ifBlank { "已连接耳机" }
                    ?: "未连接耳机",
                audioStatus = initialAudioStatus(alarm, headsetConnected),
                routeFailed = false,
            )
        }
        publishRingingNotification()
    }

    private suspend fun reevaluateHeadsetOnlyAudio() {
        val occurrence = activeOccurrence ?: return
        val alarm = activeAlarm ?: return
        if (alarm.soundMode != RingSoundMode.HEADSET_ONLY) return

        val headset = routeController.connectedHeadset()
        if (headset == null) {
            if (soundRequested) {
                soundRequested = false
                player.stop()
            }
            updateHeadsetFallbackStatus(alarm, headsetConnected = false)
        } else if (!soundRequested) {
            startRing(occurrence, alarm, retry = true)
        }
    }

    private suspend fun resolveSoundFile(alarm: AlarmEntity, useBuiltIn: Boolean): File? {
        if (!useBuiltIn && alarm.ringtoneId != null) {
            val ringtone = repository.getRingtone(alarm.ringtoneId)
            val file = ringtone?.privatePath?.let(::File)
            if (file != null && file.isFile && file.length() > 0L) return file
            return null
        }
        return runCatching { BuiltInToneGenerator.ensure(this) }.getOrNull()
    }

    private fun onPlaybackEvent(
        event: PlaybackEvent,
        alarm: AlarmEntity,
        occurrenceId: String,
    ) {
        when (event) {
            is PlaybackEvent.Started -> {
                soundRequested = true
                RingSessionStore.patch {
                    it.copy(
                        audioStatus = if (event.routedToHeadset) "正在耳机中播放" else "正在通过系统默认输出播放",
                        routeFailed = false,
                    )
                }
                publishRingingNotification()
            }

            is PlaybackEvent.RouteRejected,
            is PlaybackEvent.Disconnected,
            is PlaybackEvent.Interrupted,
            -> {
                soundRequested = false
                val message = when (event) {
                    is PlaybackEvent.RouteRejected -> event.reason
                    is PlaybackEvent.Disconnected -> event.reason
                    is PlaybackEvent.Interrupted -> event.reason
                    else -> "播放已暂停"
                }
                RingSessionStore.patch {
                    it.copy(
                        audioStatus = if (alarm.vibrationEnabled) {
                            "$message，震动继续"
                        } else {
                            "$message，当前未开启震动"
                        },
                        routeFailed = true,
                    )
                }
                publishRingingNotification()
            }

            is PlaybackEvent.DecodeError -> onDecodeFailure(event.message)

            is PlaybackEvent.TimedOut -> {
                serviceScope.launch {
                    val occurrence = repository.getOccurrence(occurrenceId) ?: return@launch
                    expireOccurrence(
                        occurrence = occurrence,
                        alarm = alarm,
                        reason = event.reason,
                    )
                }
            }
        }
    }

    private suspend fun expireOccurrence(
        occurrence: OccurrenceEntity,
        alarm: AlarmEntity,
        reason: String,
    ) {
        if (activeOccurrence?.id != occurrence.id && occurrence.state != OccurrenceState.RINGING) {
            return
        }
        Log.w(TAG, "Ring expired occurrence=${occurrence.id} reason=$reason")
        player.stop()
        vibration.stop()
        repository.setOccurrenceState(occurrence.id, OccurrenceState.MISSED)
        RingSessionStore.patch { it.copy(audioStatus = "已自动静音", autoStopped = true) }
        notifications.notifyStatus(
            "闹钟已自动静音",
            "${alarm.label.ifBlank { "闹钟" }}已达到本次响铃上限，请检查是否错过。",
        )
        finishActive(promoteNext = true)
    }

    private fun onDecodeFailure(message: String) {
        val alarm = activeAlarm ?: return
        if (!fallbackAttempted && alarm.ringtoneId != null) {
            fallbackAttempted = true
            RingSessionStore.patch {
                it.copy(
                    audioStatus = "$message，已改用内置提示音",
                    routeFailed = true,
                )
            }
            player.stop()
            serviceScope.launch {
                val fallbackOccurrenceId = activeOccurrence?.id ?: return@launch
                val maxVolume = settings.maxVolumePercent.first() / 100f
                if (activeOccurrence?.id != fallbackOccurrenceId) return@launch
                val fallback = resolveSoundFile(alarm, useBuiltIn = true) ?: return@launch
                val fallbackHeadset = routeController.connectedHeadset()
                if (alarm.soundMode == RingSoundMode.HEADSET_ONLY && fallbackHeadset == null) {
                    soundRequested = false
                    updateHeadsetFallbackStatus(alarm, headsetConnected = false)
                    return@launch
                }
                val deadline = activeOccurrence?.autoStopAtMillis ?: return@launch
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                if (remaining == 0L) return@launch
                player.play(
                    file = fallback,
                    headset = fallbackHeadset,
                    maxGain = maxVolume,
                    maxDurationMillis = remaining,
                ) { event ->
                    onPlaybackEvent(event, alarm, fallbackOccurrenceId)
                }
            }
        } else {
            soundRequested = false
            RingSessionStore.patch {
                it.copy(
                    audioStatus = if (alarm.vibrationEnabled) {
                        "$message，请检查铃声；震动继续"
                    } else {
                        "$message，请检查铃声"
                    },
                    routeFailed = true,
                )
            }
            notifications.notifyStatus(
                "铃声不可用",
                "请在“${alarm.label.ifBlank { "闹钟" }}”中重新选择本地铃声。",
                activeOccurrence?.id,
            )
            publishRingingNotification()
        }
    }

    private suspend fun snooze(occurrenceId: String?) = triggerMutex.withLock {
        val occurrence = activeOccurrence
        if (occurrence == null || occurrence.id != occurrenceId) return@withLock
        val alarm = activeAlarm ?: return@withLock
        if (!alarm.snoozeEnabled) return@withLock

        player.stop()
        vibration.stop()
        repository.dismissQueuedForAlarm(alarm.id)
        repository.setOccurrenceState(occurrence.id, OccurrenceState.SNOOZED)
        scheduler.scheduleSnooze(
            alarmId = occurrence.alarmId,
            triggerAtMillis = System.currentTimeMillis() + SNOOZE_MILLIS,
            parentOccurrenceId = occurrence.id,
        )
        finishActive(promoteNext = true)
    }

    private suspend fun dismiss(occurrenceId: String?) = triggerMutex.withLock {
        val current = activeOccurrence
        val target = occurrenceId?.let { repository.getOccurrence(it) }
        if (current == null) {
            if (target != null) {
                if (target.state == OccurrenceState.RINGING) {
                    repository.dismissOccurrenceAndQueuedForAlarm(target.id, target.alarmId)
                } else {
                    repository.setOccurrenceState(target.id, OccurrenceState.DISMISSED)
                }
            }
            notifications.cancelStatus()
            stopIfIdle()
            return@withLock
        }

        val dismissesCurrent = occurrenceId == null ||
            occurrenceId == current.id ||
            target?.state == OccurrenceState.RINGING
        if (dismissesCurrent) {
            player.stop()
            vibration.stop()
            repository.dismissOccurrenceAndQueuedForAlarm(current.id, current.alarmId)
            notifications.cancelStatus()
            Log.i(TAG, "Ring dismissed occurrence=${current.id}")
            finishActive(promoteNext = true)
        } else if (target?.state == OccurrenceState.QUEUED ||
            target?.state == OccurrenceState.SCHEDULED
        ) {
            repository.setOccurrenceState(target.id, OccurrenceState.DISMISSED)
        }
    }

    private suspend fun claimNextQueuedForRing(): OccurrenceEntity? {
        while (true) {
            val occurrence = repository.getNextQueuedOccurrence() ?: return null
            val alarm = repository.getAlarm(occurrence.alarmId)
            if (alarm == null) {
                repository.setOccurrenceState(occurrence.id, OccurrenceState.MISSED)
                continue
            }
            return repository.claimOccurrence(
                id = occurrence.id,
                requestedDurationMillis = ringDurationFor(alarm),
            )?.takeIf { it.state == OccurrenceState.RINGING }
        }
    }

    private fun finishActive(promoteNext: Boolean) {
        timeoutJob?.cancel()
        timeoutJob = null
        player.stop()
        vibration.stop()
        soundRequested = false
        activeOccurrence = null
        activeAlarm = null
        RingSessionStore.update(null)

        if (!promoteNext) {
            stopIfIdle()
            return
        }
        serviceScope.launch {
            val next = claimNextQueuedForRing()
            if (next == null) {
                stopIfIdle()
                return@launch
            }
            val alarm = repository.getAlarm(next.alarmId)
            if (alarm == null) {
                repository.setOccurrenceState(next.id, OccurrenceState.MISSED)
                finishActive(promoteNext = true)
            } else {
                startRing(next, alarm)
            }
        }
    }

    private fun promoteNext() {
        finishActive(promoteNext = true)
    }

    private fun stopIfIdle() {
        if (activeOccurrence == null) {
            player.stop()
            vibration.stop()
            soundRequested = false
            RingSessionStore.update(null)
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            stopSelf()
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        val notification = notifications.placeholder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                AlarmNotifications.PLACEHOLDER_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(AlarmNotifications.PLACEHOLDER_NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun publishRingingNotification() {
        val state = RingSessionStore.state.value ?: return
        val notification = notifications.ringing(state)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                AlarmNotifications.RING_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(AlarmNotifications.RING_NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun updateQueuedNotification(alarm: AlarmEntity) {
        notifications.notifyStatus(
            "另一个闹钟正在等待",
            "${alarm.label.ifBlank { "闹钟" }}将在当前闹钟处理后提醒。",
        )
    }

    private fun mainHandler() = android.os.Handler(android.os.Looper.getMainLooper())

    companion object {
        const val ACTION_TRIGGER = "com.musicclock.alarm.action.TRIGGER"
        const val ACTION_SNOOZE = "com.musicclock.alarm.action.SNOOZE"
        const val ACTION_DISMISS = "com.musicclock.alarm.action.DISMISS"
        const val ACTION_RETRY_AUDIO = "com.musicclock.alarm.action.RETRY_AUDIO"
        const val EXTRA_OCCURRENCE_ID = "occurrence_id"

        const val SNOOZE_MILLIS = 5 * 60 * 1000L
        private const val TAG = "AlarmRingService"

        fun triggerIntent(context: Context, occurrenceId: String): Intent =
            Intent(context, AlarmRingService::class.java).apply {
                action = ACTION_TRIGGER
                putExtra(EXTRA_OCCURRENCE_ID, occurrenceId)
            }

        fun actionIntent(context: Context, action: String, occurrenceId: String): Intent =
            Intent(context, AlarmRingService::class.java).apply {
                this.action = action
                putExtra(EXTRA_OCCURRENCE_ID, occurrenceId)
            }
    }
}
