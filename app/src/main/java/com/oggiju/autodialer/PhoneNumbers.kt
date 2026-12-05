package com.oggiju.autodialer

/**
 * 번호 문자열 처리 유틸.
 * 개인정보는 저장/전송하지 않고, 사용자가 붙여넣은 목록만 메모리에서 다룬다.
 */
object PhoneNumbers {

    /**
     * 전화번호 문자열을 발신 가능한 숫자 형태로 정리한다.
     * 예: "010-1234-5678" -> "01012345678", "+82 10-1234-5678" -> "01012345678"
     * 숫자가 7자리 미만이면 null.
     */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val digits = trimmed.filter { it.isDigit() }
        if (digits.length < 7) return null
        var number = digits
        if (trimmed.startsWith("+")) {
            if (number.startsWith("82")) {
                number = "0" + number.substring(2)
            }
        }
        return number
    }

    /** 이름 없이 번호만 있는지 비교하기 위한 정규화 (앞자리 0 유지) */
    fun sameNumber(a: String?, b: String?): Boolean {
        val na = a?.filter { it.isDigit() } ?: return false
        val nb = b?.filter { it.isDigit() } ?: return false
        if (na.isEmpty() || nb.isEmpty()) return false
        return na == nb || na.takeLast(9) == nb.takeLast(9)
    }

    /**
     * 여러 줄 텍스트를 발신 목록으로 변환한다.
     * 한 줄에 "이름 전화번호", "전화번호", "1. 이름 전화번호" 형태를 모두 허용한다.
     */
    fun parseList(text: String): List<CallTarget> {
        val result = mutableListOf<CallTarget>()
        text.lineSequence().forEach { rawLine ->
            var line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            // "1." "2)" 같은 앞 번호 제거
            line = line.replaceFirst(Regex("^\\d{1,3}[.)\\]]\\s*"), "").trim()
            if (line.isEmpty()) return@forEach

            val tokens = line.split(Regex("[\\s,;|\\t]+")).filter { it.isNotBlank() }
            var numberIndex = -1
            var number = ""
            for ((index, token) in tokens.withIndex()) {
                val normalized = normalize(token)
                if (normalized != null) {
                    numberIndex = index
                    number = normalized
                    break
                }
            }
            if (numberIndex < 0) {
                val normalized = normalize(line)
                if (normalized != null) result.add(CallTarget("", normalized))
                return@forEach
            }
            val name = tokens
                .filterIndexed { index, _ -> index != numberIndex }
                .joinToString(" ")
                .trim()
            result.add(CallTarget(name, number))
        }
        return result
    }

    /** 목록을 다시 편집창에 채울 수 있는 텍스트로 만든다. */
    fun toEditableText(targets: List<CallTarget>): String =
        targets.joinToString("\n") { target ->
            if (target.name.isBlank()) target.number else "${target.name} ${target.number}"
        }
}
