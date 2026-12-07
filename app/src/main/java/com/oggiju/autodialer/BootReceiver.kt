package com.oggiju.autodialer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 폰이 다시 켜졌을 때 문자 대기열 서비스를 스스로 되살린다.
 *
 * 포그라운드 서비스는 재부팅하면 사라진다. 문자 발송 모드와 대기열 사용이
 * 둘 다 켜져 있으면 부팅이 끝난 시점에 [SmsQueueService] 를 다시 시작해서,
 * 앱을 직접 열지 않아도 시트에 쌓인 문자가 계속 나가게 한다.
 *
 * 켜져 있지 않으면 아무 것도 하지 않는다(배터리·권한 낭비 방지).
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> Unit
            else -> return
        }

        AutoDialManager.init(context)
        if (!AutoDialManager.smsEnabled || !AutoDialManager.smsQueueEnabled) {
            Log.i(TAG, "문자 발송/대기열이 꺼져 있어 시작하지 않습니다")
            return
        }
        if (AutoDialManager.smsQueueUrl.isBlank()) {
            Log.i(TAG, "시트 주소가 없어 시작하지 않습니다")
            return
        }
        if (!SmsSender.hasPermission(context)) {
            Log.i(TAG, "문자 권한이 없어 시작하지 않습니다")
            return
        }

        // 부팅·업데이트 뒤에는 알람이 지워지므로 워치독을 다시 예약한다.
        ServiceWatchdog.ensureScheduled(context)

        val service = Intent(context, SmsQueueService::class.java)
            .setAction(SmsQueueService.ACTION_START)
        try {
            ContextCompat.startForegroundService(context, service)
            Log.i(TAG, "문자 대기열 서비스를 다시 시작했습니다")
        } catch (t: Throwable) {
            // Android 14+ 에서 백그라운드 시작이 막히면 워치독이 다시 시도한다.
            Log.w(TAG, "문자 대기열 서비스를 시작하지 못했습니다", t)
        }
    }
}
