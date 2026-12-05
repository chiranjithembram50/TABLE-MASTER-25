package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.domain.model.*
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

// A. BALLOON POP
private data class FloatingBalloon(
    val value: Int,
    val xFraction: Float,
    val yFraction: Float,
    val color: Color,
    val speed: Float
)

@Composable
fun BalloonPopGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var score by remember { mutableIntStateOf(0) }
    var combo by remember { mutableIntStateOf(0) }
    var bestCombo by remember { mutableIntStateOf(0) }
    var timeLeft by remember { mutableIntStateOf(45) }
    var level by remember { mutableIntStateOf(1) }
    var gameOver by remember { mutableStateOf(false) }
    var question by remember { mutableStateOf(MathQuestionGenerator.generateForTier(DifficultyTier.EASY)) }
    var qStart by remember { mutableLongStateOf(System.currentTimeMillis()) }

    fun spawnBalloons(q: MathQuestion, spd: Float): List<FloatingBalloon> {
        val cols = listOf(Color(0xFF4CC9F0), Color(0xFFFF6B6B), Color(0xFF06D6A0), Color(0xFFFFD166))
        return q.options.mapIndexed { idx, opt ->
            FloatingBalloon(
                value = opt,
                xFraction = 0.12f + idx * 0.23f,
                yFraction = 0.72f + (idx % 2) * 0.12f,
                color = cols[idx % cols.size],
                speed = spd + (idx % 2) * 0.004f
            )
        }
    }

    var balloons by remember { mutableStateOf(spawnBalloons(question, 0.012f)) }

    LaunchedEffect(gameOver) {
        while (!gameOver && timeLeft > 0) {
            delay(1000)
            timeLeft--
            if (timeLeft == 0) {
                gameOver = true
                vm.recordGameFinished(GameModeId.BALLOON_POP.name, score, bestCombo)
            }
        }
    }

    LaunchedEffect(question.id, gameOver) {
        while (!gameOver) {
            delay(45)
            balloons = balloons.map { b ->
                val ny = b.yFraction - b.speed
                b.copy(yFraction = if (ny < 0.05f) 0.85f else ny)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        GameTopBar(title = "Balloon Pop", onBack = onBack)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Score: $score", fontWeight = FontWeight.ExtraBold, color = Color(0xFF4CC9F0))
            Text("Combo: ${combo}x • Lv.$level", fontWeight = FontWeight.Bold, color = Color(0xFFFFD166))
            Text("⏱ ${timeLeft}s", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFF6B6B))
        }

        if (gameOver) {
            MathyBanner("Pop-tastic! Final Score: $score (Best Combo: ${bestCombo}x)", MathyMood.CELEBRATE, state.profile.robotSkinId)
            Button(
                onClick = {
                    score = 0; combo = 0; timeLeft = 45; level = 1; gameOver = false
                    question = MathQuestionGenerator.generateForTier(DifficultyTier.EASY)
                    balloons = spawnBalloons(question, 0.012f)
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Play Again") }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Pop: ${question.promptText}", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
            }

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF0E1B42))
            ) {
                val maxW = constraints.maxWidth.toFloat()
                val maxH = constraints.maxHeight.toFloat()
                balloons.forEach { b ->
                    Box(
                        modifier = Modifier
                            .offset { IntOffset((b.xFraction * maxW).roundToInt(), (b.yFraction * maxH).roundToInt()) }
                            .size(74.dp)
                            .clip(CircleShape)
                            .background(b.color)
                            .border(2.dp, Color.White.copy(alpha = 0.6f), CircleShape)
                            .clickable {
                                vm.sound.playPop()
                                val elapsed = System.currentTimeMillis() - qStart
                                val ok = b.value == question.expectedNumericAnswer
                                vm.recordAnswer(question.tableNumber, question.multiplier, b.value, question.expectedNumericAnswer, ok, elapsed, "Balloon Pop")
                                if (ok) {
                                    combo++
                                    bestCombo = maxOf(bestCombo, combo)
                                    score += 15 + combo * 5
                                    level = 1 + score / 100
                                } else {
                                    combo = 0
                                }
                                val tier = when {
                                    level >= 4 -> DifficultyTier.EXPERT
                                    level == 3 -> DifficultyTier.HARD
                                    level == 2 -> DifficultyTier.MEDIUM
                                    else -> DifficultyTier.EASY
                                }
                                question = MathQuestionGenerator.generateForTier(tier)
                                balloons = spawnBalloons(question, 0.012f + level * 0.003f)
                                qStart = System.currentTimeMillis()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("${b.value}", color = Color(0xFF091024), fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                    }
                }
            }
        }
    }
}

