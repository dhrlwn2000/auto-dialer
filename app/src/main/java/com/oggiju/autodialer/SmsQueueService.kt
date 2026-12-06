package com.oggiju.autodialer

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 시트(Apps Script) 문자 대기열을 주기적으로 확인해 실제 문자를 보내는 포그라운드 서비스.
 *
 * 흐름
 *  1. 30초마다 `{웹앱 URL}?action=sms_queue` 로 대기 건을 가져온다(최대 5건).
 *  2. 건마다 `sms_result … status=sending` 으로 잠금 → 문자 발송 → `sent`/`failed` 로 결과 전송.
 *  3. 화면·알림에는 마지막 확인 시각과 보낸 건수만 남긴다(고객 번호는 알림에 띄우지 않는다).
 *
 * 문자 발송 모드가 꺼지거나 대기열 사용이 꺼지면 스스로 멈춘다.
 */
class SmsQueueService : Service() {

    companion object {
        private const val TAG = "SmsQueueService"

        const val ACTION_START = "com.oggiju.autodialer.action.SMS_QUEUE_START"
        const val ACTION_STOP = "com.oggiju.autodialer.action.SMS_QUEUE_STOP"

        /** 대기열 확인 주기 (계획: 15~30초) */
        private const val POLL_INTERVAL_MS = 30_000L

        /** 한 번에 가져오는 최대 건수 */
        private const val BATCH_LIMIT = 5

        private const val NOTIFICATION_ID = Notifications.SMS_QUEUE_ID
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AutoDialManager.init(this)
        Notifications.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopQueue()
            else -> startQueue()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        AutoDialManager.smsQueueRunning = false
        AutoDialManager.notifyChanged()
        super.onDestroy()
    }

    private fun startQueue() {
        AutoDialManager.init(this)
        if (!AutoDialManager.smsEnabled || !AutoDialManager.smsQueueEnabled) {
            Log.i(TAG, "문자 대기열이 꺼져 있어 서비스를 시작하지 않습니다")
            stopSelf()
            return
        }
        enterForeground()
        if (pollJob?.isActive == true) return
        AutoDialManager.smsQueueRunning = true
        AutoDialManager.notifyChanged()
        pollJob = scope.launch { pollLoop() }
    }

    private fun stopQueue() {
        AutoDialManager.smsQueueRunning = false
        AutoDialManager.notifyChanged()
        pollJob?.cancel()
        pollJob = null
        leaveForeground()
        stopSelf()
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            if (!AutoDialManager.smsEnabled || !AutoDialManager.smsQueueEnabled) {
                Log.i(TAG, "문자 발송 설정이 꺼져 대기열을 멈춥니다")
                break
            }
            if (!SmsSender.hasPermission(this)) {
                AutoDialManager.markPoll("문자 권한이 없어 대기열을 확인할 수 없습니다")
                updateNotification()
                break
            }

            val url = AutoDialManager.smsQueueUrl
            if (url.isBlank()) {
                AutoDialManager.markPoll("시트 주소가 없습니다")
            } else {
                val result = SheetBridge.fetchSmsQueue(url, BATCH_LIMIT)
                if (result.error != null) {
                    AutoDialManager.markPoll("확인 실패: ${result.error}")
                    Log.w(TAG, "대기열 확인 실패: ${result.error}")
                } else if (result.jobs.isEmpty()) {
                    AutoDialManager.markPoll("새 문자 없음")
                } else {
                    Log.i(TAG, "문자 대기 ${result.jobs.size}건")
                    for (job in result.jobs) {
                        if (!scope.isActive) break
                        handleJob(url, job)
                    }
                    AutoDialManager.markPoll("${result.jobs.size}건 처리")
                }
            }

            updateNotification()
            delay(POLL_INTERVAL_MS)
        }
        stopQueue()
    }

    private suspend fun handleJob(url: String, job: SmsJob) {
        // 같은 건을 두 번 보내지 않도록 서버에 '발송중' 표시를 먼저 남긴다.
        if (job.id.isNotBlank()) {
            SheetBridge.reportSmsResult(url, job.id, "sending", "앱에서 발송 시작")
        }
        val outcome = SmsSender.send(this, job.number, job.text)
        AutoDialManager.addSmsResult(outcome.ok)
        if (job.id.isNotBlank()) {
            val status = if (outcome.ok) "sent" else "failed"
            SheetBridge.reportSmsResult(url, job.id, status, outcome.detail)
        }
        Log.i(TAG, "문자 ${if (outcome.ok) "발송" else "실패"} (${job.type}) — ${outcome.detail}")
    }

    // ---- 알림 ----
    private fun enterForeground() {
        val notification = Notifications.smsQueue(this, notificationText())
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (t: Throwable) {
            Log.w(TAG, "포그라운드 서비스 전환 실패", t)
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
        foregroundStarted = true
    }

    private fun leaveForeground() {
        if (!foregroundStarted) return
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foregroundStarted = false
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID, Notifications.smsQueue(this, notificationText()))
        } catch (t: Throwable) {
            Log.w(TAG, "알림 갱신 실패", t)
        }
    }

    private fun notificationText(): String {
        val time = if (AutoDialManager.smsLastPollAt > 0L) {
            SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(AutoDialManager.smsLastPollAt))
        } else {
            "아직 없음"
        }
        val state = AutoDialManager.smsLastPollText.ifBlank { "대기열 확인 중" }
        return "마지막 확인 $time · $state · 보낸 문자 ${AutoDialManager.smsSentCount}건" +
            if (AutoDialManager.smsFailedCount > 0) " (실패 ${AutoDialManager.smsFailedCount}건)" else ""
    }
}
