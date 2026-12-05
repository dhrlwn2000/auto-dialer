package com.oggiju.autodialer

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.util.Log
import androidx.core.app.NotificationManagerCompat

/**
 * 기본 전화 앱의 통화 제어 서비스.
 *
 * - 자동 발신으로 건 전화: 응답 전(STATE_DIALING / STATE_RINGING)에는 통화 화면을 띄우지 않고
 *   연결음도 무음으로 유지한다. 상대가 받아 STATE_ACTIVE 가 되는 순간 무음을 풀고
 *   진동·알림음과 함께 통화 화면을 띄운다.
 * - 응답 대기 시간이 지나면 자동으로 끊고 결과를 '부재'로 넘긴다.
 * - 일반 수신/수동 발신: 곧바로 통화 화면을 띄운다.
 */
class AutoDialerInCallService : InCallService() {

    companion object {
        private const val TAG = "AutoDialerInCall"

        @Volatile
        var instance: AutoDialerInCallService? = null
            private set

        /** 현재 통화 (통화 화면에서 제어용으로 읽는다) */
        @Volatile
        var currentCall: Call? = null

        fun stateText(state: Int): String = when (state) {
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "연결 중…"
            Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING -> "전화 오는 중"
            Call.STATE_ACTIVE -> "통화 중"
            Call.STATE_HOLDING -> "보류 중"
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> "통화 종료"
            Call.STATE_SELECT_PHONE_ACCOUNT -> "통화 계정 선택 중"
            else -> "통화 준비 중"
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    private var trackedCall: Call? = null
    private var autoMode = false
    private var answered = false
    private var timeoutRunnable: Runnable? = null
    private var savedVoiceCallVolume = -1
    private var mutedByUs = false

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            handleStateChanged(call, state)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AutoDialManager.init(this)
        Notifications.ensureChannels(this)
    }

    override fun onDestroy() {
        cancelTimeout()
        restoreAudio()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        AutoDialManager.init(this)
        call.registerCallback(callCallback, handler)

        if (trackedCall != null && trackedCall !== call) {
            Log.i(TAG, "이미 추적 중인 통화가 있어 새 통화는 화면 없이 등록만 합니다")
            return
        }

        trackedCall = call
        currentCall = call
        answered = false

        val details = call.details
        val incoming = details.callDirection == Call.Details.DIRECTION_INCOMING
        autoMode = !incoming && AutoDialManager.isAttempting

        Log.i(TAG, "onCallAdded: auto=$autoMode incoming=$incoming state=${call.state}")

        if (autoMode) {
            // 응답 전: 화면 없음 + 무음 유지 + 응답 대기 타이머
            AutoDialManager.setCurrentStatus(CallStatus.DIALING, "발신 중")
            muteBeforeAnswer()
            scheduleTimeout(call)
            showCallNotification(fullScreen = false)
        } else {
            showInCallActivity()
            showCallNotification(fullScreen = false)
        }
        AutoDialManager.notifyChanged()
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        if (trackedCall === call) {
            finishCall()
        }
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        AutoDialManager.notifyChanged()
    }

    override fun onSilenceRinger() {
        super.onSilenceRinger()
        Log.i(TAG, "벨소리 끄기 요청")
    }

    // ---- 통화 상태 ----
    private fun handleStateChanged(call: Call, state: Int) {
        Log.i(TAG, "state=$state auto=$autoMode answered=$answered")
        when (state) {
            Call.STATE_ACTIVE -> {
                if (autoMode && !answered) {
                    answered = true
                    cancelTimeout()
                    unmuteForConversation()
                    AutoDialManager.markAnswered()
                    notifyUserWithVibrationAndTone()
                    showInCallActivity()
                    showCallNotification(fullScreen = true)
                } else if (!autoMode) {
                    showInCallActivity()
                }
                AutoDialManager.notifyChanged()
            }

            Call.STATE_DIALING, Call.STATE_RINGING, Call.STATE_CONNECTING,
            Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_HOLDING -> {
                if (!autoMode) showInCallActivity()
                AutoDialManager.notifyChanged()
            }

            Call.STATE_DISCONNECTED -> {
                cancelTimeout()
                restoreAudio()
                if (autoMode) {
                    val connected = answered || AutoDialManager.lastAnswered
                    AutoDialManager.endAttempt()
                    AutoDialManager.setCurrentStatus(
                        if (connected) CallStatus.CONNECTED else CallStatus.MISSED,
                        if (connected) "연결됨" else "부재"
                    )
                } else {
                    AutoDialManager.endAttempt()
                }
                finishCall()
            }
        }
    }

    private fun finishCall() {
        cancelTimeout()
        restoreAudio()
        NotificationManagerCompat.from(this).let { manager ->
            runCatching { manager.cancel(Notifications.CALL_ID) }
        }
        if (currentCall === trackedCall) {
            currentCall = null
        }
        trackedCall = null
        autoMode = false
        answered = false
        AutoDialManager.notifyChanged()
    }

    // ---- 응답 대기 타이머 ----
    private fun scheduleTimeout(call: Call) {
        cancelTimeout()
        val timeoutMs = AutoDialManager.timeoutSeconds * 1000L
        val runnable = Runnable {
            if (call.state != Call.STATE_ACTIVE && call.state != Call.STATE_DISCONNECTED) {
                Log.i(TAG, "응답 없음 → 통화 종료 (${AutoDialManager.timeoutSeconds}초)")
                runCatching { call.disconnect() }
            }
        }
        timeoutRunnable = runnable
        handler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let { handler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    // ---- 소리 ----
    /** 응답 전 연결음 무음 + 마이크 음소거 */
    private fun muteBeforeAnswer() {
        if (!AutoDialManager.muteBeforeAnswer) return
        try {
            val audioManager = getSystemService(AudioManager::class.java)
            savedVoiceCallVolume = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 0, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "통화 볼륨 음소거 실패", t)
        }
        try {
            setMuted(true)
            mutedByUs = true
        } catch (t: Throwable) {
            Log.w(TAG, "마이크 음소거 실패", t)
        }
    }

    /** 상대가 받은 즉시 무음 해제 */
    private fun unmuteForConversation() {
        try {
            val audioManager = getSystemService(AudioManager::class.java)
            if (savedVoiceCallVolume >= 0) {
                audioManager.setStreamVolume(
                    AudioManager.STREAM_VOICE_CALL,
                    savedVoiceCallVolume,
                    0
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "통화 볼륨 복구 실패", t)
        }
        savedVoiceCallVolume = -1
        if (mutedByUs) {
            runCatching { setMuted(false) }
            mutedByUs = false
        }
    }

    private fun restoreAudio() {
        unmuteForConversation()
    }

    private fun notifyUserWithVibrationAndTone() {
        try {
            val vibrator = getSystemService(Vibrator::class.java)
            vibrator.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.w(TAG, "진동 실패", t)
        }
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(this, uri)
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
        } catch (t: Throwable) {
            Log.w(TAG, "알림음 실패", t)
        }
    }

    // ---- 화면 ----
    private fun showInCallActivity() {
        try {
            val intent = Intent(this, InCallActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            startActivity(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "통화 화면 실행 실패", t)
        }
    }

    private fun showCallNotification(fullScreen: Boolean) {
        val call = currentCall ?: return
        val number = call.details.handle?.schemeSpecificPart.orEmpty()
        val target = AutoDialManager.targets.getOrNull(AutoDialManager.currentIndex)
        val title = when {
            !call.details.callerDisplayName.isNullOrBlank() -> call.details.callerDisplayName
            target != null && PhoneNumbers.sameNumber(target.number, number) -> target.displayName
            number.isNotBlank() -> number
            else -> "통화"
        }
        val notification = Notifications.call(
            this,
            title,
            stateText(call.state),
            fullScreen
        )
        try {
            NotificationManagerCompat.from(this).notify(Notifications.CALL_ID, notification)
        } catch (t: Throwable) {
            Log.w(TAG, "통화 알림 표시 실패", t)
        }
    }

    // ---- 통화 화면에서 쓰는 제어 함수 ----
    fun isMutedNow(): Boolean = getCallAudioState()?.isMuted ?: false

    fun isSpeakerOn(): Boolean = getCallAudioState()?.route == CallAudioState.ROUTE_SPEAKER

    fun toggleMute(): Boolean {
        val next = !isMutedNow()
        runCatching { setMuted(next) }
        mutedByUs = false
        AutoDialManager.notifyChanged()
        return next
    }

    fun toggleSpeaker(): Boolean {
        val next = if (isSpeakerOn()) CallAudioState.ROUTE_EARPIECE else CallAudioState.ROUTE_SPEAKER
        runCatching { setAudioRoute(next) }
        AutoDialManager.notifyChanged()
        return next == CallAudioState.ROUTE_SPEAKER
    }

    fun answerCall() {
        runCatching { currentCall?.answer(VideoProfile.STATE_AUDIO_ONLY) }
        AutoDialManager.notifyChanged()
    }

    fun hangUp() {
        runCatching { currentCall?.disconnect() }
        AutoDialManager.notifyChanged()
    }

    fun playDtmf(key: Char) {
        val call = currentCall ?: return
        runCatching { call.playDtmfTone(key) }
        handler.postDelayed({ runCatching { call.stopDtmfTone() } }, 150)
    }
}
