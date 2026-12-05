package com.tablemaster25.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.tablemaster25.app.domain.model.*
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import com.tablemaster25.app.ui.components.NumericKeypad
import kotlinx.coroutines.delay
import java.util.Locale

// E. SPEAK AND SOLVE
@Composable
fun SpeakAndSolveGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var question by remember { mutableStateOf(MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM)) }
    var spokenTranscript by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }
    var isListening by remember { mutableStateOf(false) }
    var score by remember { mutableIntStateOf(0) }
    var streak by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("Tap Speak to answer aloud, or type with the keypad!") }
    var mood by remember { mutableStateOf(MathyMood.HAPPY) }

    val recognizer = remember {
        if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context) else null
    }

    DisposableEffect(Unit) {
        onDispose { recognizer?.destroy() }
    }

    fun evaluateNumericAnswer(ans: Int) {
        val ok = ans == question.expectedNumericAnswer
        vm.recordAnswer(question.tableNumber, question.multiplier, ans, question.expectedNumericAnswer, ok, 2500L, "Speak & Solve")
        if (ok) {
            streak++
            score += 20 + streak * 5
            vm.recordGameFinished(GameModeId.SPEAK_AND_SOLVE.name, score, streak)
            feedback = "Heard $ans — Correct! Great voice recall!"
            mood = MathyMood.CELEBRATE
        } else {
            streak = 0
            feedback = "Got $ans, expected ${question.expectedNumericAnswer}. ${MathQuestionGenerator.buildMathyHint(question)}"
            mood = MathyMood.ENCOURAGE
        }
        manualInput = ""
        question = MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM)
    }

    fun startSpeechCapture() {
        if (recognizer == null) {
            feedback = "Speech recognition unavailable on this device — use keypad below!"
            return
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { isListening = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { isListening = false }
            override fun onError(error: Int) {
                isListening = false
                feedback = "Didn't catch that clearly — tap Speak again or use keypad."
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val text = matches.firstOrNull().orEmpty()
                spokenTranscript = text
                val parsed = SpokenNumberParser.parseSpokenAnswer(text)
                if (parsed != null) {
                    evaluateNumericAnswer(parsed)
                } else {
                    feedback = "Heard \"$text\" — please say the number or use keypad."
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
        }
        recognizer.startListening(intent)
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startSpeechCapture() else feedback = "Mic permission declined — manual keypad works anytime!"
    }

    LaunchedEffect(question.id) {
        vm.tts.speak(SpokenNumberParser.formatQuestionForSpeech(question.tableNumber, question.multiplier))
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        GameTopBar(
            title = "Speak & Solve",
            onBack = onBack,
            trailing = {
                IconButton(onClick = {
                    vm.tts.speak(SpokenNumberParser.formatQuestionForSpeech(question.tableNumber, question.multiplier))
                }) { Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Repeat question") }
            }
        )
        Text("Score: $score • Streak: $streak", fontWeight = FontWeight.Bold, color = Color(0xFF06D6A0))
        MathyBanner(feedback, mood, state.profile.robotSkinId)

        Box(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(18.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(question.promptText, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    SpokenNumberParser.formatQuestionForSpeech(question.tableNumber, question.multiplier),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (spokenTranscript.isNotBlank()) {
                    Text("Last heard: \"$spokenTranscript\"", fontSize = 11.sp, color = Color(0xFF4CC9F0))
                }
            }
        }

        Button(
            onClick = {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (granted) startSpeechCapture() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = if (isListening) Color(0xFFFF6B6B) else Color(0xFF06D6A0), contentColor = Color.Black)
        ) {
            Icon(Icons.Default.Mic, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (isListening) "Listening..." else "Tap & Speak Answer", fontWeight = FontWeight.ExtraBold)
        }

        NumericKeypad(
            currentInput = manualInput,
            onDigit = { if (manualInput.length < 4) manualInput += it },
            onBackspace = { if (manualInput.isNotEmpty()) manualInput = manualInput.dropLast(1) },
            onSubmit = { manualInput.toIntOrNull()?.let { evaluateNumericAnswer(it) } }
        )
    }
}

// F. MEMORY MATCH
private data class MemoryCard(
    val uid: Int,
    val pairId: Int,
    val label: String,
    val isFlipped: Boolean = false,
    val isMatched: Boolean = false
)

@Composable
fun MemoryMatchGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var boardPairs by remember { mutableIntStateOf(6) } // 6 pairs (12 cards), 8 pairs (16), 12 pairs (24)
    var cards by remember { mutableStateOf<List<MemoryCard>>(emptyList()) }
    var firstIdx by remember { mutableStateOf<Int?>(null) }
    var lockTap by remember { mutableStateOf(false) }
    var score by remember { mutableIntStateOf(0) }
    var combo by remember { mutableIntStateOf(0) }
    var timeLeft by remember { mutableIntStateOf(75) }

    fun resetBoard(pairs: Int) {
        val qs = MathQuestionGenerator.generateBatch(2..20, pairs)
        val built = qs.flatMapIndexed { idx, q ->
            listOf(
                MemoryCard(idx * 2, idx, "${q.tableNumber}×${q.multiplier}"),
                MemoryCard(idx * 2 + 1, idx, "${q.answer}")
            )
        }.shuffled()
        cards = built
        firstIdx = null
        score = 0
        combo = 0
        timeLeft = pairs * 12
    }

    LaunchedEffect(boardPairs) { resetBoard(boardPairs) }

    LaunchedEffect(timeLeft, cards) {
        if (cards.isNotEmpty() && cards.any { !it.isMatched } && timeLeft > 0) {
            delay(1000)
            timeLeft--
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        GameTopBar(title = "Memory Match", onBack = onBack)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf(6 to "4×3 Easy", 8 to "4×4 Medium", 12 to "6×4 Hard")) { (pairs, label) ->
                FilterChip(selected = boardPairs == pairs, onClick = { boardPairs = pairs }, label = { Text(label) })
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Score: $score • Combo: ${combo}x", fontWeight = FontWeight.Bold, color = Color(0xFF4CC9F0))
            Text("⏱ ${timeLeft}s", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFFD166))
        }

        val allMatched = cards.isNotEmpty() && cards.all { it.isMatched }
        if (allMatched || timeLeft == 0) {
            MathyBanner(
                if (allMatched) "Board Cleared! Score: $score!" else "Time's up! Score: $score",
                if (allMatched) MathyMood.CELEBRATE else MathyMood.ENCOURAGE,
                state.profile.robotSkinId
            )
            Button(onClick = { resetBoard(boardPairs) }, modifier = Modifier.fillMaxWidth()) { Text("Play Again") }
        } else {
            val cols = if (boardPairs == 6) 3 else 4
            cards.chunked(cols).forEachIndexed { rowIdx, row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEachIndexed { colIdx, card ->
                        val flatIdx = rowIdx * cols + colIdx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(68.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    when {
                                        card.isMatched -> Color(0xFF06D6A0).copy(alpha = 0.28f)
                                        card.isFlipped -> Color(0xFF4361EE)
                                        else -> MaterialTheme.colorScheme.surface
                                    }
                                )
                                .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                                .clickable(enabled = !lockTap && !card.isFlipped && !card.isMatched) {
                                    vm.sound.playPop()
                                    cards = cards.mapIndexed { i, c -> if (i == flatIdx) c.copy(isFlipped = true) else c }
                                    if (firstIdx == null) {
                                        firstIdx = flatIdx
                                    } else {
                                        val first = firstIdx!!
                                        if (cards[first].pairId == card.pairId) {
                                            combo++
                                            score += 25 + combo * 10
                                            cards = cards.mapIndexed { i, c ->
                                                if (i == first || i == flatIdx) c.copy(isMatched = true) else c
                                            }
                                            firstIdx = null
                                            if (cards.all { it.isMatched }) {
                                                vm.recordGameFinished(GameModeId.MEMORY_MATCH.name, score + timeLeft * 2, combo)
                                                vm.triggerCelebration("Memory Master! Score: ${score + timeLeft * 2}")
                                            }
                                        } else {
                                            combo = 0
                                            lockTap = true
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (card.isFlipped || card.isMatched) card.label else "?",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 15.sp,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }
    }

    if (lockTap && firstIdx != null) {
        LaunchedEffect(lockTap) {
            delay(650)
            cards = cards.map { if (!it.isMatched) it.copy(isFlipped = false) else it }
            firstIdx = null
            lockTap = false
        }
    }
}

// G. SPEED CHALLENGE (5-second clock per question)
@Composable
fun SpeedChallengeGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var score by remember { mutableIntStateOf(0) }
    var multiplierBonus by remember { mutableIntStateOf(1) }
    var streak by remember { mutableIntStateOf(0) }
    var question by remember { mutableStateOf(MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM)) }
    var timeLeft by remember(question.id) { mutableIntStateOf(5) }
    var gameOver by remember { mutableStateOf(false) }

    LaunchedEffect(question.id, gameOver) {
        while (!gameOver && timeLeft > 0) {
            delay(1000)
            timeLeft--
            if (timeLeft == 0) {
                gameOver = true
                vm.recordGameFinished(GameModeId.SPEED_CHALLENGE.name, score, streak)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "5s Speed Challenge", onBack = onBack)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Score: $score (${multiplierBonus}x)", fontWeight = FontWeight.ExtraBold, color = Color(0xFF4CC9F0))
            Text("⏱ ${timeLeft}s", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = Color(0xFFFF6B6B))
        }
        if (gameOver) {
            MathyBanner("Lightning round over! Score: $score • Streak: $streak", MathyMood.CELEBRATE, state.profile.robotSkinId)
            Button(onClick = {
                score = 0; multiplierBonus = 1; streak = 0; gameOver = false
                question = MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM)
            }, modifier = Modifier.fillMaxWidth()) { Text("Run Again") }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surface).padding(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(question.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
            }
            question.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val ok = opt == question.expectedNumericAnswer
                                vm.recordAnswer(question.tableNumber, question.multiplier, opt, question.expectedNumericAnswer, ok, (5 - timeLeft) * 1000L, "Speed Challenge")
                                if (ok) {
                                    streak++
                                    multiplierBonus = (1 + streak / 3).coerceAtMost(5)
                                    score += 15 * multiplierBonus
                                    val tier = if (streak >= 10) DifficultyTier.EXPERT else if (streak >= 5) DifficultyTier.HARD else DifficultyTier.MEDIUM
                                    question = MathQuestionGenerator.generateForTier(tier)
                                } else {
                                    gameOver = true
                                    vm.recordGameFinished(GameModeId.SPEED_CHALLENGE.name, score, streak)
                                }
                            },
                            modifier = Modifier.weight(1f).height(64.dp)
                        ) { Text("$opt", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold) }
                    }
                }
            }
        }
    }
}

