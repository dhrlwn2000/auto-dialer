package com.oggiju.autodialer

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 구글 시트 Apps Script 웹앱 연동 (선택 사항).
 *
 * - 목록 불러오기: GET  {웹앱 URL}?action=list
 *   응답 예: [{"name":"홍길동","number":"010-1234-5678"}, ...]
 *   또는 {"targets":[...]}
 * - 결과 전송:       POST {웹앱 URL}  (JSON 본문)
 *   {"action":"results","results":[{"name":"홍길동","number":"01012345678","status":"CONNECTED"}, ...]}
 *
 * 주소와 데이터는 기기 저장소에만 보관하며 저장소(GitHub)에는 남기지 않는다.
 */
object SheetBridge {

    private const val TAG = "SheetBridge"

    data class FetchResult(val targets: List<CallTarget>, val error: String?)

    suspend fun fetchTargets(url: String): FetchResult = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext FetchResult(emptyList(), "웹앱 URL이 비어 있습니다")
        try {
            val fullUrl = if (url.contains("?")) "$url&action=list" else "$url?action=list"
            val connection = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 25000
                setRequestProperty("Accept", "application/json")
                instanceFollowRedirects = true
            }
            val code = connection.responseCode
            val body = if (code in 200..299) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            }
            connection.disconnect()
            if (code !in 200..299) {
                return@withContext FetchResult(emptyList(), "HTTP $code ${body.take(120)}")
            }
            val targets = parseTargets(body)
            if (targets.isEmpty()) {
                FetchResult(emptyList(), "응답에서 전화번호를 찾지 못했습니다")
            } else {
                FetchResult(targets, null)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "목록 불러오기 실패", t)
            FetchResult(emptyList(), t.message ?: t.javaClass.simpleName)
        }
    }

    suspend fun sendResults(url: String, targets: List<CallTarget>): Boolean =
        withContext(Dispatchers.IO) {
            if (url.isBlank() || targets.isEmpty()) return@withContext false
            try {
                val results = JSONArray()
                targets.forEach { target ->
                    val obj = JSONObject()
                    obj.put("name", target.name)
                    obj.put("number", target.number)
                    obj.put("status", target.status.name)
                    obj.put("note", target.note)
                    results.put(obj)
                }
                val payload = JSONObject().apply {
                    put("action", "results")
                    put("results", results)
                }.toString()

                val code = postJson(url, payload)
                code in 200..299
            } catch (t: Throwable) {
                Log.w(TAG, "결과 전송 실패", t)
                false
            }
        }

    /**
     * JSON 본문을 POST 한다. Apps Script 웹앱은 POST 에 302 로 답하는 경우가 있어
     * 리다링크를 직접 따라가며 같은 메서드·본문을 다시 보낸다(기본 HttpURLConnection 은 302 에서 GET 으로 바꾸다).
     */
    private fun postJson(url: String, payload: String): Int {
        var current = url
        var attempt = 0
        while (attempt < 6) {
            attempt += 1
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 25000
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
            }
            try {
                connection.outputStream.use { stream ->
                    stream.write(payload.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location.isNullOrBlank()) return code
                    current = location
                    continue
                }
                connection.disconnect()
                return code
            } catch (t: Throwable) {
                connection.disconnect()
                throw t
            }
        }
        return -1
    }

    // ---- 문자 대기열(SMS대기) ----

    data class QueueResult(val jobs: List<SmsJob>, val error: String?)

    /**
     * 서버(구글 시트 Apps Script)에 쌓인 문자 대기 건을 가져온다.
     * GET {웹앱 URL}?action=sms_queue&limit=5&assignee=옥기주&battery_pct=87&is_charging=true
     * 배터리 값은 함께 보내기만 하고(서버 health 에 표시), 응답에는 영향이 없다.
     * assignee(v1.4.0): 담당자 이름. 보내면 시트 SMS대기 의 담당자(J열)가 같은 행만 돌려받는다.
     *   비워 두면 파라미터를 붙이지 않아 예전 앱처럼 전체 대기 행을 받는다.
     * 응답 예: {"jobs":[{"id":"a1","number":"010-1234-5678","name":"홍길동","type":"before_call","text":"..."}]}
     *          또는 배열 [ ... ]
     */
    suspend fun fetchSmsQueue(
        url: String,
        limit: Int = 5,
        batteryPct: Int? = null,
        isCharging: Boolean? = null,
        assignee: String? = null
    ): QueueResult =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) return@withContext QueueResult(emptyList(), "대기열 주소가 비어 있습니다")
            try {
                val builder = StringBuilder(url)
                builder.append(if (url.contains("?")) '&' else '?')
                builder.append("action=sms_queue&limit=").append(limit)
                val assigneeName = assignee?.trim().orEmpty()
                if (assigneeName.isNotEmpty()) {
                    builder.append("&assignee=").append(URLEncoder.encode(assigneeName, "UTF-8"))
                }
                if (batteryPct != null && batteryPct in 0..100) {
                    builder.append("&battery_pct=").append(batteryPct)
                }
                if (isCharging != null) {
                    builder.append("&is_charging=").append(isCharging)
                }
                val fullUrl = builder.toString()
                val connection = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 25000
                    setRequestProperty("Accept", "application/json")
                    instanceFollowRedirects = true
                }
                val code = connection.responseCode
                val body = if (code in 200..299) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }
                connection.disconnect()
                if (code !in 200..299) {
                    return@withContext QueueResult(emptyList(), "HTTP $code ${body.take(120)}")
                }
                QueueResult(parseSmsJobs(body), null)
            } catch (t: Throwable) {
                Log.w(TAG, "문자 대기열 불러오기 실패", t)
                QueueResult(emptyList(), t.message ?: t.javaClass.simpleName)
            }
        }

    fun parseSmsJobs(body: String): List<SmsJob> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array: JSONArray = try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("jobs") ?: obj.optJSONArray("rows") ?: JSONArray()
            } else {
                JSONArray(trimmed)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "문자 대기열 파싱 실패", t)
            return emptyList()
        }

        val out = mutableListOf<SmsJob>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val text = item.optString("text").trim()
            if (text.isEmpty()) continue
            val rawNumber = item.optString("number").ifBlank { item.optString("phone") }
            val number = PhoneNumbers.normalize(rawNumber) ?: continue
            out.add(
                SmsJob(
                    id = item.optString("id"),
                    name = item.optString("name").trim(),
                    number = number,
                    type = item.optString("type").trim(),
                    text = text
                )
            )
        }
        return out
    }

    /**
     * 문자 한 건의 처리 결과를 서버에 돌려준다.
     * POST {웹앱 URL}
     * {"action":"sms_result","id":"a1","status":"sent|failed|sending","note":"..."}
     */
    suspend fun reportSmsResult(url: String, id: String, status: String, note: String): Boolean =
        withContext(Dispatchers.IO) {
            if (url.isBlank() || id.isBlank()) return@withContext false
            try {
                val payload = JSONObject().apply {
                    put("action", "sms_result")
                    put("id", id)
                    put("status", status)
                    put("note", note)
                }.toString()
                postJson(url, payload) in 200..299
            } catch (t: Throwable) {
                Log.w(TAG, "문자 결과 전송 실패", t)
                false
            }
        }

    fun parseTargets(body: String): List<CallTarget> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array: JSONArray = try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("targets")
                    ?: obj.optJSONArray("rows")
                    ?: obj.optJSONArray("data")
                    ?: JSONArray()
            } else {
                JSONArray(trimmed)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "응답 파싱 실패", t)
            return emptyList()
        }

        val out = mutableListOf<CallTarget>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val rawNumber = item.optString("number").ifBlank { item.optString("phone") }
            val number = PhoneNumbers.normalize(rawNumber) ?: continue
            val name = item.optString("name").trim()
            out.add(CallTarget(name, number))
        }
        return out
    }
}
