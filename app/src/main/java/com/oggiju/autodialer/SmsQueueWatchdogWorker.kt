package com.oggiju.autodialer

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * [ServiceWatchdog] 의 15분 백업 워치독.
 *
 * AlarmManager 알람이 기기 절전 정책으로 누락되더라도 최대 15분 안에 문자 대기열
 * 서비스를 다시 띄운다. 조건이 꺼져 있으면 스스로 워치독을 해제한다.
 */
class SmsQueueWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    companion object {
        private const val TAG = "SmsQueueWatchdog"
    }

    override fun doWork(): Result {
        AutoDialManager.init(applicationContext)
        if (!ServiceWatchdog.shouldRun(applicationContext)) {
            Log.i(TAG, "문자 대기열이 꺼져 있어 워치독을 해제합니다")
            ServiceWatchdog.cancel(applicationContext)
            return Result.success()
        }
        Log.i(TAG, "15분 백업 워치독: 문자 대기열 서비스를 확인합니다")
        ServiceWatchdog.restartQueueService(applicationContext)
        // 알람이 함께 지워졌을 수 있으니 다시 예약한다.
        ServiceWatchdog.ensureScheduled(applicationContext)
        return Result.success()
    }
}
