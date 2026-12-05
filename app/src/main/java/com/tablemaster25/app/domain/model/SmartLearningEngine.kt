package com.tablemaster25.app.domain.model

import com.tablemaster25.app.data.local.QuestionHistoryEntity
import com.tablemaster25.app.data.local.TableProgressEntity

data class SmartLearningReport(
    val weakTables: List<Int>,
    val revisionDueTables: List<Int>,
    val slowTables: List<Int>,
    val frequentMistakeFacts: List<String>,
    val overallAccuracyPercent: Int,
    val averageResponseMs: Long,
    val recommendedFocusMessage: String
)

object SmartLearningEngine {

    const val SLOW_RESPONSE_THRESHOLD_MS = 4500L

    fun analyze(
        tableProgress: List<TableProgressEntity>,
        history: List<QuestionHistoryEntity>,
        nowMillis: Long = System.currentTimeMillis()
    ): SmartLearningReport {
        val weakTables = tableProgress
            .filter { it.attemptsCount >= 3 && it.accuracyPercent < 80 }
            .sortedBy { it.accuracyPercent }
            .map { it.tableNumber }

        val revisionDueTables = tableProgress
            .filter {
                it.mastered && (nowMillis > it.nextReviewDueMillis || it.accuracyPercent < 80)
            }
            .map { it.tableNumber }

        val slowByTable = history
            .filter { it.responseTimeMs > SLOW_RESPONSE_THRESHOLD_MS }
            .groupBy { it.tableNumber }
            .entries
            .sortedByDescending { it.value.size }
            .map { it.key }

        val frequentMistakes = history
            .filter { !it.isCorrect }
            .groupBy { "${it.tableNumber} × ${it.multiplier}" }
            .entries
            .sortedByDescending { it.value.size }
            .take(6)
            .map { "${it.key} (${it.value.size}x)" }

        val totalAnswered = history.size
        val totalCorrect = history.count { it.isCorrect }
        val overallAccuracy = if (totalAnswered == 0) {
            val attempts = tableProgress.sumOf { it.attemptsCount }
            val correct = tableProgress.sumOf { it.correctCount }
            if (attempts == 0) 100 else (correct * 100 / attempts)
        } else {
            totalCorrect * 100 / totalAnswered
        }

        val avgResponse = if (history.isEmpty()) 0L else history.map { it.responseTimeMs }.average().toLong()

        val message = when {
            revisionDueTables.isNotEmpty() ->
                "Time for spaced revision on Table ${revisionDueTables.first()} so it stays locked in memory!"
            weakTables.isNotEmpty() ->
                "MATHY recommends practicing Table ${weakTables.first()} to boost your accuracy above 85%."
            slowByTable.isNotEmpty() ->
                "Let's speed up recall on Table ${slowByTable.first()} with a quick Speed Drill!"
            else ->
                "Awesome mastery momentum! Try pushing into higher tables up to 25!"
        }

        return SmartLearningReport(
            weakTables = weakTables,
            revisionDueTables = revisionDueTables,
            slowTables = slowByTable.take(5),
            frequentMistakeFacts = frequentMistakes,
            overallAccuracyPercent = overallAccuracy,
            averageResponseMs = avgResponse,
            recommendedFocusMessage = message
        )
    }

    /**
     * Generates a personalized adaptive revision set prioritizing:
     * 1) Previously missed specific facts
     * 2) Tables due for spaced repetition
     * 3) Weak tables (<80% accuracy)
     * 4) Slow-response facts
     */
    fun buildPersonalizedRevision(
        tableProgress: List<TableProgressEntity>,
        history: List<QuestionHistoryEntity>,
        count: Int = 15,
        nowMillis: Long = System.currentTimeMillis()
    ): List<MathQuestion> {
        val result = mutableListOf<MathQuestion>()
        val usedPairs = mutableSetOf<Pair<Int, Int>>()

        // 1. Reintroduce previously missed questions
        val missedFacts = history
            .filter { !it.isCorrect }
            .groupBy { it.tableNumber to it.multiplier }
            .entries
            .sortedByDescending { it.value.size }
            .map { it.key }

        for ((t, m) in missedFacts) {
            if (result.size >= count) break
            if (usedPairs.add(t to m)) {
                result += MathQuestionGenerator.generateQuestion(t, m)
            }
        }

        // 2. Spaced repetition & weak tables
        val report = analyze(tableProgress, history, nowMillis)
        val priorityTables = (report.revisionDueTables + report.weakTables + report.slowTables).distinct()
        for (table in priorityTables) {
            if (result.size >= count) break
            for (m in (2..12).shuffled()) {
                if (result.size >= count) break
                if (usedPairs.add(table to m)) {
                    result += MathQuestionGenerator.generateQuestion(table, m)
                }
            }
        }

        // 3. Fill remaining with balanced review across explored tables
        val explored = tableProgress.filter { it.attemptsCount > 0 }.map { it.tableNumber }.ifEmpty { (2..12).toList() }
        var guard = 0
        while (result.size < count && guard < 100) {
            guard++
            val t = explored.random()
            val m = (1..12).random()
            if (usedPairs.add(t to m)) {
                result += MathQuestionGenerator.generateQuestion(t, m)
            }
        }
        return result.shuffled()
    }
}
