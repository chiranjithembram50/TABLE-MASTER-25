package com.tablemaster25.app

import com.tablemaster25.app.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class MathEngineTest {

    @Test
    fun allTables1To25ProduceExactAnswersAndDistinctOptions() {
        for (table in 1..25) {
            for (mult in 1..20) {
                val q = MathQuestionGenerator.generateQuestion(table, mult)
                assertEquals(table * mult, q.answer)
                assertEquals(table * mult, q.expectedNumericAnswer)
                assertEquals(4, q.options.size)
                assertEquals(4, q.options.distinct().size)
                assertTrue(q.options.contains(table * mult))
            }
        }
    }

    @Test
    fun reverseQuestionAcceptsValidFactorPairs() {
        val q = MathQuestionGenerator.generateQuestion(12, 12, QuestionType.REVERSE_FACTORS)
        assertEquals("144 = ? × ?", q.promptText)
        assertTrue(q.isCorrectReversePair(12, 12))
        assertTrue(q.isCorrectReversePair(16, 9))
        assertFalse(q.isCorrectReversePair(10, 14))
        assertEquals(4, q.reverseOptions.size)
        assertTrue(q.reverseOptions.any { (a, b) -> a * b == 144 })
    }

    @Test
    fun divisionQuestionPromptAndExpectedAnswerMatch() {
        val q = MathQuestionGenerator.generateQuestion(17, 8, QuestionType.DIVISION)
        assertEquals("136 ÷ 17 = ?", q.promptText)
        assertEquals(8, q.expectedNumericAnswer)
        assertTrue(q.options.contains(8))
    }

    @Test
    fun mathyHintProvidesHelpfulBreakdownForHigherTables() {
        val q = MathQuestionGenerator.generateQuestion(17, 8)
        val hint = MathQuestionGenerator.buildMathyHint(q)
        assertTrue(hint.contains("10 + 7"))
    }
}
