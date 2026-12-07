package com.flashon.wallet.core

import kotlin.math.abs

/**
 * What one SMS is, for the iPhone's notifications of the other messages (the wallet ones have their own):
 * a code (OTP), a person, or a service / offer. And the code itself, written big and copied from there.
 */
object SmsKind {
    const val WALLET = "w"
    const val CODE = "o"
    const val PERSON = "p"
    const val SERVICE = "s"

    /** Words a code message has (same list as the messages screen's 🔑 filter, plus a few). */
    private val WORD = Regex("otp|code|pin\\b|كود|رمز|verification|verify|تحقق|التحقق|تفعيل|passcode|password|كلمة المرور|كلمه المرور|كلمة السر|الرقم السري المؤقت|الرقم السري", RegexOption.IGNORE_CASE)
    /** 4 to 8 digits standing alone: not part of a longer number, a phone number, a price with a dot. */
    private val NUM = Regex("(?<![\\d.,])\\d{4,8}(?![\\d]|[.,]\\d)")
    /** A number right before one of these is money, not a code ("خصم 1500 جنيه"). */
    private val MONEY_AFTER = Regex("^\\s*(?:جنيه|جنية|ج\\.م|ج(?![\\p{L}])|egp|le(?![\\p{L}])|pound|دولار|ريال|نقطة|نقطه|point|دقيقة|دقايق|دقائق|ساعة|minute|min(?![\\p{L}])|ميجا|جيجا|mb|gb|%)", RegexOption.IGNORE_CASE)
    /** …or right after one of these. */
    private val MONEY_BEFORE = Regex("(?<![\\p{L}])(?:بقيمة|بقيمه|مبلغ|egp|le|ج\\.م)\\s*:?\\s*$", RegexOption.IGNORE_CASE)

    /** The code in a code message ("Your OTP is 482913" → "482913"), or null if it isn't one. */
    fun code(body: String): String? {
        val n = Parser.normalize(body)
        val words = WORD.findAll(n).map { it.range.first }.toList()
        if (words.isEmpty()) return null
        val nums = NUM.findAll(n).filter { m ->
            val after = n.substring(m.range.last + 1, minOf(n.length, m.range.last + 13))
            val before = n.substring(maxOf(0, m.range.first - 14), m.range.first)
            !MONEY_AFTER.containsMatchIn(after) && !MONEY_BEFORE.containsMatchIn(before)
        }.toList()
        if (nums.isEmpty()) return null
        // the number closest to the word "code" (a message can have a date or a price too)
        return nums.minByOrNull { m -> words.minOf { w -> abs(w - m.range.first) } }?.value
    }

    /** w = wallet (has its own notifications), o = code, p = a person (a phone number), s = a service or an offer. */
    fun kind(sender: String, body: String): String {
        if (Parser.walletOf(sender, Parser.normalize(body)) != null) return WALLET
        if (code(body) != null) return CODE
        val digits = sender.count { it.isDigit() }
        // a person writes from a full number; short numbers like 6060 and names like "Vodafone" are services
        if (digits >= 8 && sender.none { it.isLetter() }) return PERSON
        return SERVICE
    }
}