// B. TREASURE HUNT
@Composable
fun TreasureHuntGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var selectedMapIdx by remember { mutableIntStateOf(0) }
    val (mapName, mapRange) = GameCatalog.treasureMaps[selectedMapIdx]
    var openedTiles by remember(selectedMapIdx) { mutableStateOf(setOf<Int>()) }
    var secretUnlocked by remember(selectedMapIdx) { mutableStateOf(false) }
    var activeTile by remember { mutableStateOf<Int?>(null) }
    var currentQ by remember { mutableStateOf<MathQuestion?>(null) }
    var lootMsg by remember { mutableStateOf("Tap any chest on the $mapName map and solve the riddle to claim coins!") }
    var coinsWon by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Treasure Hunt", onBack = onBack)

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(GameCatalog.treasureMaps.indices.toList()) { idx ->
                FilterChip(
                    selected = selectedMapIdx == idx,
                    onClick = { selectedMapIdx = idx },
                    label = { Text(GameCatalog.treasureMaps[idx].first) }
                )
            }
        }

        MathyBanner(lootMsg, MathyMood.HAPPY, state.profile.robotSkinId)
        Text("Map Coins Found: 🪙 $coinsWon • Chests: ${openedTiles.size}/12", fontWeight = FontWeight.Bold)

        if (currentQ != null && activeTile != null) {
            val q = currentQ!!
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (activeTile == 99) "SECRET GOLDEN VAULT!" else "Chest #${activeTile!! + 1} Lock",
                        fontWeight = FontWeight.ExtraBold,
                        color = Color(0xFFFFD166)
                    )
                    Text(q.promptText, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
                    q.options.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            row.forEach { opt ->
                                Button(
                                    onClick = {
                                        val ok = opt == q.expectedNumericAnswer
                                        vm.recordAnswer(q.tableNumber, q.multiplier, opt, q.expectedNumericAnswer, ok, 2000L, "Treasure Hunt")
                                        if (ok) {
                                            if (activeTile == 99) {
                                                secretUnlocked = true
                                                coinsWon += 100
                                                vm.recordGameFinished(GameModeId.TREASURE_HUNT.name, coinsWon, openedTiles.size)
                                                vm.triggerCelebration("Secret Vault Unlocked! +100 Bonus Coins!")
                                                lootMsg = "Secret Vault opened! +100 coins!"
                                            } else {
                                                openedTiles = openedTiles + activeTile!!
                                                val reward = if (activeTile!! % 3 == 0) 35 else 20
                                                coinsWon += reward
                                                vm.recordGameFinished(GameModeId.TREASURE_HUNT.name, coinsWon, openedTiles.size)
                                                lootMsg = "Chest opened! Found +$reward coins!"
                                            }
                                        } else {
                                            lootMsg = "Trap sprung! Try another chest or retry: ${MathQuestionGenerator.buildMathyHint(q)}"
                                        }
                                        currentQ = null
                                        activeTile = null
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("$opt", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                (0 until 12).chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        row.forEach { tileIdx ->
                            val isOpened = tileIdx in openedTiles
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(74.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (isOpened) Color(0xFF06D6A0).copy(alpha = 0.22f) else MaterialTheme.colorScheme.surface)
                                    .clickable(enabled = !isOpened) {
                                        activeTile = tileIdx
                                        currentQ = MathQuestionGenerator.generateBatch(mapRange, 1).first()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(if (isOpened) "💎" else "🧰", fontSize = 26.sp)
                            }
                        }
                    }
                }
            }

            if (openedTiles.size >= 6 && !secretUnlocked) {
                Button(
                    onClick = {
                        activeTile = 99
                        currentQ = MathQuestionGenerator.generateQuestion(mapRange.last, (7..15).random())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFD166), contentColor = Color.Black)
                ) {
                    Text("✨ Unlock Secret Level Vault!", fontWeight = FontWeight.ExtraBold)
                }
            }
        }
    }
}

