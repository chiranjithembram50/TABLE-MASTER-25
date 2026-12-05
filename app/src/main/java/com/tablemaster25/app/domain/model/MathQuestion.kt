package com.tablemaster25.app.domain.model

import kotlin.math.abs
import kotlin.random.Random

enum class QuestionType {
    MULTIPLICATION,
    REVERSE_FACTORS,
    DIVISION
}

enum class DifficultyTier {
    EASY,      // Tables 1..10, multipliers 1..10
    MEDIUM,    // Tables 6..15, multipliers 2..12
    HARD,      // Tables 11..25, multipliers 3..15
    EXPERT     // Tables 16..25, multipliers 4..20
}

data class MathQuestion(
    val id: String,
    val tableNumber: Int,
    val multiplier: Int,
    val answer: Int,
    val type: QuestionType = QuestionType.MULTIPLICATION,
    val options: List<Int> = emptyList(),
    val reverseOptions: List<Pair<Int, Int>> = emptyList(),
    val difficulty: DifficultyTier = DifficultyTier.EASY
) {
    val promptText: String
        get() = when (type) {
            QuestionType.MULTIPLICATION -> "$tableNumber × $multiplier = ?"
            QuestionType.REVERSE_FACTORS -> "$answer = ? × ?"
            QuestionType.DIVISION -> "$answer ÷ $tableNumber = ?"
        }

    val expectedNumericAnswer: Int
        get() = when (type) {
            QuestionType.MULTIPLICATION -> answer
            QuestionType.DIVISION -> multiplier
            QuestionType.REVERSE_FACTORS -> answer
        }

    fun isCorrectReversePair(a: Int, b: Int): Boolean {
        return a in 1..25 && b in 1..25 && a * b == answer
    }
}

object MathQuestionGenerator {

    fun generateQuestion(
        table: Int,
        multiplier: Int,
        type: QuestionType = QuestionType.MULTIPLICATION,
        seedRandom: Random = Random.Default
    ): MathQuestion {
        val t = table.coerceIn(1, 25)
        val m = multiplier.coerceIn(1, 20)
        val ans = t * m
        val difficulty = when {
            t <= 10 && m <= 10 -> DifficultyTier.EASY
            t <= 15 && m <= 12 -> DifficultyTier.MEDIUM
            t <= 20 || m <= 15 -> DifficultyTier.HARD
            else -> DifficultyTier.EXPERT
        }

        val options = if (type == QuestionType.DIVISION) {
            generateNumericOptions(m, t, seedRandom)
        } else {
            generateNumericOptions(ans, t, seedRandom)
        }

        val reverseOptions = if (type == QuestionType.REVERSE_FACTORS) {
            generateReverseOptions(t, m, ans, seedRandom)
        } else {
            emptyList()
        }

        return MathQuestion(
            id = "${t}_${m}_${type.name}_${seedRandom.nextInt(100000)}",
            tableNumber = t,
            multiplier = m,
            answer = ans,
            type = type,
            options = options,
            reverseOptions = reverseOptions,
            difficulty = difficulty
        )
    }

    fun generateForTier(
        tier: DifficultyTier,
        type: QuestionType = QuestionType.MULTIPLICATION,
        maxMultiplier: Int = 10,
        seedRandom: Random = Random.Default
    ): MathQuestion {
        val tableRange = when (tier) {
            DifficultyTier.EASY -> 1..10
            DifficultyTier.MEDIUM -> 6..15
            DifficultyTier.HARD -> 11..20
            DifficultyTier.EXPERT -> 16..25
        }
        val multRange = when (tier) {
            DifficultyTier.EASY -> 1..maxMultiplier.coerceAtLeast(10)
            DifficultyTier.MEDIUM -> 2..maxMultiplier.coerceAtLeast(10)
            DifficultyTier.HARD -> 3..maxMultiplier.coerceAtLeast(12)
            DifficultyTier.EXPERT -> 4..maxMultiplier.coerceAtLeast(15)
        }
        return generateQuestion(
            table = tableRange.random(seedRandom),
            multiplier = multRange.random(seedRandom),
            type = type,
            seedRandom = seedRandom
        )
    }

