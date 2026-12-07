package com.oggiju.autodialer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * [ServiceWatchdog] 가 예약한 알람(4분 간격)을 받아 문자 대기열 서비스를 다시 깨운다.
 *
 * 서비스가 배터리 절전으로 강제 종료돼도 이 알람이 앱을 깨우고, 서비스가 없으면
 * 포그라운드 서비스를 새로 시작한다. 다음 알람과 15분 백업 작업도 여기서 다시 예약한다.
 */
class ServiceWatchdogReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ServiceWatchdogReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ServiceWatchdog.ACTION_WAKE) return

        AutoDialManager.init(context)
        if (!ServiceWatchdog.shouldRun(context)) {
            Log.i(TAG, "문자 대기열이 꺼져 있어 워치독을 해제합니다")
            ServiceWatchdog.cancel(context)
            return
        }

        ServiceWatchdog.restartQueueService(context)
        // 다음 알람·15분 백업 작업을 이어서 예약한다.
        ServiceWatchdog.ensureScheduled(context)
    }
}
