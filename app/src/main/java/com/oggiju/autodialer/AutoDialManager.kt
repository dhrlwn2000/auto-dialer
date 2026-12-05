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

    const val DEFAULT_TIMEOUT_SECONDS = 25
    const val DEFAULT_WAIT_SECONDS = 3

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
