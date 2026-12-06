package com.oggiju.autodialer

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 포그라운드에서 발신 목록을 하나씩 순서대로 거는 서비스.
 * 알림바에 진행 상태와 일시정지·중지 버튼을 표시한다.
 */
class DialerForegroundService : Service() {

    companion object {
        private const val TAG = "DialerService"

        const val ACTION_START = "com.oggiju.autodialer.action.START"
        const val ACTION_PAUSE = "com.oggiju.autodialer.action.PAUSE"
        const val ACTION_RESUME = "com.oggiju.autodialer.action.RESUME"
        const val ACTION_STOP = "com.oggiju.autodialer.action.STOP"

        private const val NOTIFICATION_ID = Notifications.PROGRESS_ID
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var queueJob: Job? = null
    private val foregroundStarted = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AutoDialManager.init(this)
        Notifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AutoDialManager.init(this)
        when (intent?.action) {
            ACTION_START -> startQueue()
            ACTION_PAUSE -> {
                if (AutoDialManager.running) {
                    AutoDialManager.paused = true
                    AutoDialManager.notifyChanged()
                    updateNotification()
                }
            }
            ACTION_RESUME -> {
                if (AutoDialManager.running) {
                    AutoDialManager.paused = false
                    AutoDialManager.notifyChanged()
                    updateNotification()
                }
            }
            ACTION_STOP -> stopQueue()
            else -> if (AutoDialManager.running) enterForeground() else stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        queueJob?.cancel()
        scope.cancel()
        foregroundStarted.set(false)
        super.onDestroy()
    }

    // ---- 큐 시작/중지 ----
    private fun startQueue() {
        if (AutoDialManager.targets.isEmpty()) {
            Log.w(TAG, "발신 목록이 비어 있어 시작하지 않습니다")
            stopSelf()
            return
        }
        if (AutoDialManager.running) {
            updateNotification()
            return
        }
        enterForeground()
        AutoDialManager.running = true
        AutoDialManager.paused = false
        AutoDialManager.currentIndex = -1
        AutoDialManager.resetStatuses()
        AutoDialManager.notifyChanged()
        updateNotification()

        queueJob?.cancel()
        queueJob = scope.launch { runQueue() }
    }

    private fun stopQueue() {
        Log.i(TAG, "사용자가 자동 발신을 중지했습니다")
        AutoDialManager.running = false
        AutoDialManager.paused = false
        AutoDialManager.endAttempt()
        queueJob?.cancel()
        queueJob = null
        AutoDialerInCallService.currentCall?.let { call ->
            runCatching { call.disconnect() }
        }
        AutoDialManager.notifyChanged()
        postSummary()
        leaveForeground()
        stopSelf()
    }

    private suspend fun runQueue() {
        var index = 0
        while (AutoDialManager.running && index < AutoDialManager.targets.size) {
            if (!awaitResumed()) break

            val target = AutoDialManager.targets[index]
            AutoDialManager.currentIndex = index
            target.status = CallStatus.DIALING
            target.note = "발신 중"
            AutoDialManager.notifyChanged()
            updateNotification()

            // 전화 걸기 전 사전 안내 문자 (문자 발송 모드가 켜져 있을 때만)
            if (AutoDialManager.smsEnabled && AutoDialManager.smsBeforeCall) {
                target.note = "사전 문자 발송 중"
                AutoDialManager.notifyChanged()
                updateNotification()
                val sms = SmsSender.send(this, target.number, AutoDialManager.smsBeforeText)
                Log.i(TAG, "사전 문자 ${if (sms.ok) "발송" else "실패"} — ${sms.detail}")
                if (!AutoDialManager.running) break
                // 문자가 먼저 도착할 수 있도록 잠깐 쉬었다가 건다.
                delay(1_500L)
            }

            val connected = dialOnce(target)
            val failedToPlace = target.status == CallStatus.FAILED

            if (failedToPlace) {
                target.status = CallStatus.FAILED
                target.note = "발신 실패"
            } else {
                target.status = if (connected) CallStatus.CONNECTED else CallStatus.MISSED
                target.note = if (connected) "연결됨" else "부재"
            }
            AutoDialManager.notifyChanged()

            // 부재로 끝난 건에는 통화 가능 시간을 요청하는 문자를 보낸다.
            if (!connected && !failedToPlace &&
                AutoDialManager.smsEnabled && AutoDialManager.smsOnMiss
            ) {
                val sms = SmsSender.send(this, target.number, AutoDialManager.smsMissText)
                Log.i(TAG, "부재 문자 ${if (sms.ok) "발송" else "실패"} — ${sms.detail}")
            }

            index++

            if (AutoDialManager.running && index < AutoDialManager.targets.size) {
                val waitSeconds = AutoDialManager.waitSeconds
                var remaining = waitSeconds
                while (remaining > 0 && AutoDialManager.running) {
                    updateNotification(countdown = remaining)
                    delay(1000L)
                    remaining--
                    if (AutoDialManager.paused) {
                        if (!awaitResumed()) break
                    }
                }
            }
        }
        finishQueue()
    }

    /** 일시정지 중이면 재개될 때까지 기다린다. 계속 진행할 수 있으면 true. */
    private suspend fun awaitResumed(): Boolean {
        while (AutoDialManager.running && AutoDialManager.paused) {
            updateNotification()
            delay(500L)
        }
        return AutoDialManager.running
    }

    /**
     * 한 건 발신하고, 상대가 응답해 통화가 끝날 때까지 기다린다.
     * @return 상대가 응답했으면 true (부재/실패면 false)
     */
    private suspend fun dialOnce(target: CallTarget): Boolean {
        val answeredSignal = AutoDialManager.beginAttempt(target.number)
        val telecom = getSystemService(TelecomManager::class.java)

        val placed = try {
            val uri = Uri.fromParts("tel", target.number, null)
            val extras = Bundle().apply {
                putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
            }
            telecom.placeCall(uri, extras)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "발신 실패: ${target.number}", t)
            false
        }

        if (!placed) {
            target.note = "발신 실패"
            target.status = CallStatus.FAILED
            AutoDialManager.endAttempt()
            return false
        }

        // 응답(또는 종료)까지 대기. InCallService 가 응답 시 true 로 완료한다.
        val guardMs = (AutoDialManager.timeoutSeconds + 25).toLong() * 1000L
        val answered = withTimeoutOrNull(guardMs) { answeredSignal.await() } ?: run {
            Log.w(TAG, "응답 신호가 오지 않아 통화를 정리합니다")
            AutoDialerInCallService.currentCall?.let { call ->
                runCatching { call.disconnect() }
            }
            AutoDialManager.endAttempt()
            false
        }

        if (answered) {
            // 통화가 끝날 때까지(사용자가 끊을 때까지) 기다린다. 최대 30분.
            withTimeoutOrNull(30L * 60L * 1000L) { AutoDialManager.awaitCallEnd() }
        } else {
            // 종료 통지가 조금 늦게 올 수 있으므로 잠깐 기다린다.
            withTimeoutOrNull(5_000L) { AutoDialManager.awaitCallEnd() }
        }
        AutoDialManager.endAttempt()
        return answered
    }

