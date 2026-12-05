package com.oggiju.autodialer

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.Call
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 통화 중 화면. 자동 발신이 상대와 연결된 순간, 또는 일반 수신/발신 때 표시된다.
 */
class InCallActivity : AppCompatActivity() {

    private lateinit var tvName: TextView
    private lateinit var tvNumber: TextView
    private lateinit var tvState: TextView
    private lateinit var tvTimer: TextView
    private lateinit var btnAnswer: Button
    private lateinit var btnMute: Button
    private lateinit var btnSpeaker: Button
    private lateinit var btnKeypad: Button
    private lateinit var btnHangup: Button

    private val handler = Handler(Looper.getMainLooper())
    private var connectedAt = 0L
    private var lastState = -1

    private val ticker = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 1000)
        }
    }

    private val stateListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_in_call)

        tvName = findViewById(R.id.tvCallName)
        tvNumber = findViewById(R.id.tvCallNumber)
        tvState = findViewById(R.id.tvCallState)
        tvTimer = findViewById(R.id.tvCallTimer)
        btnAnswer = findViewById(R.id.btnAnswer)
        btnMute = findViewById(R.id.btnMute)
        btnSpeaker = findViewById(R.id.btnSpeaker)
        btnKeypad = findViewById(R.id.btnKeypad)
        btnHangup = findViewById(R.id.btnHangup)

        AutoDialManager.init(this)
        AutoDialManager.addListener(stateListener)

        btnAnswer.setOnClickListener { AutoDialerInCallService.instance?.answerCall() }
        btnMute.setOnClickListener {
            AutoDialerInCallService.instance?.toggleMute()
            refresh()
        }
        btnSpeaker.setOnClickListener {
            AutoDialerInCallService.instance?.toggleSpeaker()
            refresh()
        }
        btnKeypad.setOnClickListener { showKeypad() }
        btnHangup.setOnClickListener {
            AutoDialerInCallService.instance?.hangUp()
            finish()
        }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        AutoDialManager.addListener(stateListener)
        refresh()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        AutoDialManager.removeListener(stateListener)
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun refresh() {
        val call = AutoDialerInCallService.currentCall
        val service = AutoDialerInCallService.instance
        if (call == null || service == null) {
            if (!isFinishing) finish()
            return
        }
        val state = call.state
        if (state == Call.STATE_DISCONNECTED) {
            if (!isFinishing) finish()
            return
        }
        if (state == Call.STATE_ACTIVE && lastState != Call.STATE_ACTIVE) {
            connectedAt = SystemClock.elapsedRealtime()
        }
        if (state != Call.STATE_ACTIVE) {
            connectedAt = 0L
        }
        lastState = state

        val details = call.details
        val rawNumber = details.handle?.schemeSpecificPart.orEmpty()
        val callerName = details.callerDisplayName
        val target = AutoDialManager.targets.getOrNull(AutoDialManager.currentIndex)
        val title = when {
            !callerName.isNullOrBlank() -> callerName
            target != null && PhoneNumbers.sameNumber(target.number, rawNumber) -> target.displayName
            !AutoDialManager.dialingNumber.isBlank() &&
                PhoneNumbers.sameNumber(AutoDialManager.dialingNumber, rawNumber) ->
                AutoDialManager.dialingNumber
            rawNumber.isNotBlank() -> rawNumber
            else -> getString(R.string.in_call_unknown)
        }

        tvName.text = title
        tvNumber.text = if (rawNumber.isNotBlank() && rawNumber != title) rawNumber else ""
        tvState.text = AutoDialerInCallService.stateText(state)

        val ringing = state == Call.STATE_RINGING || state == Call.STATE_SIMULATED_RINGING
        btnAnswer.visibility = if (ringing) View.VISIBLE else View.GONE

        btnMute.text = if (service.isMutedNow()) {
            getString(R.string.in_call_unmute)
        } else {
            getString(R.string.in_call_mute)
        }
        btnSpeaker.text = if (service.isSpeakerOn()) {
            getString(R.string.in_call_speaker_on)
        } else {
            getString(R.string.in_call_speaker)
        }

        updateTimer()
    }

    private fun updateTimer() {
        if (connectedAt == 0L) {
            tvTimer.text = "00:00"
            return
        }
        val elapsed = (SystemClock.elapsedRealtime() - connectedAt) / 1000L
        val minutes = elapsed / 60
        val seconds = elapsed % 60
        tvTimer.text = String.format("%02d:%02d", minutes, seconds)
    }

    private fun showKeypad() {
        val service = AutoDialerInCallService.instance ?: return
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#")
        keys.chunked(3).forEach { rowKeys ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowKeys.forEach { key ->
                val button = Button(this).apply {
                    text = key
                    textSize = 20f
                    setOnClickListener { service.playDtmf(key[0]) }
                }
                row.addView(
                    button,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            grid.addView(row)
        }
        AlertDialog.Builder(this)
            .setTitle("키패드")
            .setView(grid)
            .setNegativeButton("닫기", null)
            .show()
    }
}
