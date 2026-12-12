package com.tapuseai.security

/**
 * Local deterministic OTP / verification-code redactor executed BEFORE any UI tree,
 * OCR text, scratchpad, notification body, or summary leaves the device for an LLM API.
 *
 * Replaces 4-8 digit (and grouped 3+3 / prefixed G-123456) verification codes with
 * [REDACTED_OTP] while preserving normal numbers (coordinates, dates, screen dimensions,
 * step counters, game stamina numbers, etc.).
 */
object OtpRedactor {

    const val REDACTED_OTP = "[REDACTED_OTP]"
    const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"

    data class RedactionResult(
        val redactedText: String,
        val redactionCount: Int
    ) {
        val hadRedactions: Boolean get() = redactionCount > 0
    }

    private const val OTP_KEYWORDS =
        "(?:验证码|校验码|动态码|安全码|动态口令|一次性密码|登录码|确认码|短信码|交易码|支付码|" +
            "otp|one[-\\s]?time\\s*(?:pass(?:code|word)|code|pin)|verification\\s*code|" +
            "security\\s*code|auth(?:entication)?\\s*code|login\\s*code|sign[-\\s]?in\\s*code|" +
            "access\\s*code|whatsapp\\s*code|telegram\\s*code|passcode|" +
            "2fa(?:\\s*code)?|mfa(?:\\s*code)?|sms\\s*code|confirm(?:ation)?\\s*code|" +
            "tac(?:\\s*code)?|pin\\s*code|" +
            "your\\s+(?!(?:zip|postal|area|country|promo|coupon|referral|error|status|exit|http|source)\\b)(?:[A-Za-z0-9-]{1,14}\\s+){0,2}code|" +
            "(?:use|enter)\\s+(?:this\\s+)?code)"

    // Pattern 1: Prefix-tagged Google/SMS style codes like G-482910 (always high precision)
    private val PREFIXED_OTP_REGEX = Regex(
        pattern = "(?<![A-Za-z0-9])G-\\d{6}(?!\\d)"
    )

    private val OTP_KEYWORD_REGEX = Regex(
        pattern = OTP_KEYWORDS,
        option = RegexOption.IGNORE_CASE
    )

    private val CANDIDATE_CODE_REGEX = Regex(
        pattern = "(?<![\\dA-Za-z/\\[])((?:[A-Za-z]-)?(?:\\d{3}[-\\s]\\d{3}|\\d{4,8}))(?!\\d)"
    )

    private const val SAME_LINE_SCAN_WINDOW_CHARS = 56

    // Pattern 2b: Multi-line label followed by OTP at the start of the next line
    // (e.g. Gmail/SMS notifications where title="Verification code" and body="482910",
    // EditText hint+text pairs, or vertically stacked OCR lines).
    private val MULTILINE_LABEL_OTP_REGEX = Regex(
        pattern = "($OTP_KEYWORDS(?:[^\\n\\r\\d]|\\d{1,3}(?!\\d)){0,24}?\\r?\\n[ \\t]*)((?:[A-Za-z]-)?(?:\\d{3}[-\\s]\\d{3}|\\d{4,8}))(?!\\d)",
        option = RegexOption.IGNORE_CASE
    )

    // Pattern 3: Code BEFORE keyword (within 32 non-newline chars)
    // e.g. "482910 is your DBS verification code", "839 201 为本次登录验证码", "482910 is your code"
    private val CODE_BEFORE_KEYWORD_REGEX = Regex(
        pattern = "(?<![A-Za-z0-9/\\[])((?:[A-Za-z]-)?(?:\\d{3}[-\\s]\\d{3}|\\d{4,8}))((?:[^\\n\\r\\d]|\\d{1,3}(?!\\d)){1,32}?$OTP_KEYWORDS)",
        option = RegexOption.IGNORE_CASE
    )

    // Pattern 4: Explicit labeled password/PIN values like "交易密码：123456" or "PIN: 4829"
    private val LABELED_PIN_REGEX = Regex(
        pattern = "((?:支付密码|交易密码|取款密码|登录密码|\\bpin)\\s*[:：=]\\s*)(\\d{4,8})(?!\\d)",
        option = RegexOption.IGNORE_CASE
    )

    fun redact(input: String): RedactionResult {
        if (input.isEmpty()) return RedactionResult(input, 0)
        var count = 0
        var current = input

        current = PREFIXED_OTP_REGEX.replace(current) {
            count++
            REDACTED_OTP
        }

        val sameLineResult = redactKeywordBeforeCodeSameLine(current)
        current = sameLineResult.redactedText
        count += sameLineResult.redactionCount

        current = MULTILINE_LABEL_OTP_REGEX.replace(current) { m ->
            val codeGroup = m.groups[2]!!
            if (isLikelyNonOtpNumber(codeGroup.value, current, codeGroup.range.first, codeGroup.range.last)) {
                m.value
            } else {
                count++
                m.groupValues[1] + REDACTED_OTP
            }
        }

        current = CODE_BEFORE_KEYWORD_REGEX.replace(current) { m ->
            val codeGroup = m.groups[1]!!
            if (isLikelyNonOtpNumber(codeGroup.value, current, codeGroup.range.first, codeGroup.range.last)) {
                m.value
            } else {
                count++
                REDACTED_OTP + m.groupValues[2]
            }
        }

        current = LABELED_PIN_REGEX.replace(current) { m ->
            count++
            m.groupValues[1] + REDACTED_OTP
        }

        return RedactionResult(redactedText = current, redactionCount = count)
    }

