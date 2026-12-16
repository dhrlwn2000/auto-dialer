package com.oggiju.autodialer

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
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
 *  1. 30초마다 `{웹앱 URL}?action=sms_queue&assignee={담당자}` 로 내 담당자 행만 가져온다(최대 5건).
 *  2. 건마다 `sms_result … status=sending` 으로 잠금 → 문자 발송 → `sent`/`failed` 로 결과 전송.
 *  3. 화면·알림에는 마지막 확인 시각과 보낸 건수만 남긴다(고객 번호는 알림에 띄우지 않는다).
 *
 * 문자 발송 모드가 꺼지거나 대기열 사용이 꺼지면 스스로 멈춘다.
 *
 * 화면이 꺼지면(Doze) CPU 가 잠들어 30초 주기 확인이 밀리므로, 대기열을 도는 동안
 * `PARTIAL_WAKE_LOCK` 을 잡아 두고 멈출 때(중지·서비스 파괴) 반드시 푼다.
 *
 * 대기열 확인 요청에는 폰 배터리 잔량(`battery_pct`)·충전 여부(`is_charging`)를 함께 보내
 * 시트 health 에서 폰 상태를 볼 수 있게 한다(값이 없으면 파라미터를 붙이지 않는다).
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

        /** Doze 모드에서도 대기열 확인이 밀리지 않도록 잡아 두는 CPU WakeLock 태그 */
        private const val WAKE_LOCK_TAG = "AutoDialer:SmsQueueWakeLock"

        private const val NOTIFICATION_ID = Notifications.SMS_QUEUE_ID
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: Job? = null
    private var foregroundStarted = false
    private var wakeLock: PowerManager.WakeLock? = null

    /** 한 번의 확인 요청에 실어 보낼 배터리 상태 */
    private data class BatterySnapshot(val pct: Int?, val charging: Boolean?)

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
        releaseWakeLock()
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
        // 배터리 절전으로 서비스가 죽어도 다시 살아나도록 워치독(4분 알람 + 15분 작업)을 보장한다.
        ServiceWatchdog.ensureScheduled(this)
        enterForeground()
        acquireWakeLock()
        if (pollJob?.isActive == true) return
        AutoDialManager.smsQueueRunning = true
        AutoDialManager.notifyChanged()
        pollJob = scope.launch { pollLoop() }
    }

    private fun stopQueue() {
        // 사용자가 끄거나 설정이 꺼진 경우에는 워치독이 다시 켜지 않도록 함께 해제한다.
        ServiceWatchdog.cancel(this)
        AutoDialManager.smsQueueRunning = false
        AutoDialManager.notifyChanged()
        pollJob?.cancel()
        pollJob = null
        leaveForeground()
        releaseWakeLock()
        stopSelf()
    }

    // ---- CPU WakeLock (화면 꺼짐·Doze 대비) ----
    /** 대기열을 도는 동안만 PARTIAL_WAKE_LOCK 을 잡는다. 이미 잡혀 있으면 다시 잡지 않는다. */
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager == null) {
                Log.w(TAG, "PowerManager 를 얻지 못해 WakeLock 을 잡지 못합니다")
                return
            }
            wakeLock = powerManager
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                .apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld == true) return
        runCatching { wakeLock?.acquire() }
            .onFailure { Log.w(TAG, "WakeLock 획득 실패", it) }
    }

    /** 잡혀 있을 때만 안전하게 푼다. */
    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
                .onFailure { Log.w(TAG, "WakeLock 해제 실패", it) }
        }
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
                val battery = readBattery()
                val assignee = AutoDialManager.smsAssignee
                val result = SheetBridge.fetchSmsQueue(url, BATCH_LIMIT, battery.pct, battery.charging, assignee)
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

    // ---- 배터리 상태 (시트 health 표시용) ----
    /**
     * `ACTION_BATTERY_CHANGED` 스티키 인텐트로 현재 잔량(0~100)과 충전 여부를 읽는다.
     * 값을 읽지 못하면 null 로 두고 요청에서 뺀다(서버는 마지막 값을 유지한다).
     */
    private fun readBattery(): BatterySnapshot {
        var pct: Int? = null
        var charging: Boolean? = null
        try {
            val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    pct = (level * 100 / scale).coerceIn(0, 100)
                }
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL ||
                    plugged == BatteryManager.BATTERY_PLUGGED_AC ||
                    plugged == BatteryManager.BATTERY_PLUGGED_USB ||
                    plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS
            }
        } catch (t: Throwable) {
            Log.w(TAG, "배터리 상태 읽기 실패", t)
        }
        if (pct == null) {
            // 스티키 인텐트에 잔량이 없을 때만 BatteryManager 로 한 번 더 시도한다.
            pct = runCatching {
                val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }.getOrNull()?.takeIf { it in 0..100 }
        }
        return BatterySnapshot(pct, charging)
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

    // targetSdk 34 라 Android 15(API 35)의 onTimeout(startId, fgsType) 은 아직 필요 없다.
    // (compileSdk 를 35 이상으로 올릴 때 함께 추가한다.)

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
        return "담당자 ${AutoDialManager.smsAssignee} · 마지막 확인 $time · $state · 보낸 문자 ${AutoDialManager.smsSentCount}건" +
            if (AutoDialManager.smsFailedCount > 0) " (실패 ${AutoDialManager.smsFailedCount}건)" else ""
    }
}
