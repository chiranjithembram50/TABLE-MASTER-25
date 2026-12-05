package com.tablemaster25.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.domain.model.*
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.launch

@Composable
fun DailyMissionScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    var activeMissionSet by remember { mutableStateOf<List<Pair<String, MathQuestion>>?>(null) }
    var activeTitle by remember { mutableStateOf("Daily Mission") }

    if (activeMissionSet != null) {
        MissionQuizRunner(
            title = activeMissionSetTitle(activeTitle),
            questions = activeMissionSet!!,
            vm = vm,
            skinId = state.profile.robotSkinId,
            onExit = { activeMissionSet = null }
        )
        return
    }

    val mission = state.todayMission
    val target = mission?.targetCount ?: state.profile.dailyTargetQuestions
    val done = mission?.completedCount ?: 0
    val isDone = mission?.isCompleted == true
    val spinRotation = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var wheelText by remember { mutableStateOf("Spin once daily for non-monetary bonus coins, XP & diamonds!") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "Daily Learning System", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                MathyBanner(
                    message = if (mission?.isRestDay == true)
                        "Rest Day active! Rest helps memory stick. Jump in only if you feel like it!"
                    else if (isDone) "Daily Mission complete! Claim your reward or challenge the Weekly Exam!"
                    else "Today's quest mixes Easy, Medium, Hard & Smart Revision questions just for you!",
                    mood = if (isDone) MathyMood.CELEBRATE else MathyMood.HAPPY,
                    skinId = state.profile.robotSkinId
                )
            }

            // Daily Mission Card
            item {
                Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Today's Mission ($done / $target)", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                            Text("🔥 ${state.profile.currentStreak}d", fontWeight = FontWeight.Bold, color = Color(0xFFFF9F1C))
                        }
                        LinearProgressIndicator(
                            progress = { (done.toFloat() / target.coerceAtLeast(1)).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    val revision = SmartLearningEngine.buildPersonalizedRevision(state.tables, state.history, 5)
                                        .map { "REVISION" to it }
                                    val easy = List(5) { "EASY" to MathQuestionGenerator.generateForTier(DifficultyTier.EASY) }
                                    val med = List(5) { "MEDIUM" to MathQuestionGenerator.generateForTier(DifficultyTier.MEDIUM) }
                                    val hard = List(5) { "HARD" to MathQuestionGenerator.generateForTier(DifficultyTier.HARD) }
                                    activeTitle = "Daily Mission"
                                    activeMissionSet = (easy + med + hard + revision).take(target)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Start Mission")
                            }
                            if (isDone && mission?.rewardClaimed == false) {
                                Button(
                                    onClick = { vm.claimDailyMissionReward() },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF06D6A0), contentColor = Color.Black)
                                ) {
                                    Text("Claim +120 XP")
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    val rev = SmartLearningEngine.buildPersonalizedRevision(state.tables, state.history, 12)
                                    activeTitle = "Smart Weak-Table Revision"
                                    activeMissionSet = rev.map { "REVISION" to it }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Weak Revision", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = { vm.activateRestDay() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Rest Day (${state.profile.restDaysRemaining})", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // Weekly & Monthly Exams
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            activeTitle = "Weekly Examination"
                            activeMissionSet = MathQuestionGenerator.generateBatch(1..20, 20, allowDivision = true)
                                .map { "MEDIUM" to it }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("Weekly Exam (20 Q)")
                    }
                    Button(
                        onClick = {
                            activeTitle = "Monthly Grand Exam"
                            activeMissionSet = MathQuestionGenerator.generateBatch(1..25, 25, maxMultiplier = 15, allowReverse = true, allowDivision = true)
                                .map { "HARD" to it }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text("Monthly Exam (25 Q)")
                    }
                }
            }

            // Daily Spin Wheel & Weekly Mystery Box
            item {
                Card(shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Daily Surprise Spin Wheel", fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
                        Box(
                            modifier = Modifier
                                .size(130.dp)
                                .rotate(spinRotation.value),
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val sliceColors = listOf(
                                    Color(0xFF4CC9F0), Color(0xFFFFD166), Color(0xFF06D6A0),
                                    Color(0xFF7209B7), Color(0xFFFF6B6B), Color(0xFF4361EE)
                                )
                                sliceColors.forEachIndexed { idx, col ->
                                    drawArc(
                                        color = col,
                                        startAngle = idx * 60f,
                                        sweepAngle = 60f,
                                        useCenter = true
                                    )
                                }
                                drawCircle(Color(0xFF0D132B), radius = size.minDimension * 0.16f, center = Offset(size.width / 2f, size.height / 2f))
                            }
                        }
                        Text(wheelText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        spinRotation.animateTo(
                                            spinRotation.value + 1080f + (0..300).random(),
                                            animationSpec = tween(1400, easing = FastOutSlowInEasing)
                                        )
                                        vm.spinDailyWheel { prize, amount ->
                                            wheelText = "Won +$amount $prize today!"
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Spin Wheel")
                            }
                            OutlinedButton(
                                onClick = { vm.claimWeeklyBox() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Weekly Mystery Box")
                            }
                        }
                    }
                }
            }

            // Daily Challenge Calendar
            item {
                Text("Daily Challenge Calendar", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.missionCalendar) { day ->
                        val bg = when {
                            day.isRestDay -> Color(0xFF4CC9F0).copy(alpha = 0.25f)
                            day.isCompleted -> Color(0xFF06D6A0).copy(alpha = 0.25f)
                            else -> MaterialTheme.colorScheme.surface
                        }
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(bg)
                                .padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(day.dateIso.takeLast(5), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            Text(
                                text = when {
                                    day.isRestDay -> "😴"
                                    day.isCompleted -> "✅"
                                    else -> "${day.completedCount}/${day.targetCount}"
                                },
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun activeMissionSetTitle(raw: String): String = raw

@Composable
private fun MissionQuizRunner(
    title: String,
    questions: List<Pair<String, MathQuestion>>,
    vm: AppViewModel,
    skinId: String,
    onExit: () -> Unit
) {
    var index by remember { mutableIntStateOf(0) }
    var correct by remember { mutableIntStateOf(0) }
    var qStart by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var feedback by remember { mutableStateOf("Stay sharp! Every answer builds your streak.") }
    var mood by remember { mutableStateOf(MathyMood.HAPPY) }
    var done by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GameTopBar(title = title, onBack = onExit)

        if (done) {
            MathyBanner(
                message = "Mission Session Complete! $correct / ${questions.size} correct!",
                mood = MathyMood.CELEBRATE,
                skinId = skinId
            )
            Button(onClick = onExit, modifier = Modifier.fillMaxWidth()) {
                Text("Return to Daily Mission")
            }
        } else {
            val (bucket, q) = questions[index]
            LinearProgressIndicator(
                progress = { (index + 1).toFloat() / questions.size.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
            )
            Text("Question ${index + 1} / ${questions.size} • $bucket", fontWeight = FontWeight.Bold)
            MathyBanner(message = feedback, mood = mood, skinId = skinId)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(vertical = 30.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(q.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
            }

            q.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val elapsed = System.currentTimeMillis() - qStart
                                val ok = opt == q.expectedNumericAnswer
                                if (ok) {
                                    correct++
                                    feedback = "Nice! ${q.promptText.replace("?", opt.toString())}"
                                    mood = MathyMood.CELEBRATE
                                } else {
                                    feedback = MathQuestionGenerator.buildMathyHint(q)
                                    mood = MathyMood.ENCOURAGE
                                }
                                vm.recordAnswer(q.tableNumber, q.multiplier, opt, q.expectedNumericAnswer, ok, elapsed, title, bucket)
                                if (index + 1 >= questions.size) {
                                    done = true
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