    fun generateBatch(
        tables: IntRange = 1..25,
        count: Int = 10,
        maxMultiplier: Int = 10,
        allowReverse: Boolean = false,
        allowDivision: Boolean = false,
        seedRandom: Random = Random.Default
    ): List<MathQuestion> {
        val pool = mutableListOf<Pair<Int, Int>>()
        for (t in tables) {
            for (m in 1..maxMultiplier.coerceIn(1, 20)) {
                pool += t to m
            }
        }
        pool.shuffle(seedRandom)
        return pool.take(count).mapIndexed { idx, (t, m) ->
            val type = when {
                allowReverse && idx % 4 == 2 -> QuestionType.REVERSE_FACTORS
                allowDivision && idx % 4 == 3 -> QuestionType.DIVISION
                else -> QuestionType.MULTIPLICATION
            }
            generateQuestion(t, m, type, seedRandom)
        }
    }

    /**
     * Generates plausible distractors (off-by-table, off-by-1, digit-swapped, nearby values)
     * so multiple choice modes test real recall rather than trivial guessing.
     */
    fun generateNumericOptions(
        correct: Int,
        table: Int,
        random: Random = Random.Default
    ): List<Int> {
        val distractors = linkedSetOf<Int>()
        val candidates = listOf(
            correct + table,
            (correct - table).coerceAtLeast(1),
            correct + 1,
            (correct - 1).coerceAtLeast(1),
            correct + 2,
            (correct - 2).coerceAtLeast(1),
            correct + 10,
            (correct - 10).coerceAtLeast(1),
            correct + random.nextInt(3, 9),
            (correct - random.nextInt(3, 9)).coerceAtLeast(1)
        ).shuffled(random)

        for (c in candidates) {
            if (c != correct && c > 0) {
                distractors.add(c)
            }
            if (distractors.size >= 3) break
        }
        var offset = 3
        while (distractors.size < 3) {
            val fallback = correct + offset
            if (fallback != correct) distractors.add(fallback)
            offset++
        }
        return (distractors.take(3) + correct).shuffled(random)
    }

    private fun generateReverseOptions(
        table: Int,
        mult: Int,
        answer: Int,
        random: Random
    ): List<Pair<Int, Int>> {
        val correctPair = table to mult
        val result = linkedSetOf(correctPair)
        val offsets = listOf(-1 to 1, 1 to -1, 0 to 1, 1 to 0, -1 to 0, 0 to -1, 2 to -1, -2 to 1)
        for ((dt, dm) in offsets.shuffled(random)) {
            val candT = (table + dt).coerceIn(1, 25)
            val candM = (mult + dm).coerceIn(1, 20)
            if (candT * candM != answer) {
                result.add(candT to candM)
            }
            if (result.size >= 4) break
        }
        var extra = 1
        while (result.size < 4) {
            val candT = ((table + extra) % 25) + 1
            val candM = ((mult + extra) % 12) + 1
            if (candT * candM != answer) {
                result.add(candT to candM)
            }
            extra++
        }
        return result.toList().shuffled(random)
    }

    /**
     * Produces an intuitive mental-math hint from MATHY!
     */
    fun buildMathyHint(question: MathQuestion): String {
        val a = question.tableNumber
        val b = question.multiplier
        if (question.type == QuestionType.DIVISION) {
            return "Think backwards! What number times $a gives ${question.answer}?"
        }
        if (question.type == QuestionType.REVERSE_FACTORS) {
            return "Break ${question.answer} into friendly factors. Try dividing by ${listOf(2, 3, 5, 10, 12).firstOrNull { question.answer % it == 0 } ?: a}!"
        }
        return when {
            b == 1 -> "Anything multiplied by 1 stays itself: $a × 1 = $a!"
            b == 10 -> "Just add a zero to $a → ${a}0!"
            b == 5 -> "Multiply $a × 10 = ${a * 10}, then take half = ${a * 5}!"
            b == 9 -> "Multiply $a × 10 = ${a * 10}, then subtract $a = ${a * 10 - a}!"
            b == 11 && a < 10 -> "Repeat the digit $a twice → $a$a!"
            a == 25 -> "Think of quarters! Four 25s make 100. Split $b into groups of 4!"
            a > 10 -> {
                val tens = (a / 10) * 10
                val ones = a % 10
                "Split $a into $tens + $ones: ($tens × $b) + ($ones × $b) = ${tens * b} + ${ones * b}!"
            }
            b > 10 -> {
                val tens = (b / 10) * 10
                val ones = b % 10
                "Split $b into $tens + $ones: ($a × $tens) + ($a × $ones) = ${a * tens} + ${a * ones}!"
            }
            abs(a - b) == 0 -> "Square number! Try (${a - 1} × ${a + 1}) + 1 or count $a groups of $a!"
            else -> "Double check by breaking it down: $a × ${b - 1} = ${a * (b - 1)}, then add $a!"
        }
    }
}