// H. SURVIVAL MODE (3 Lives, Endless)
@Composable
fun SurvivalModeGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var lives by remember { mutableIntStateOf(3) }
    var score by remember { mutableIntStateOf(0) }
    var streak by remember { mutableIntStateOf(0) }
    var question by remember { mutableStateOf(MathQuestionGenerator.generateForTier(DifficultyTier.EASY)) }
    var feedback by remember { mutableStateOf("Survive as long as possible with 3 hearts!") }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Survival Mode", onBack = onBack)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row {
                repeat(3) { i ->
                    Icon(
                        Icons.Default.Favorite,
                        contentDescription = null,
                        tint = if (i < lives) Color(0xFFFF6B6B) else Color.Gray.copy(alpha = 0.3f)
                    )
                }
            }
            Text("Score: $score • Streak: $streak", fontWeight = FontWeight.ExtraBold, color = Color(0xFF06D6A0))
        }
        MathyBanner(feedback, if (lives == 0) MathyMood.ENCOURAGE else MathyMood.HAPPY, state.profile.robotSkinId)

        if (lives <= 0) {
            Button(
                onClick = {
                    lives = 3; score = 0; streak = 0
                    question = MathQuestionGenerator.generateForTier(DifficultyTier.EASY)
                    feedback = "Fresh run! Watch out for tricky higher tables!"
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("New Survival Run") }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surface).padding(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(question.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
            }
            question.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val ok = opt == question.expectedNumericAnswer
                                vm.recordAnswer(question.tableNumber, question.multiplier, opt, question.expectedNumericAnswer, ok, 2200L, "Survival Mode")
                                if (ok) {
                                    streak++
                                    score += 20
                                    feedback = "Survived! Streak $streak!"
                                } else {
                                    lives--
                                    streak = 0
                                    feedback = if (lives == 0) {
                                        vm.recordGameFinished(GameModeId.SURVIVAL_MODE.name, score, streak)
                                        "Out of hearts! Final score: $score"
                                    } else {
                                        "Lost a heart! ${MathQuestionGenerator.buildMathyHint(question)}"
                                    }
                                }
                                val tier = when {
                                    score >= 300 -> DifficultyTier.EXPERT
                                    score >= 180 -> DifficultyTier.HARD
                                    score >= 80 -> DifficultyTier.MEDIUM
                                    else -> DifficultyTier.EASY
                                }
                                question = MathQuestionGenerator.generateForTier(tier)
                            },
                            modifier = Modifier.weight(1f).height(64.dp)
                        ) { Text("$opt", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold) }
                    }
                }
            }
        }
    }
}