    /**
     * Scans each OTP keyword on a line and redacts the first valid OTP code following it
     * within the same sentence/line, skipping non-OTP numbers (e.g. currency amounts like
     * "$1000.00" or "SGD 1200.00", ISO dates like "2026-12-13", dimensions) without consuming
     * the keyword and leaking a subsequent OTP code.
     */
    private fun redactKeywordBeforeCodeSameLine(input: String): RedactionResult {
        val keywords = OTP_KEYWORD_REGEX.findAll(input).toList()
        if (keywords.isEmpty()) return RedactionResult(input, 0)

        val replacements = mutableListOf<IntRange>()
        var minAllowedStart = 0

        for ((idx, kw) in keywords.withIndex()) {
            if (kw.range.first < minAllowedStart) continue
            val windowStart = kw.range.last + 1
            if (windowStart >= input.length) break

            val nextKwStart = keywords.getOrNull(idx + 1)?.range?.first ?: input.length
            val hardLimit = minOf(input.length, nextKwStart, windowStart + SAME_LINE_SCAN_WINDOW_CHARS)
            val scanEnd = findClauseEnd(input, windowStart, hardLimit)
            if (scanEnd <= windowStart) continue

            val segment = input.substring(windowStart, scanEnd)
            if (segment.contains(REDACTED_OTP)) continue

            for (cand in CANDIDATE_CODE_REGEX.findAll(segment)) {
                val grp = cand.groups[1] ?: continue
                val absStart = windowStart + grp.range.first
                val absEnd = windowStart + grp.range.last
                if (!isLikelyNonOtpNumber(grp.value, input, absStart, absEnd)) {
                    replacements.add(absStart..absEnd)
                    minAllowedStart = absEnd + 1
                    break
                }
            }
        }

        if (replacements.isEmpty()) return RedactionResult(input, 0)

        val sb = StringBuilder(input.length + replacements.size * REDACTED_OTP.length)
        var cursor = 0
        for (range in replacements) {
            sb.append(input, cursor, range.first)
            sb.append(REDACTED_OTP)
            cursor = range.last + 1
        }
        sb.append(input, cursor, input.length)
        return RedactionResult(redactedText = sb.toString(), redactionCount = replacements.size)
    }

    private fun findClauseEnd(text: String, start: Int, limit: Int): Int {
        var i = start
        while (i < limit) {
            val ch = text[i]
            if (ch == '\n' || ch == '\r' || ch == '。' || ch == '！' || ch == '？' || ch == ';' || ch == '；') {
                return i
            }
            // Treat '.' as a sentence boundary unless it is a decimal point (e.g. 1200.00)
            if (ch == '.' && !(i + 1 < text.length && text[i + 1].isDigit())) {
                return i
            }
            i++
        }
        return limit
    }

    fun redactText(input: String): String = redact(input).redactedText

    fun containsOtp(input: String): Boolean = redact(input).hadRedactions

    /**
     * Avoids redacting accidental 4-digit calendar years when embedded in an ISO date
     * (e.g. "2026-12-13"), screen dimensions (e.g. "1600x900"), ratios/fractions ("500/500"),
     * or currency decimals ("$1000.00").
     * [codeStart] and [codeEnd] are exact inclusive indices of the matched code group in [full].
     */
    private fun isLikelyNonOtpNumber(code: String, full: String, codeStart: Int, codeEnd: Int): Boolean {
        val afterIdx = codeEnd + 1
        if (afterIdx < full.length) {
            val nextCh = full[afterIdx]
            if (nextCh == 'x' || nextCh == 'X' || nextCh == '×' || nextCh == '/') return true
            if (code.length == 4 && nextCh == '-' && afterIdx + 2 < full.length &&
                full[afterIdx + 1].isDigit() && full[afterIdx + 2].isDigit()
            ) {
                return true
            }
            if (nextCh == '.' && afterIdx + 2 < full.length &&
                full[afterIdx + 1].isDigit() && full[afterIdx + 2].isDigit()
            ) {
                return true
            }
        }
        val beforeIdx = codeStart - 1
        if (beforeIdx >= 0) {
            val prevCh = full[beforeIdx]
            if (prevCh == 'x' || prevCh == 'X' || prevCh == '×' || prevCh == '$' || prevCh == '¥' || prevCh == '€' || prevCh == '£') {
                return true
            }
        }
        return false
    }
}
