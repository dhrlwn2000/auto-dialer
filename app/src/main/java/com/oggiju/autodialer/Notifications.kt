package com.oggiju.autodialer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

/** 알림 채널과 알림 생성 */
object Notifications {

    const val CHANNEL_PROGRESS = "auto_dialer_progress"
    const val CHANNEL_CALL = "auto_dialer_call"
    const val CHANNEL_SMS = "auto_dialer_sms"

    const val PROGRESS_ID = 1001
    const val CALL_ID = 1002
    const val SUMMARY_ID = 1003
    const val SMS_QUEUE_ID = 1004

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val progress = NotificationChannel(
            CHANNEL_PROGRESS,
            context.getString(R.string.channel_progress),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_progress_desc)
            setShowBadge(false)
            enableVibration(false)
        }

        val call = NotificationChannel(
            CHANNEL_CALL,
            context.getString(R.string.channel_call),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.channel_call_desc)
            enableVibration(true)
        }

        manager.createNotificationChannel(progress)
        manager.createNotificationChannel(call)

        val sms = NotificationChannel(
            CHANNEL_SMS,
            context.getString(R.string.channel_sms),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_sms_desc)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(sms)
    }

    private fun mainPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            11,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun servicePendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, DialerForegroundService::class.java).setAction(action)
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun callPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, InCallActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            12,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 진행 중 알림 (일시정지 / 중지 액션 포함) */
    fun progress(
        context: Context,
        title: String,
        text: String,
        paused: Boolean,
        canPause: Boolean
    ): Notification {
        ensureChannels(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_phone)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setContentIntent(mainPendingIntent(context))

        if (canPause) {
            if (paused) {
                builder.addAction(
                    R.drawable.ic_stat_phone,
                    "재개",
                    servicePendingIntent(context, DialerForegroundService.ACTION_RESUME, 21)
                )
            } else {
                builder.addAction(
                    R.drawable.ic_stat_phone,
                    "일시정지",
                    servicePendingIntent(context, DialerForegroundService.ACTION_PAUSE, 22)
                )
            }
        }
        builder.addAction(
            R.drawable.ic_stat_phone,
            "중지",
            servicePendingIntent(context, DialerForegroundService.ACTION_STOP, 23)
        )
        return builder.build()
    }

    /** 통화 중 알림. 응답 순간에는 전체 화면 인텐트로 통화 화면을 띄운다. */
    fun call(
        context: Context,
        title: String,
        text: String,
        fullScreen: Boolean
    ): Notification {
        ensureChannels(context)
        val pending = callPendingIntent(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_stat_phone)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pending)
        if (fullScreen) {
            builder.setFullScreenIntent(pending, true)
        }
        return builder.build()
    }

    /** 문자 대기열 감시 알림 (중지 버튼 포함) */
    fun smsQueue(context: Context, text: String): Notification {
        ensureChannels(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_SMS)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle("문자 자동 발송 대기 중")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(mainPendingIntent(context))
        val stop = Intent(context, SmsQueueService::class.java).setAction(SmsQueueService.ACTION_STOP)
        val stopPending = PendingIntent.getService(
            context,
            31,
            stop,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(R.drawable.ic_stat_sms, "중지", stopPending)
        return builder.build()
    }

    /** 발신이 끝난 뒤 남기는 요약 알림 */
    fun summary(context: Context, text: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_phone)
            .setContentTitle("자동 발신 완료")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(mainPendingIntent(context))
            .build()
    }
}
