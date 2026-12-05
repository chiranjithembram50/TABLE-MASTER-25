package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.local.TableProgressEntity
import com.tablemaster25.app.domain.model.*
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.delay

@Composable
fun LearnTablesScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    var selectedTable by remember { mutableStateOf<Int?>(null) }

    if (selectedTable != null) {
        val tableNum = selectedTable!!
        val progress = state.tables.firstOrNull { it.tableNumber == tableNum } ?: TableProgressEntity(tableNum)
        TableDetailScreen(
            tableNumber = tableNum,
            progress = progress,
            vm = vm,
            skinId = state.profile.robotSkinId,
            onBack = { selectedTable = null }
        )
        return
    }

    var selectedLevel by remember { mutableStateOf(TableLevel.LEVEL_1) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "Learn Tables 1–25", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MathyBanner(
                    message = "Pass Basic, Random, Reverse, Timed & Final Exam (90%+) to master a table. I'll schedule smart revisions so you never forget!",
                    mood = MathyMood.HAPPY,
                    skinId = state.profile.robotSkinId
                )
            }

            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(TableLevel.entries) { lvl ->
                        FilterChip(
                            selected = selectedLevel == lvl,
                            onClick = { selectedLevel = lvl },
                            label = { Text("Lv ${lvl.levelNumber}: ${lvl.tableRange.first}–${lvl.tableRange.last}") }
                        )
                    }
                }
            }

            item {
                Text(
                    text = selectedLevel.title,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 18.sp,
                    color = Color(selectedLevel.badgeColorHex)
                )
            }

            val tablesInLevel = state.tables.filter { it.tableNumber in selectedLevel.tableRange }
            items(tablesInLevel) { progress ->
                val status = SpacedRepetitionScheduler.evaluateStatus(
                    progress.basicPassed, progress.randomPassed, progress.reversePassed,
                    progress.timedPassed, progress.finalExamAccuracy,
                    progress.nextReviewDueMillis, progress.accuracyPercent
                )
                val statusLabel = when (status) {
                    MasteryStatus.MASTERED -> "MASTERED"
                    MasteryStatus.NEEDS_REVISION -> "REVISION DUE"
                    MasteryStatus.IN_PROGRESS -> "IN PROGRESS"
                    MasteryStatus.NOT_STARTED -> "START"
                }
                val statusColor = when (status) {
                    MasteryStatus.MASTERED -> Color(0xFF06D6A0)
                    MasteryStatus.NEEDS_REVISION -> Color(0xFFFF9F1C)
                    MasteryStatus.IN_PROGRESS -> Color(0xFF4CC9F0)
                    MasteryStatus.NOT_STARTED -> MaterialTheme.colorScheme.onSurfaceVariant
                }

                val stagesDone = listOf(
                    progress.basicPassed, progress.randomPassed, progress.reversePassed,
                    progress.timedPassed, progress.finalExamAccuracy >= 90
                ).count { it }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, statusColor.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                        .clickable { selectedTable = progress.tableNumber }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(selectedLevel.badgeColorHex).copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${progress.tableNumber}",
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 20.sp,
                            color = Color(selectedLevel.badgeColorHex)
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Table of ${progress.tableNumber}", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text(
                            "Stages: $stagesDone/5 • Accuracy: ${progress.accuracyPercent}%",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = statusLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = statusColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(statusColor.copy(alpha = 0.14f))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun TableDetailScreen(
    tableNumber: Int,
    progress: TableProgressEntity,
    vm: AppViewModel,
    skinId: String,
    onBack: () -> Unit
) {
    var extendedTo20 by remember { mutableStateOf(false) }
    var visualMultiplier by remember { mutableIntStateOf(4) }
    var activeStage by remember { mutableStateOf<TableStage?>(null) }

    if (activeStage != null) {
        TableStageQuizRunner(
            tableNumber = tableNumber,
            stage = activeStage!!,
            maxMultiplier = if (extendedTo20) 20 else 10,
            vm = vm,
            skinId = skinId,
            onFinish = { activeStage = null }
        )
        return
    }

    val maxMult = if (extendedTo20) 20 else 10

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(
            title = "Table of $tableNumber",
            onBack = onBack,
            trailing = {
                IconButton(onClick = {
                    val fullSpeech = (1..10).joinToString(". ") { "$tableNumber times $it is ${tableNumber * it}" }
                    vm.tts.speak(fullSpeech)
                }) {
                    Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Read table aloud")
                }
            }
        )

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Practice Stages Card
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Mastery Roadmap (90% Exam Required)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    StageButton("1. Basic Practice (×1 to ×$maxMult)", progress.basicPassed) { activeStage = TableStage.BASIC_PRACTICE }
                    StageButton("2. Random Order Practice", progress.randomPassed) { activeStage = TableStage.RANDOM_PRACTICE }
                    StageButton("3. Reverse & Division", progress.reversePassed) { activeStage = TableStage.REVERSE_DIVISION }
                    StageButton("4. Timed Speed Drill", progress.timedPassed) { activeStage = TableStage.TIMED_DRILL }
                    StageButton(
                        "5. Final Mastery Exam (Best: ${progress.finalExamAccuracy}%)",
                        progress.finalExamAccuracy >= 90
                    ) { activeStage = TableStage.FINAL_MASTERY_EXAM }
                }
            }

            // Visual Array Explorer
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Visual Grid: $tableNumber × $visualMultiplier = ${tableNumber * visualMultiplier}", fontWeight = FontWeight.Bold)
                        Row {
                            IconButton(onClick = { if (visualMultiplier > 1) visualMultiplier-- }) {
                                Icon(Icons.Default.Remove, contentDescription = "Decrease")
                            }
                            IconButton(onClick = { if (visualMultiplier < 10) visualMultiplier++ }) {
                                Icon(Icons.Default.Add, contentDescription = "Increase")
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        repeat(visualMultiplier.coerceAtMost(8)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                repeat(tableNumber.coerceAtMost(15)) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(Color(0xFF4CC9F0))
                                    )
                                }
                                if (tableNumber > 15) {
                                    Text("+${tableNumber - 15}", fontSize = 10.sp, color = Color(0xFFFFD166))
                                }
                            }
                        }
                    }
                }
            }

            // Extended x20 Switch + Full Table Rows
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Multiplication Reference", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Up to ×20", fontSize = 12.sp)
                        Spacer(Modifier.width(6.dp))
                        Switch(checked = extendedTo20, onCheckedChange = { extendedTo20 = it })
                    }
                }
            }

            items((1..maxMult).toList()) { m ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable {
                            vm.tts.speak("$tableNumber multiplied by $m equals ${tableNumber * m}")
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("$tableNumber × $m", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Text("= ${tableNumber * m}", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = MaterialTheme.colorScheme.primary)
                    Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "Speak", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun StageButton(label: String, passed: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (passed) Color(0xFF06D6A0).copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Icon(
            imageVector = if (passed) Icons.Default.CheckCircle else Icons.Default.PlayArrow,
            contentDescription = null,
            tint = if (passed) Color(0xFF06D6A0) else MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun TableStageQuizRunner(
    tableNumber: Int,
    stage: TableStage,
    maxMultiplier: Int,
    vm: AppViewModel,
    skinId: String,
    onFinish: () -> Unit
) {
    val questions = remember(tableNumber, stage) {
        when (stage) {
            TableStage.BASIC_PRACTICE -> (1..maxMultiplier.coerceAtMost(10)).map {
                MathQuestionGenerator.generateQuestion(tableNumber, it, QuestionType.MULTIPLICATION)
            }
            TableStage.RANDOM_PRACTICE -> MathQuestionGenerator.generateBatch(
                tables = tableNumber..tableNumber, count = 10, maxMultiplier = maxMultiplier
            )
            TableStage.REVERSE_DIVISION -> MathQuestionGenerator.generateBatch(
                tables = tableNumber..tableNumber, count = 10, maxMultiplier = maxMultiplier,
                allowReverse = true, allowDivision = true
            )
            TableStage.TIMED_DRILL, TableStage.FINAL_MASTERY_EXAM -> MathQuestionGenerator.generateBatch(
                tables = tableNumber..tableNumber, count = 10, maxMultiplier = maxMultiplier,
                allowDivision = stage == TableStage.FINAL_MASTERY_EXAM
            )
        }
    }

    var index by remember { mutableIntStateOf(0) }
    var correctCount by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf("Solve carefully — you've got this!") }
    var mood by remember { mutableStateOf(MathyMood.HAPPY) }
    var qStart by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var finished by remember { mutableStateOf(false) }

    val timedSeconds = if (stage == TableStage.TIMED_DRILL) 8 else 0
    var timeLeft by remember(index) { mutableIntStateOf(timedSeconds) }

    if (timedSeconds > 0 && !finished) {
        LaunchedEffect(index) {
            while (timeLeft > 0) {
                delay(1000)
                timeLeft--
            }
            // Time out advances question as missed
            val q = questions[index]
            vm.recordAnswer(q.tableNumber, q.multiplier, null, q.expectedNumericAnswer, false, 8000L, stage.title)
            feedback = "Time's up! ${q.promptText.replace("?", q.expectedNumericAnswer.toString())}"
            mood = MathyMood.ENCOURAGE
            if (index + 1 >= questions.size) {
                val acc = (correctCount * 100 / questions.size)
                vm.finishTableStage(tableNumber, stage, acc)
                finished = true
            } else {
                index++
                qStart = System.currentTimeMillis()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GameTopBar(title = "Table $tableNumber • ${stage.title}", onBack = onFinish)

        if (finished) {
            val acc = (correctCount * 100 / questions.size)
            val passed = acc >= stage.requiredAccuracy
            MathyBanner(
                message = if (passed) "Awesome! You passed ${stage.title} with $acc%!"
                else "You scored $acc%. Reach ${stage.requiredAccuracy}% to pass — try once more!",
                mood = if (passed) MathyMood.CELEBRATE else MathyMood.ENCOURAGE,
                skinId = skinId
            )
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("$acc%", fontSize = 44.sp, fontWeight = FontWeight.ExtraBold, color = if (passed) Color(0xFF06D6A0) else Color(0xFFFF9F1C))
                    Text("$correctCount / ${questions.size} Correct", fontSize = 16.sp)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onFinish, modifier = Modifier.fillMaxWidth()) {
                        Text("Back to Table $tableNumber")
                    }
                }
            }
        } else {
            val q = questions[index]
            LinearProgressIndicator(
                progress = { (index + 1).toFloat() / questions.size },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Question ${index + 1} / ${questions.size}", fontWeight = FontWeight.Bold)
                if (timedSeconds > 0) {
                    Text("⏱ ${timeLeft}s", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFF6B6B))
                }
            }
            MathyBanner(message = feedback, mood = mood, skinId = skinId)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(vertical = 30.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = q.promptText,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.ExtraBold,
                    textAlign = TextAlign.Center
                )
            }

            if (q.type == QuestionType.REVERSE_FACTORS) {
                q.reverseOptions.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        row.forEach { (a, b) ->
                            Button(
                                onClick = {
                                    val elapsed = System.currentTimeMillis() - qStart
                                    val ok = q.isCorrectReversePair(a, b)
                                    if (ok) {
                                        correctCount++
                                        feedback = "Spot on! $a × $b = ${q.answer}!"
                                        mood = MathyMood.CELEBRATE
                                    } else {
                                        feedback = "Hint: ${MathQuestionGenerator.buildMathyHint(q)}"
                                        mood = MathyMood.ENCOURAGE
                                    }
                                    vm.recordAnswer(q.tableNumber, q.multiplier, a * b, q.answer, ok, elapsed, stage.title)
                                    if (index + 1 >= questions.size) {
                                        val acc = (correctCount * 100 / questions.size)
                                        vm.finishTableStage(tableNumber, stage, acc)
                                        finished = true
                                    } else {
                                        index++
                                        qStart = System.currentTimeMillis()
                                    }
                                },
                                modifier = Modifier.weight(1f).height(62.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text("$a × $b", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            } else {
                q.options.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        row.forEach { opt ->
                            Button(
                                onClick = {
                                    val elapsed = System.currentTimeMillis() - qStart
                                    val ok = opt == q.expectedNumericAnswer
                                    if (ok) {
                                        correctCount++
                                        feedback = "Great job! ${q.promptText.replace("?", opt.toString())}"
                                        mood = MathyMood.CELEBRATE
                                    } else {
                                        feedback = "Close! ${MathQuestionGenerator.buildMathyHint(q)}"
                                        mood = MathyMood.ENCOURAGE
                                    }
                                    vm.recordAnswer(q.tableNumber, q.multiplier, opt, q.expectedNumericAnswer, ok, elapsed, stage.title)
                                    if (index + 1 >= questions.size) {
                                        val acc = (correctCount * 100 / questions.size)
                                        vm.finishTableStage(tableNumber, stage, acc)
                                        finished = true
                                    } else {
                                        index++
                                        qStart = System.currentTimeMillis()
                                    }
                                },
                                modifier = Modifier.weight(1f).height(64.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text("$opt", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