    private fun finishQueue() {
        AutoDialManager.running = false
        AutoDialManager.paused = false
        AutoDialManager.currentIndex = -1
        AutoDialManager.notifyChanged()
        updateNotification(final = true)
        postSummary()

        val sheetUrl = AutoDialManager.appsScriptUrl
        if (sheetUrl.isNotBlank()) {
            scope.launch {
                SheetBridge.sendResults(sheetUrl, AutoDialManager.targets)
                delay(300L)
                leaveForeground()
                stopSelf()
            }
        } else {
            leaveForeground()
            stopSelf()
        }
    }

    // ---- 알림 ----
    private fun enterForeground() {
        val notification = Notifications.progress(
            this,
            "자동 발신 준비",
            "목록을 준비하고 있습니다",
            AutoDialManager.paused,
            true
        )
        if (foregroundStarted.get()) {
            notifySafely(notification)
            return
        }
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            )
            foregroundStarted.set(true)
        } catch (t: Throwable) {
            Log.w(TAG, "포그라운드 서비스 전환 실패", t)
            runCatching {
                startForeground(NOTIFICATION_ID, notification)
                foregroundStarted.set(true)
            }
        }
    }

    private fun leaveForeground() {
        if (!foregroundStarted.get()) return
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foregroundStarted.set(false)
    }

    private fun updateNotification(countdown: Int = -1, final: Boolean = false) {
        val total = AutoDialManager.targets.size
        val index = AutoDialManager.currentIndex
        val current = AutoDialManager.targets.getOrNull(index)
        val connected = AutoDialManager.countBy(CallStatus.CONNECTED)
        val missed = AutoDialManager.countBy(CallStatus.MISSED, CallStatus.FAILED)

        val title = when {
            final -> "자동 발신 완료"
            AutoDialManager.paused -> "자동 발신 일시정지"
            else -> "자동 발신 중"
        }
        val progressText = if (current != null && total > 0) "${index + 1}/$total" else "0/$total"
        val text = buildString {
            append(progressText)
            if (current != null) {
                append(" · ${current.displayName} ${current.number}")
            }
            append("  (연결 $connected / 부재 $missed)")
            if (countdown > 0) append(" · 다음 번호까지 ${countdown}초")
            if (final) append(" — 자동 발신이 끝났습니다")
        }
        val notification = Notifications.progress(
            this,
            title,
            text,
            AutoDialManager.paused,
            !final
        )
        notifySafely(notification)
    }

    private fun postSummary() {
        val total = AutoDialManager.targets.size
        if (total == 0) return
        val connected = AutoDialManager.countBy(CallStatus.CONNECTED)
        val missed = AutoDialManager.countBy(CallStatus.MISSED, CallStatus.FAILED)
        val text = "전체 ${total}건 · 연결 ${connected}건 · 부재 ${missed}건"
        notifySafely(Notifications.summary(this, text), Notifications.SUMMARY_ID)
    }

    private fun notifySafely(
        notification: android.app.Notification,
        id: Int = NOTIFICATION_ID
    ) {
        try {
            NotificationManagerCompat.from(this).notify(id, notification)
        } catch (t: Throwable) {
            Log.w(TAG, "알림 표시 실패", t)
        }
    }
}
