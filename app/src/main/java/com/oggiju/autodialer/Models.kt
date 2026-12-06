package com.oggiju.autodialer

/** 발신 목록 한 건의 상태 */
enum class CallStatus {
    WAITING,    // 대기
    DIALING,    // 발신 중 (연결 전)
    ACTIVE,     // 연결 중 (상대 응답)
    CONNECTED,  // 연결됨 (통화 완료)
    MISSED,     // 부재
    FAILED      // 발신 실패
}

/** 시트 대기열에서 받아 온 문자 한 건 */
data class SmsJob(
    val id: String,
    val name: String,
    val number: String,
    val type: String,
    val text: String
) {
    val displayName: String
        get() = if (name.isBlank()) number else name
}

/** 발신 목록 한 건 */
data class CallTarget(
    val name: String,
    val number: String,
    var status: CallStatus = CallStatus.WAITING,
    var note: String = ""
) {
    /** 화면에 보여줄 이름 (없으면 번호) */
    val displayName: String
        get() = if (name.isBlank()) number else name
}
