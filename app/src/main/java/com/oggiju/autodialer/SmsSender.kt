package com.oggiju.autodialer

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 문자(SMS/LMS) 발송.
 *
 * - 90자(한글 기준)를 넘는 긴 문구는 [SmsManager.divideMessage] 로 나눠
 *   `sendMultipartTextMessage` 로 보낸다(LMS). 즉 한 건이 여러 조각으로 나가도 한 통으로 도착한다.
 * - 각 조각의 발송 결과는 [SmsSentReceiver] 가 받아 [handleResult] 로 넘겨 주고,
 *   [send] 는 그 결과를 기다렸다가 성공/실패를 돌려준다.
 * - SEND_SMS 권한이 없으면 아무것도 보내지 않고 실패를 돌려준다(예외를 밖으로 던지지 않는다).
 */
object SmsSender {

    private const val TAG = "SmsSender"

    const val ACTION_SENT = "com.oggiju.autodialer.SMS_SENT"

    data class Outcome(val ok: Boolean, val detail: String)

    private class Pending(
        val expected: Int,
        val result: CompletableDeferred<Outcome> = CompletableDeferred()
    ) {
        var remaining: Int = expected
        var firstError: Int? = null
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun manager(context: Context): SmsManager? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
    } catch (t: Throwable) {
        Log.w(TAG, "SmsManager 를 가져오지 못했습니다", t)
        null
    }

    /** 문자를 보내고 결과를 기다린다. 최대 [timeoutMs] 까지. */
    suspend fun send(
        context: Context,
        number: String,
        text: String,
        timeoutMs: Long = 40_000L
    ): Outcome {
        val normalized = PhoneNumbers.normalize(number)
            ?: return Outcome(false, "번호 형식 오류")
        val body = text.trim()
        if (body.isEmpty()) return Outcome(false, "문구가 비어 있음")
        if (!hasPermission(context)) return Outcome(false, "문자 권한(SEND_SMS) 없음")

        val sms = manager(context) ?: return Outcome(false, "SmsManager 없음")

        val parts = try {
            sms.divideMessage(body)
        } catch (t: Throwable) {
            return Outcome(false, "문구 나누기 실패: ${t.javaClass.simpleName}")
        }
        if (parts.isEmpty()) return Outcome(false, "문구 나누기 실패")

        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val entry = Pending(parts.size)
        pending[id] = entry

        try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            for (index in parts.indices) {
                val intent = Intent(context, SmsSentReceiver::class.java).apply {
                    action = ACTION_SENT
                    putExtra(SmsSentReceiver.EXTRA_ID, id)
                    putExtra(SmsSentReceiver.EXTRA_INDEX, index)
                }
                sentIntents.add(
                    PendingIntent.getBroadcast(context, (id.hashCode() + index) and 0x7FFFFFFF, intent, flags)
                )
            }

            if (parts.size == 1) {
                sms.sendTextMessage(normalized, null, parts[0], sentIntents[0], null)
            } else {
                sms.sendMultipartTextMessage(normalized, null, parts, sentIntents, null)
            }
        } catch (se: SecurityException) {
            pending.remove(id)
            return Outcome(false, "문자 권한(SEND_SMS) 없음")
        } catch (t: Throwable) {
            pending.remove(id)
            Log.w(TAG, "문자 발송 실패: $number", t)
            return Outcome(false, t.message ?: t.javaClass.simpleName)
        }

        val outcome = withTimeoutOrNull(timeoutMs) { entry.result.await() }
            ?: Outcome(false, "발송 결과를 받지 못함")
        pending.remove(id)
        return outcome
    }

    /** [SmsSentReceiver] 가 조각별 결과를 넘겨 준다. */
    fun handleResult(id: String, resultCode: Int) {
        val entry = pending[id] ?: return
        if (!entry.result.isCompleted && entry.firstError == null) {
            when (resultCode) {
                android.app.Activity.RESULT_OK -> Unit
                SmsManager.RESULT_ERROR_GENERIC_FAILURE -> entry.firstError = resultCode
                SmsManager.RESULT_ERROR_NO_SERVICE -> entry.firstError = resultCode
                SmsManager.RESULT_ERROR_NULL_PDU -> entry.firstError = resultCode
                SmsManager.RESULT_ERROR_RADIO_OFF -> entry.firstError = resultCode
                else -> entry.firstError = resultCode
            }
        }
        entry.remaining -= 1
        if (entry.remaining > 0) return

        val error = entry.firstError
        val outcome = if (error == null) {
            Outcome(true, "발송됨")
        } else {
            Outcome(false, errorText(error))
        }
        if (!entry.result.isCompleted) entry.result.complete(outcome)
    }

    private fun errorText(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "발송 실패(통신사 거부)"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "발송 실패(서비스 없음)"
        SmsManager.RESULT_ERROR_NULL_PDU -> "발송 실패(PDU 오류)"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "발송 실패(비행기 모드)"
        else -> "발송 실패(code $code)"
    }
}

/** 문자 발송 결과를 받는 리시버. 매니페스트에 등록되어 앱이 잠들어 있어도 깨어난다. */
class SmsSentReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_INDEX = "index"
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        if (intent.action != SmsSender.ACTION_SENT) return
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        SmsSender.handleResult(id, resultCode)
    }
}
