package com.oggiju.autodialer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * 문자 대기열 서비스([SmsQueueService])가 삼성 One UI 등의 배터리 절전으로
 * 강제 종료되더라도 스스로 다시 살아나게 하는 워치독.
 *
 * 두 겹으로 깨운다.
 *  1. `AlarmManager` 알람(4분 간격) → [ServiceWatchdogReceiver]
 *     `setAndAllowWhileIdle`(필요하면 `setExactAndAllowWhileIdle`)이라 Doze 에서도 깨어난다.
 *  2. `WorkManager` 주기 작업(15분 간격) → [SmsQueueWatchdogWorker]
 *     알람이 누락돼도 최대 15분 안에 서비스를 다시 띄운다.
 *
 * 알람·작업은 문자 발송 모드와 시트 대기열 사용이 모두 켜져 있고 시트 주소·문자 권한이
 * 갖춰졌을 때만 예약하고, 그 조건이 깨지면 [cancel] 로 모두 해제한다(배터리·권한 낭비 방지).
 *
 * 서비스가 이미 돌고 있어도 `startForegroundService` 를 다시 호출하는 것은 안전하다.
 * [SmsQueueService.startQueue] 가 진행 중인 폴링 작업을 보고 중복으로 돌리지 않기 때문이다.
 */
object ServiceWatchdog {

    private const val TAG = "ServiceWatchdog"

    /** 알람이 전달할 액션 */
    const val ACTION_WAKE = "com.oggiju.autodialer.action.WATCHDOG_WAKE"

    /** 알람 PendingIntent 요청 코드 (예약·해제가 같은 것을 가리켜야 한다) */
    private const val REQUEST_CODE = 7341

    /** 알람 깨우기 간격 (계획: 3~5분) */
    private const val ALARM_INTERVAL_MS = 4 * 60 * 1000L

    /** WorkManager 백업 워치독 이름 */
    private const val WORK_NAME = "auto-dialer-sms-queue-watchdog"

    /** WorkManager 주기 작업 최소 간격 (15분) */
    private const val WORK_INTERVAL_MINUTES = 15L

    /** 마지막 대기열 확인이 이보다 오래됐으면 서비스가 멈춘 것으로 본다(로그용) */
    private const val STALE_MS = 3 * 60 * 1000L

    /** 워치독이 돌아야 하는 상태인지: 문자 발송·대기열 켜짐 + 시트 주소 + 문자 권한 */
    fun shouldRun(context: Context): Boolean {
        AutoDialManager.init(context)
        return AutoDialManager.smsEnabled &&
            AutoDialManager.smsQueueEnabled &&
            AutoDialManager.smsQueueUrl.isNotBlank() &&
            SmsSender.hasPermission(context)
    }

    /** 알람과 15분 백업 작업을 (다시) 예약한다. 조건이 안 맞으면 해제한다. */
    fun ensureScheduled(context: Context) {
        val app = context.applicationContext
        if (!shouldRun(app)) {
            Log.i(TAG, "문자 대기열이 꺼져 있어 워치독을 등록하지 않습니다")
            cancel(app)
            return
        }
        scheduleAlarm(app)
        scheduleWork(app)
    }

    /** 워치독을 모두 해제한다. 사용자가 문자 대기열을 끄거나 서비스를 중지했을 때 부른다. */
    fun cancel(context: Context) {
        val app = context.applicationContext
        try {
            val pi = alarmIntent(app)
            if (pi != null) alarmManager(app)?.cancel(pi)
        } catch (t: Throwable) {
            Log.w(TAG, "워치독 알람 해제 실패", t)
        }
        try {
            WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
        } catch (t: Throwable) {
            Log.w(TAG, "워치독 15분 작업 해제 실패", t)
        }
    }

    /**
     * 문자 대기열 서비스를 다시 깨운다.
     * 프로세스가 죽어 서비스가 사라진 상태에서도 포그라운드 서비스를 새로 시작한다.
     */
    fun restartQueueService(context: Context) {
        val app = context.applicationContext
        if (!shouldRun(app)) {
            cancel(app)
            return
        }
        val running = AutoDialManager.smsQueueRunning
        val lastPoll = AutoDialManager.smsLastPollAt
        val stale = lastPoll <= 0L || System.currentTimeMillis() - lastPoll > STALE_MS
        val intent = Intent(app, SmsQueueService::class.java)
            .setAction(SmsQueueService.ACTION_START)
        try {
            ContextCompat.startForegroundService(app, intent)
            Log.i(
                TAG,
                "문자 대기열 서비스를 깨웠습니다 (running=$running, stale=$stale)"
            )
        } catch (t: Throwable) {
            // Android 12+ 백그라운드 시작 제한에 걸릴 수 있다. 다음 알람·15분 작업에서 다시 시도한다.
            Log.w(TAG, "문자 대기열 서비스를 깨우지 못했습니다", t)
        }
    }

    // ---- AlarmManager ----
    private fun alarmManager(context: Context): AlarmManager? =
        context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    private fun alarmIntent(context: Context): PendingIntent? {
        val intent = Intent(context, ServiceWatchdogReceiver::class.java)
            .setAction(ACTION_WAKE)
            .setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlarm(context: Context) {
        val am = alarmManager(context) ?: run {
            Log.w(TAG, "AlarmManager 를 얻지 못해 워치독 알람을 예약하지 못합니다")
            return
        }
        val pi = alarmIntent(context) ?: return
        val triggerAt = System.currentTimeMillis() + ALARM_INTERVAL_MS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms()) {
                // 정확 알람 권한이 있으면 정확히 4분 뒤에 깨운다.
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // 권한이 없으면(또는 Android 12 미만) 권한 없이 쓸 수 있는 알람으로 예약한다.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "정확 알람 권한이 없어 일반 알람으로 예약합니다", se)
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
                .onFailure { Log.w(TAG, "워치독 알람 예약 실패", it) }
        } catch (t: Throwable) {
            Log.w(TAG, "워치독 알람 예약 실패", t)
        }
    }

    // ---- WorkManager (15분 백업) ----
    private fun scheduleWork(context: Context) {
        try {
            val request = PeriodicWorkRequestBuilder<SmsQueueWatchdogWorker>(
                WORK_INTERVAL_MINUTES,
                TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                // 이미 등록된 작업은 그대로 둔다(주기를 계속 미루지 않도록).
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        } catch (t: Throwable) {
            Log.w(TAG, "워치독 15분 작업 예약 실패", t)
        }
    }
}
