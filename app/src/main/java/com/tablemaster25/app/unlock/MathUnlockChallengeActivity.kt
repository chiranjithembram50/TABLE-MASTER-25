package com.tablemaster25.app.unlock

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.tablemaster25.app.TableMasterApp
import com.tablemaster25.app.domain.model.DifficultyTier
import com.tablemaster25.app.domain.model.MathQuestionGenerator
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import com.tablemaster25.app.ui.components.NumericKeypad
import com.tablemaster25.app.ui.theme.TableMasterTheme
import kotlinx.coroutines.launch

class MathUnlockChallengeActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as TableMasterApp
        val pkg = intent.getStringExtra(EXTRA_PKG) ?: "demo.app"
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "Protected App"

        setContent {
            var qCount by remember { mutableIntStateOf(2) }
            var accessMinutes by remember { mutableIntStateOf(15) }
            var difficulty by remember { mutableStateOf(DifficultyTier.MEDIUM) }
            var loaded by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                val settings = app.database.userSettingsDao().getSettings()
                if (settings != null) {
                    qCount = settings.appLockQuestionsCount.coerceIn(1, 5)
                    accessMinutes = settings.appLockAccessMinutes.coerceIn(5, 60)
                    difficulty = runCatching { DifficultyTier.valueOf(settings.appLockDifficulty) }
                        .getOrDefault(DifficultyTier.MEDIUM)
                }
                loaded = true
            }

            TableMasterTheme(themeMode = "DARK") {
                if (loaded) {
                    MathUnlockChallengeContent(
                        appName = appName,
                        requiredCount = qCount,
                        difficulty = difficulty,
                        accessMinutes = accessMinutes,
                        onSpeak = { app.ttsSpeaker.speak(it) },
                        onSuccess = {
                            app.soundManager.playVictory()
                            lifecycleScope.launch {
                                app.repository.grantTemporaryAppAccess(
                                    packageName = pkg,
                                    appName = appName,
                                    questionsSolved = qCount,
                                    minutes = accessMinutes,
                                    wasEmergency = false
                                )
                                finish()
                            }
                        },
                        onEmergencyOverride = {
                            lifecycleScope.launch {
                                app.repository.grantTemporaryAppAccess(
                                    packageName = pkg,
                                    appName = appName,
                                    questionsSolved = 0,
                                    minutes = 5,
                                    wasEmergency = true
                                )
                                finish()
                            }
                        }
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_PKG = "extra_pkg"
        const val EXTRA_APP_NAME = "extra_app_name"
    }
}

@Composable
private fun MathUnlockChallengeContent(
    appName: String,
    requiredCount: Int,
    difficulty: DifficultyTier,
    accessMinutes: Int,
    onSpeak: (String) -> Unit,
    onSuccess: () -> Unit,
    onEmergencyOverride: () -> Unit
) {
    var solved by remember { mutableIntStateOf(0) }
    var question by remember { mutableStateOf(MathQuestionGenerator.generateForTier(difficulty)) }
    var input by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("Solve $requiredCount quick multiplication problems to unlock $appName for $accessMinutes minutes!") }
    var mood by remember { mutableStateOf(MathyMood.HAPPY) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B1026))
            .padding(20.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("MATH TO UNLOCK", color = Color(0xFF4CC9F0), fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
            Text("Opening: $appName • Solved $solved / $requiredCount", color = Color.White, fontWeight = FontWeight.SemiBold)
            LinearProgressIndicator(
                progress = { solved.toFloat() / requiredCount.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
            )
            MathyBanner(message = feedback, mood = mood)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF151E3F))
                    .padding(vertical = 26.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(question.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            NumericKeypad(
                currentInput = input,
                onDigit = { if (input.length < 4) input += it },
                onBackspace = { if (input.isNotEmpty()) input = input.dropLast(1) },
                onSubmit = {
                    val parsed = input.toIntOrNull()
                    if (parsed == question.expectedNumericAnswer) {
                        solved++
                        input = ""
                        if (solved >= requiredCount) {
                            onSuccess()
                        } else {
                            feedback = "Great! ${requiredCount - solved} more to unlock $appName!"
                            mood = MathyMood.CELEBRATE
                            question = MathQuestionGenerator.generateForTier(difficulty)
                        }
                    } else {
                        input = ""
                        feedback = "Not quite! ${MathQuestionGenerator.buildMathyHint(question)}"
                        mood = MathyMood.ENCOURAGE
                    }
                }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { onSpeak("${question.tableNumber} multiplied by ${question.multiplier}") },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Read Aloud")
                }
                TextButton(
                    onClick = onEmergencyOverride,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Emergency Override", color = Color(0xFFFF6B6B), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
