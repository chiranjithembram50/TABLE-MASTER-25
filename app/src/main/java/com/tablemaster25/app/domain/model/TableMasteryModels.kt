package com.tablemaster25.app.domain.model

enum class TableLevel(
    val levelNumber: Int,
    val title: String,
    val tableRange: IntRange,
    val badgeColorHex: Long
) {
    LEVEL_1(1, "Starter Tables (1–5)", 1..5, 0xFF06D6A0),
    LEVEL_2(2, "Core Builders (6–10)", 6..10, 0xFF4CC9F0),
    LEVEL_3(3, "Teen Explorers (11–15)", 11..15, 0xFFFFD166),
    LEVEL_4(4, "Power Multipliers (16–20)", 16..20, 0xFFF77F00),
    LEVEL_5(5, "Grandmaster (21–25)", 21..25, 0xFFE63946);

    companion object {
        fun forTable(table: Int): TableLevel = entries.first { table in it.tableRange }
    }
}

enum class TableStage(val title: String, val requiredAccuracy: Int) {
    BASIC_PRACTICE("Basic Practice", 80),
    RANDOM_PRACTICE("Random Order", 85),
    REVERSE_DIVISION("Reverse & Division", 85),
    TIMED_DRILL("Timed Speed Drill", 85),
    FINAL_MASTERY_EXAM("Final Mastery Exam", 90)
}

enum class MasteryStatus {
    NOT_STARTED,
    IN_PROGRESS,
    MASTERED,
    NEEDS_REVISION
}

/**
 * Spaced-repetition intervals in hours after mastery exam pass.
 * A table does NOT remain permanently mastered from a single pass;
 * it enters NEEDS_REVISION when nextReviewDueMillis elapses or accuracy drops.
 */
object SpacedRepetitionScheduler {
    private val reviewIntervalsDays = listOf(1L, 3L, 7L, 14L, 30L)

    fun nextReviewTimestamp(
        currentRevisionCount: Int,
        passedWithAccuracy: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): Long {
        val effectiveCount = if (passedWithAccuracy >= 95) {
            currentRevisionCount.coerceIn(0, reviewIntervalsDays.lastIndex)
        } else {
            (currentRevisionCount - 1).coerceIn(0, reviewIntervalsDays.lastIndex)
        }
        val days = reviewIntervalsDays[effectiveCount]
        return nowMillis + days * 24L * 60L * 60L * 1000L
    }

    fun evaluateStatus(
        basicPassed: Boolean,
        randomPassed: Boolean,
        reversePassed: Boolean,
        timedPassed: Boolean,
        finalExamAccuracy: Int,
        nextReviewDueMillis: Long,
        recentAccuracy: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): MasteryStatus {
        val allStagesCleared = basicPassed && randomPassed && reversePassed && timedPassed && finalExamAccuracy >= 90
        return when {
            allStagesCleared && (nowMillis > nextReviewDueMillis || recentAccuracy < 80) ->
                MasteryStatus.NEEDS_REVISION
            allStagesCleared ->
                MasteryStatus.MASTERED
            basicPassed || randomPassed || reversePassed || timedPassed || finalExamAccuracy > 0 ->
                MasteryStatus.IN_PROGRESS
            else ->
                MasteryStatus.NOT_STARTED
        }
    }
}
