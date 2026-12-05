package com.tablemaster25.app.domain.model

import java.util.Locale

/**
 * Converts numbers to spoken English words for Speak & Solve TTS prompts,
 * and parses spoken speech-recognition transcripts back to integers.
 */
object SpokenNumberParser {

    private val ones = mapOf(
        "zero" to 0, "oh" to 0, "one" to 1, "two" to 2, "to" to 2, "too" to 2,
        "three" to 3, "four" to 4, "for" to 4, "five" to 5, "six" to 6,
        "seven" to 7, "eight" to 8, "ate" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14,
        "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18,
        "nineteen" to 19
    )

    private val tens = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fourty" to 40,
        "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90
    )

    private val onesNames = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen"
    )

    private val tensNames = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
    )

    fun formatQuestionForSpeech(table: Int, multiplier: Int): String {
        return "What is ${numberToWords(table)} multiplied by ${numberToWords(multiplier)}?"
    }

    fun numberToWords(n: Int): String {
        if (n < 0) return "minus ${numberToWords(-n)}"
        if (n < 20) return onesNames[n]
        if (n < 100) {
            val t = tensNames[n / 10]
            val o = n % 10
            return if (o == 0) t else "$t-$o".replace("-$o", " ${onesNames[o]}")
        }
        if (n < 1000) {
            val h = "${onesNames[n / 100]} hundred"
            val rem = n % 100
            return if (rem == 0) h else "$h ${numberToWords(rem)}"
        }
        return n.toString()
    }

    fun parseSpokenAnswer(transcript: String): Int? {
        val cleaned = transcript
            .lowercase(Locale.US)
            .replace("-", " ")
            .replace(",", "")
            .trim()
        if (cleaned.isEmpty()) return null

        // Direct digit extraction first (Android SpeechRecognizer often returns "161")
        Regex("""\b\d{1,4}\b""").find(cleaned)?.let { match ->
            return match.value.toIntOrNull()
        }

        val tokens = cleaned
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() && it != "and" && it != "is" && it != "equals" && it != "a" }

        if (tokens.isEmpty()) return null

        var total = 0
        var current = 0
        var recognizedAny = false

        for (token in tokens) {
            when {
                ones.containsKey(token) -> {
                    current += ones.getValue(token)
                    recognizedAny = true
                }
                tens.containsKey(token) -> {
                    current += tens.getValue(token)
                    recognizedAny = true
                }
                token == "hundred" -> {
                    if (current == 0) current = 1
                    current *= 100
                    recognizedAny = true
                }
                token == "thousand" -> {
                    if (current == 0) current = 1
                    total += current * 1000
                    current = 0
                    recognizedAny = true
                }
            }
        }
        return if (recognizedAny) total + current else null
    }
}
