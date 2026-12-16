package com.oggiju.autodialer

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 앱 전체가 공유하는 자동 발신 상태.
 * MainActivity / DialerForegroundService / AutoDialerInCallService 가 같은 프로세스에서
 * 이 객체를 통해 진행 상황과 발신 결과를 주고받는다.
 */
object AutoDialManager {

    private const val TAG = "AutoDialManager"
    private const val PREFS = "auto_dialer_prefs"

    private const val KEY_TARGETS = "targets_json"
    private const val KEY_INPUT = "input_text"
    private const val KEY_TIMEOUT = "timeout_seconds"
    private const val KEY_WAIT = "wait_seconds"
    private const val KEY_MUTE = "mute_before_answer"
    private const val KEY_SCRIPT = "apps_script_url"

    // ---- 문자 자동 발송 설정 ----
    private const val KEY_SMS_ENABLED = "sms_enabled"
    private const val KEY_SMS_BEFORE = "sms_before_call"
    private const val KEY_SMS_MISS = "sms_on_miss"
    private const val KEY_SMS_QUEUE = "sms_queue_enabled"
    private const val KEY_SMS_QUEUE_URL = "sms_queue_url"
    private const val KEY_SMS_BEFORE_TEXT = "sms_before_text"
    private const val KEY_SMS_MISS_TEXT = "sms_miss_text"
    private const val KEY_SMS_TEST_NUMBER = "sms_test_number"
    private const val KEY_SMS_ASSIGNEE = "sms_assignee"

    /** 문자 대기열에서 가져올 담당자 기본값 (옥기주 탭·기존 SMS대기 행과 같은 이름) */
    const val DEFAULT_SMS_ASSIGNEE = "옥기주"

    /** 앱 설정 화면에서 고를 수 있는 담당자 이름 (시트의 탭 이름과 같다) */
    val SMS_ASSIGNEE_PRESETS = listOf(
        "옥기주", "윤경민", "조승배", "김정석", "정주용",
        "김민준.김학선", "김승학", "김성훈", "김현민"
    )

    const val DEFAULT_TIMEOUT_SECONDS = 25
    const val DEFAULT_WAIT_SECONDS = 3

    /** 확정된 기본 문구. 앱 화면에서 고칠 수 있다. */
    const val DEFAULT_SMS_BEFORE =
        "안녕하십니까.\n의정종합법률사무소입니다.\n\n" +
            "신청하신 개인회생 무료 상담 차 곧 070-5275-3921로 전화드리겠습니다.\n\n" +
            "전화 잘 받아주시면 채무 부담 최소화하실 수 있도록 안내드리겠습니다."

    const val DEFAULT_SMS_MISS =
        "안녕하십니까\n의정종합법률사무소입니다.\n\n" +
            "개인회생 무료 상담 차 연락드렸습니다.\n\n" +
            "통화 가능하신 시간 남겨주시면 채무 부담 최소화하실 수 있도록 안내드리겠습니다."

    /** 발신 목록 (메모리 + SharedPreferences 백업) */
    val targets: MutableList<CallTarget> = mutableListOf()

    private var prefs: SharedPreferences? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    // ---- 자동 발신 진행 상태 ----
    @Volatile var running: Boolean = false
    @Volatile var paused: Boolean = false
    @Volatile var currentIndex: Int = -1

    // ---- 발신 시도 단위 상태 ----
    @Volatile private var attemptActive: Boolean = false
    @Volatile private var answeredDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var endedDeferred: CompletableDeferred<Unit>? = null
    @Volatile var lastAnswered: Boolean = false
        private set
    @Volatile var dialingNumber: String = ""
        private set