// C. MATH RACING
@Composable
fun MathRacingGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var trackIdx by remember { mutableIntStateOf(0) }
    val (trackName, trackRange) = GameCatalog.racingTracks[trackIdx]
    var playerPos by remember { mutableFloatStateOf(0f) }
    var aiPos by remember { mutableFloatStateOf(0f) }
    var speedBoost by remember { mutableIntStateOf(1) }
    var score by remember { mutableIntStateOf(0) }
    var question by remember { mutableStateOf(MathQuestionGenerator.generateBatch(trackRange, 1).first()) }
    var raceState by remember { mutableStateOf("RACING") } // RACING, WON, LOST

    val carColor = Color(GameCatalog.shopItems.firstOrNull { it.id == state.profile.carSkinId }?.previewHex ?: 0xFF4CC9F0)

    LaunchedEffect(raceState, trackIdx) {
        while (raceState == "RACING") {
            delay(500)
            aiPos = (aiPos + 0.028f).coerceAtMost(1f)
            if (aiPos >= 1f) {
                raceState = "LOST"
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Math Racing • $trackName", onBack = onBack)

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(GameCatalog.racingTracks.indices.toList()) { idx ->
                FilterChip(
                    selected = trackIdx == idx,
                    onClick = {
                        trackIdx = idx; playerPos = 0f; aiPos = 0f; speedBoost = 1; score = 0; raceState = "RACING"
                        question = MathQuestionGenerator.generateBatch(GameCatalog.racingTracks[idx].second, 1).first()
                    },
                    label = { Text(GameCatalog.racingTracks[idx].first) }
                )
            }
        }

        // Visual Race Track Canvas
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF141B38))
        ) {
            val lane1Y = size.height * 0.35f
            val lane2Y = size.height * 0.72f
            drawLine(Color.White.copy(alpha = 0.2f), Offset(20f, size.height * 0.52f), Offset(size.width - 20f, size.height * 0.52f), strokeWidth = 3f)
            // Finish line
            drawLine(Color(0xFFFFD166), Offset(size.width - 32f, 12f), Offset(size.width - 32f, size.height - 12f), strokeWidth = 6f)
            // Player car
            val px = 28f + playerPos * (size.width - 76f)
            drawCircle(carColor, radius = 18f, center = Offset(px, lane1Y))
            // AI car
            val ax = 28f + aiPos * (size.width - 76f)
            drawCircle(Color(0xFFFF6B6B), radius = 18f, center = Offset(ax, lane2Y))
        }

        if (raceState != "RACING") {
            MathyBanner(
                message = if (raceState == "WON") "Checkered Flag! You beat the AI Turbo Racer! Score: $score"
                else "AI crossed first! Hit Retry and trigger turbo combos!",
                mood = if (raceState == "WON") MathyMood.CELEBRATE else MathyMood.ENCOURAGE,
                skinId = state.profile.robotSkinId
            )
            Button(
                onClick = {
                    playerPos = 0f; aiPos = 0f; speedBoost = 1; score = 0; raceState = "RACING"
                    question = MathQuestionGenerator.generateBatch(trackRange, 1).first()
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Race Again") }
        } else {
            Text("Turbo Combo: ${speedBoost}x • Score: $score", fontWeight = FontWeight.Bold, color = Color(0xFFFFD166))
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(20.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(question.promptText, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
            }
            question.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val ok = opt == question.expectedNumericAnswer
                                vm.recordAnswer(question.tableNumber, question.multiplier, opt, question.expectedNumericAnswer, ok, 1800L, "Math Racing")
                                if (ok) {
                                    speedBoost = (speedBoost + 1).coerceAtMost(4)
                                    val step = 0.10f + speedBoost * 0.02f
                                    playerPos = (playerPos + step).coerceAtMost(1f)
                                    score += 20 * speedBoost
                                    if (playerPos >= 1f) {
                                        raceState = "WON"
                                        vm.recordGameFinished(GameModeId.MATH_RACING.name, score, speedBoost)
                                        vm.triggerCelebration("Race Won! Score: $score")
                                    }
                                } else {
                                    speedBoost = 1
                                    playerPos = (playerPos - 0.03f).coerceAtLeast(0f) // obstacle hit
                                }
                                question = MathQuestionGenerator.generateBatch(trackRange, 1).first()
                            },
                            modifier = Modifier.weight(1f).height(62.dp)
                        ) { Text("$opt", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}

// D. MONSTER BOSS BATTLE
@Composable
fun MonsterBossGame(state: MainUiState, vm: AppViewModel, onBack: () -> Unit) {
    var bossIdx by remember { mutableIntStateOf(0) }
    val boss = GameCatalog.bosses[bossIdx]
    var bossHp by remember(bossIdx) { mutableIntStateOf(boss.maxHp) }
    var playerHp by remember(bossIdx) { mutableIntStateOf(100) }
    var question by remember(bossIdx) { mutableStateOf(MathQuestionGenerator.generateBatch(boss.tableRange, 1).first()) }
    var battleMsg by remember(bossIdx) { mutableStateOf("${boss.name} guards ${boss.worldName}! Special: ${boss.specialAbility}") }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Monster Boss Battle", onBack = onBack)

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(GameCatalog.bosses.indices.toList()) { idx ->
                FilterChip(
                    selected = bossIdx == idx,
                    onClick = { bossIdx = idx },
                    label = { Text(GameCatalog.bosses[idx].name) }
                )
            }
        }

        // Boss Arena Card
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = Color(boss.accentColorHex).copy(alpha = 0.18f))
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("👾 ${boss.name}", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = Color(boss.accentColorHex))
                    Text("HP: $bossHp / ${boss.maxHp}", fontWeight = FontWeight.Bold)
                }
                LinearProgressIndicator(
                    progress = { (bossHp.toFloat() / boss.maxHp).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)),
                    color = Color(boss.accentColorHex)
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("🛡 Your HP: $playerHp/100", fontWeight = FontWeight.Bold, color = Color(0xFF06D6A0))
                    Text("Loot: 🪙${boss.rewardCoins} 💎${boss.rewardDiamonds}", fontSize = 12.sp)
                }
            }
        }

        MathyBanner(battleMsg, if (bossHp <= 0) MathyMood.CELEBRATE else MathyMood.BOSS_ALERT, state.profile.robotSkinId)

        if (bossHp <= 0 || playerHp <= 0) {
            Button(
                onClick = {
                    bossHp = boss.maxHp
                    playerHp = 100
                    question = MathQuestionGenerator.generateBatch(boss.tableRange, 1).first()
                    battleMsg = "Rematch vs ${boss.name}!"
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (bossHp <= 0) "Fight Again" else "Retry Battle")
            }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(22.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(question.promptText, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold)
            }

            question.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val ok = opt == question.expectedNumericAnswer
                                vm.recordAnswer(question.tableNumber, question.multiplier, opt, question.expectedNumericAnswer, ok, 2000L, "Monster Boss")
                                if (ok) {
                                    val dmg = 25 + (bossIdx * 5)
                                    bossHp = (bossHp - dmg).coerceAtLeast(0)
                                    battleMsg = "Direct hit! -$dmg HP to ${boss.name}!"
                                    if (bossHp == 0) {
                                        vm.recordGameFinished(GameModeId.MONSTER_BOSS.name, boss.maxHp + playerHp, 1, wonBoss = true)
                                        vm.triggerCelebration("Defeated ${boss.name}! +${boss.rewardCoins} Coins!")
                                        battleMsg = "VICTORY! ${boss.name} defeated!"
                                    }
                                } else {
                                    playerHp = (playerHp - 20).coerceAtLeast(0)
                                    battleMsg = "${boss.name} countered! Hint: ${MathQuestionGenerator.buildMathyHint(question)}"
                                }
                                question = MathQuestionGenerator.generateBatch(boss.tableRange, 1).first()
                            },
                            modifier = Modifier.weight(1f).height(62.dp)
                        ) { Text("$opt", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}