// I. REVERSE CHALLENGE (144 = ? x ?)
@Composable
fun ReverseChallengeGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var question by remember {
        mutableStateOf(MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM, QuestionType.REVERSE_FACTORS))
    }
    var score by remember { mutableIntStateOf(0) }
    var streak by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("Pick the matching factors that multiply to the target!") }
    var mood by remember { mutableStateOf(MathyMood.THINKING) }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Reverse Challenge", onBack = onBack)
        Text("Score: $score • Streak: $streak", fontWeight = FontWeight.Bold, color = Color(0xFF4CC9F0))
        MathyBanner(feedback, mood, state.profile.robotSkinId)

        Box(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surface).padding(28.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(question.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
        }

        question.reverseOptions.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { (a, b) ->
                    Button(
                        onClick = {
                            val ok = question.isCorrectReversePair(a, b)
                            vm.recordAnswer(question.tableNumber, question.multiplier, a * b, question.answer, ok, 2400L, "Reverse Challenge")
                            if (ok) {
                                streak++
                                score += 20 + streak * 4
                                vm.recordGameFinished(GameModeId.REVERSE_CHALLENGE.name, score, streak)
                                feedback = "Yes! $a × $b = ${question.answer}!"
                                mood = MathyMood.CELEBRATE
                            } else {
                                streak = 0
                                feedback = "$a × $b = ${a * b}. ${MathQuestionGenerator.buildMathyHint(question)}"
                                mood = MathyMood.ENCOURAGE
                            }
                            question = MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM, QuestionType.REVERSE_FACTORS)
                        },
                        modifier = Modifier.weight(1f).height(66.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) { Text("$a × $b", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold) }
                }
            }
        }
    }
}