    val isAttempting: Boolean
        get() = attemptActive

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs = p
            loadTargets(p)
        }
    }

    // ---- 설정 값 ----
    val timeoutSeconds: Int
        get() = (prefs?.getInt(KEY_TIMEOUT, DEFAULT_TIMEOUT_SECONDS) ?: DEFAULT_TIMEOUT_SECONDS)
            .coerceIn(5, 120)

    val waitSeconds: Int
        get() = (prefs?.getInt(KEY_WAIT, DEFAULT_WAIT_SECONDS) ?: DEFAULT_WAIT_SECONDS)
            .coerceIn(0, 60)

    val muteBeforeAnswer: Boolean
        get() = prefs?.getBoolean(KEY_MUTE, true) ?: true

    // ---- 문자 자동 발송 ----
    /** 문자 발송 모드 전체 스위치 (기본 꺼짐 — 켜야 문자를 보낸다) */
    var smsEnabled: Boolean
        get() = prefs?.getBoolean(KEY_SMS_ENABLED, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SMS_ENABLED, value)?.apply()
        }

    /** 자동 발신에서 전화 걸기 직전에 사전 문자를 보낸다 */
    var smsBeforeCall: Boolean
        get() = prefs?.getBoolean(KEY_SMS_BEFORE, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SMS_BEFORE, value)?.apply()
        }

    /** 부재로 끝난 건에 통화 가능 시간 요청 문자를 보낸다 */
    var smsOnMiss: Boolean
        get() = prefs?.getBoolean(KEY_SMS_MISS, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SMS_MISS, value)?.apply()
        }

    /** 시트 대기열(Apps Script)에서 받은 문자를 주기적으로 발송한다 */
    var smsQueueEnabled: Boolean
        get() = prefs?.getBoolean(KEY_SMS_QUEUE, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SMS_QUEUE, value)?.apply()
        }

    /** 문자 대기열을 읽고 결과를 돌려보낼 Apps Script 웹앱 주소 (기본값 없음 — 한 번 붙여넣으면 기억한다) */
    var smsQueueUrl: String
        get() = prefs?.getString(KEY_SMS_QUEUE_URL, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_SMS_QUEUE_URL, value.trim())?.apply()
        }

    var smsBeforeText: String
        get() = prefs?.getString(KEY_SMS_BEFORE_TEXT, DEFAULT_SMS_BEFORE).orEmpty()
            .ifBlank { DEFAULT_SMS_BEFORE }
        set(value) {
            prefs?.edit()?.putString(KEY_SMS_BEFORE_TEXT, value)?.apply()
        }

    var smsMissText: String
        get() = prefs?.getString(KEY_SMS_MISS_TEXT, DEFAULT_SMS_MISS).orEmpty()
            .ifBlank { DEFAULT_SMS_MISS }
        set(value) {
            prefs?.edit()?.putString(KEY_SMS_MISS_TEXT, value)?.apply()
        }

    var smsTestNumber: String
        get() = prefs?.getString(KEY_SMS_TEST_NUMBER, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_SMS_TEST_NUMBER, value.trim())?.apply()
        }

    /**
     * 문자 대기열에서 가져올 담당자 이름. 기본값 '옥기주'.
     * 비우거나 저장된 값이 없으면 기본값 '옥기주' 로 동작한다.
     */
    var smsAssignee: String
        get() = prefs?.getString(KEY_SMS_ASSIGNEE, "").orEmpty().trim().ifBlank { DEFAULT_SMS_ASSIGNEE }
        set(value) {
            prefs?.edit()?.putString(KEY_SMS_ASSIGNEE, value.trim())?.apply()
        }

    // ---- 문자 발송 진행 상태 (화면 표시용, 메모리) ----
    @Volatile var smsQueueRunning: Boolean = false
    @Volatile var smsSentCount: Int = 0
    @Volatile var smsFailedCount: Int = 0
    @Volatile var smsLastPollText: String = ""
    @Volatile var smsLastPollAt: Long = 0L

    fun addSmsResult(ok: Boolean) {
        if (ok) smsSentCount += 1 else smsFailedCount += 1
        notifyChanged()
    }

    fun markPoll(text: String) {
        smsLastPollText = text
        smsLastPollAt = System.currentTimeMillis()
        notifyChanged()
    }

    var appsScriptUrl: String
        get() = prefs?.getString(KEY_SCRIPT, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_SCRIPT, value.trim())?.apply()
        }

    var inputText: String
        get() = prefs?.getString(KEY_INPUT, "").orEmpty()
        set(value) {
            prefs?.edit()?.putString(KEY_INPUT, value)?.apply()
        }

    fun saveSmsSettings(enabled: Boolean, beforeCall: Boolean, onMiss: Boolean, queue: Boolean) {
        prefs?.edit()
            ?.putBoolean(KEY_SMS_ENABLED, enabled)
            ?.putBoolean(KEY_SMS_BEFORE, beforeCall)
            ?.putBoolean(KEY_SMS_MISS, onMiss)
            ?.putBoolean(KEY_SMS_QUEUE, queue)
            ?.apply()
    }

    fun saveSettings(timeoutSeconds: Int, waitSeconds: Int, muteBeforeAnswer: Boolean) {
        prefs?.edit()
            ?.putInt(KEY_TIMEOUT, timeoutSeconds.coerceIn(5, 120))
            ?.putInt(KEY_WAIT, waitSeconds.coerceIn(0, 60))
            ?.putBoolean(KEY_MUTE, muteBeforeAnswer)
            ?.apply()
    }

    // ---- 목록 ----
    fun setTargets(list: List<CallTarget>) {
        targets.clear()
        targets.addAll(list)
        persistTargets()
        notifyChanged()
    }

    fun clearTargets() {
        targets.clear()
        persistTargets()
        notifyChanged()
    }

    fun resetStatuses() {
        targets.forEach {
            it.status = CallStatus.WAITING
            it.note = ""
        }
        notifyChanged()
    }

    fun setCurrentStatus(status: CallStatus, note: String) {
        val target = targets.getOrNull(currentIndex) ?: return
        target.status = status
        target.note = note
        notifyChanged()
    }

    fun countBy(vararg statuses: CallStatus): Int =
        targets.count { target -> statuses.contains(target.status) }

    private fun persistTargets() {
        val p = prefs ?: return
        val array = JSONArray()
        targets.forEach { target ->
            val obj = JSONObject()
            obj.put("name", target.name)
            obj.put("number", target.number)
            array.put(obj)
        }
        p.edit().putString(KEY_TARGETS, array.toString()).apply()
    }

    private fun loadTargets(p: SharedPreferences) {
        val raw = p.getString(KEY_TARGETS, null) ?: return
        try {
            val array = JSONArray(raw)
            targets.clear()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val number = obj.optString("number", "")
                if (number.isBlank()) continue
                targets.add(CallTarget(obj.optString("name", ""), number))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "저장된 목록을 읽지 못했습니다", t)
        }
    }

    // ---- 화면 갱신 통지 ----
    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        mainHandler.post {
            listeners.forEach { listener ->
                runCatching { listener() }
            }
        }
    }

    // ---- 발신 시도 조정 ----
    /** 한 건 발신을 시작한다. 완료 값은 "상대가 응답했는지" 여부. */
    fun beginAttempt(number: String): CompletableDeferred<Boolean> {
        val answered = CompletableDeferred<Boolean>()
        answeredDeferred = answered
        endedDeferred = CompletableDeferred()
        attemptActive = true
        lastAnswered = false
        dialingNumber = number
        return answered
    }

    /** 상대가 응답한 순간 (자동 발신 루프는 여기서부터 통화 종료까지 대기한다) */
    fun markAnswered(): Boolean {
        if (lastAnswered) return false
        lastAnswered = true
        val target = targets.getOrNull(currentIndex)
        if (target != null) {
            target.status = CallStatus.CONNECTED
            target.note = "통화 중"
        }
        val deferred = answeredDeferred
        if (deferred != null && !deferred.isCompleted) deferred.complete(true)
        notifyChanged()
        return true
    }

    /** 통화가 끝났다 (응답 없이 종료 포함). 여러 번 호출해도 안전하다. */
    fun endAttempt() {
        attemptActive = false
        val answered = answeredDeferred
        if (answered != null && !answered.isCompleted) answered.complete(lastAnswered)
        val ended = endedDeferred
        if (ended != null && !ended.isCompleted) ended.complete(Unit)
        notifyChanged()
    }

    /** 현재 통화가 완전히 끝날 때까지 대기한다. */
    suspend fun awaitCallEnd() {
        endedDeferred?.await()
    }
}
