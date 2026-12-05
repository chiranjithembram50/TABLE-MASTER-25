package com.tablemaster25.app

import com.tablemaster25.app.data.local.QuestionHistoryEntity
import com.tablemaster25.app.data.local.TableProgressEntity
import com.tablemaster25.app.domain.model.MasteryStatus
import com.tablemaster25.app.domain.model.SmartLearningEngine
import com.tablemaster25.app.domain.model.SpacedRepetitionScheduler
import org.junit.Assert.*
import org.junit.Test

class SpacedRepetitionAndSmartLearningTest {

    @Test
    fun tableNeedsRevisionAfterSpacedRepetitionWindowExpires() {
        val now = 1_700_000_000_000L
        val duePast = now - 60_000L
        val status = SpacedRepetitionScheduler.evaluateStatus(
            basicPassed = true,
            randomPassed = true,
            reversePassed = true,
            timedPassed = true,
            finalExamAccuracy = 95,
            nextReviewDueMillis = duePast,
            recentAccuracy = 92,
            nowMillis = now
        )
        assertEquals(MasteryStatus.NEEDS_REVISION, status)
    }

    @Test
    fun tableRequires90PercentFinalExamForMastery() {
        val now = 1_700_000_000_000L
        val status = SpacedRepetitionScheduler.evaluateStatus(
            basicPassed = true,
            randomPassed = true,
            reversePassed = true,
            timedPassed = true,
            finalExamAccuracy = 85,
            nextReviewDueMillis = now + 86_400_000L,
            recentAccuracy = 88,
            nowMillis = now
        )
        assertEquals(MasteryStatus.IN_PROGRESS, status)
    }

    @Test
    fun smartLearningEngineIdentifiesWeakAndSlowTablesAndBuildsRevision() {
        val now = 1_700_000_000_000L
        val progress = listOf(
            TableProgressEntity(tableNumber = 17, attemptsCount = 10, correctCount = 5, accuracyPercent = 50),
            TableProgressEntity(tableNumber = 7, attemptsCount = 10, correctCount = 9, accuracyPercent = 90)
        )
        val history = listOf(
            QuestionHistoryEntity(tableNumber = 17, multiplier = 8, userAnswer = 132, correctAnswer = 136, isCorrect = false, responseTimeMs = 6200, modeName = "Practice"),
            QuestionHistoryEntity(tableNumber = 19, multiplier = 6, userAnswer = 114, correctAnswer = 114, isCorrect = true, responseTimeMs = 7000, modeName = "Practice")
        )

        val report = SmartLearningEngine.analyze(progress, history, now)
        assertTrue(report.weakTables.contains(17))
        assertTrue(report.slowTables.contains(17))
        assertTrue(report.frequentMistakeFacts.any { it.startsWith("17 × 8") })

        val revision = SmartLearningEngine.buildPersonalizedRevision(progress, history, count = 10, nowMillis = now)
        assertEquals(10, revision.size)
        assertTrue(revision.any { it.tableNumber == 17 && it.multiplier == 8 })
    }
}
