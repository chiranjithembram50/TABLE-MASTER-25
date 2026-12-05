package com.tablemaster25.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.tablemaster25.app.domain.model.GameModeId
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.GradientActionCard
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood

@Composable
fun PlayGamesHubScreen(
    state: MainUiState,
    onSelectMode: (GameModeId) -> Unit,
    onBack: () -> Unit
) {
    val colorsByMode = mapOf(
        GameModeId.BALLOON_POP to listOf(Color(0xFF0096C7), Color(0xFF4CC9F0)),
        GameModeId.TREASURE_HUNT to listOf(Color(0xFFD97706), Color(0xFFFFB703)),
        GameModeId.MATH_RACING to listOf(Color(0xFFE11D48), Color(0xFFF97316)),
        GameModeId.MONSTER_BOSS to listOf(Color(0xFF7209B7), Color(0xFFB5179E)),
        GameModeId.SPEAK_AND_SOLVE to listOf(Color(0xFF059669), Color(0xFF06D6A0)),
        GameModeId.MEMORY_MATCH to listOf(Color(0xFF4F46E5), Color(0xFF818CF8)),
        GameModeId.SPEED_CHALLENGE to listOf(Color(0xFFDC2626), Color(0xFFFB7185)),
        GameModeId.SURVIVAL_MODE to listOf(Color(0xFF0F766E), Color(0xFF2DD4BF)),
        GameModeId.REVERSE_CHALLENGE to listOf(Color(0xFF9333EA), Color(0xFFC084FC))
    )

    val iconsByMode = mapOf(
        GameModeId.BALLOON_POP to Icons.Default.BubbleChart,
        GameModeId.TREASURE_HUNT to Icons.Default.Explore,
        GameModeId.MATH_RACING to Icons.Default.DirectionsCar,
        GameModeId.MONSTER_BOSS to Icons.Default.Shield,
        GameModeId.SPEAK_AND_SOLVE to Icons.Default.Mic,
        GameModeId.MEMORY_MATCH to Icons.Default.GridView,
        GameModeId.SPEED_CHALLENGE to Icons.Default.FlashOn,
        GameModeId.SURVIVAL_MODE to Icons.Default.Favorite,
        GameModeId.REVERSE_CHALLENGE to Icons.Default.SwapHoriz
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "Game Arcade (9 Modes)", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MathyBanner(
                    message = "Pick any game mode to train speed, memory, voice recall, and tables up to 25!",
                    mood = MathyMood.CELEBRATE,
                    skinId = state.profile.robotSkinId
                )
            }

            items(GameModeId.entries.chunked(2)) { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    pair.forEach { mode ->
                        val best = state.highScores.firstOrNull { it.modeId == mode.name }?.highScore ?: 0
                        GradientActionCard(
                            title = mode.title,
                            subtitle = "${mode.subtitle} (Best: $best)",
                            icon = iconsByMode[mode] ?: Icons.Default.SportsEsports,
                            colors = colorsByMode[mode] ?: listOf(Color(0xFF4361EE), Color(0xFF4CC9F0)),
                            badge = mode.badge,
                            onClick = { onSelectMode(mode) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun GameSessionRouter(
    modeId: GameModeId,
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    when (modeId) {
        GameModeId.BALLOON_POP -> BalloonPopGame(state, vm, onBack)
        GameModeId.TREASURE_HUNT -> TreasureHuntGame(state, vm, onBack)
        GameModeId.MATH_RACING -> MathRacingGame(state, vm, onBack)
        GameModeId.MONSTER_BOSS -> MonsterBossGame(state, vm, onBack)
        GameModeId.SPEAK_AND_SOLVE -> SpeakAndSolveGame(state, vm, onBack)
        GameModeId.MEMORY_MATCH -> MemoryMatchGame(state, vm, onBack)
        GameModeId.SPEED_CHALLENGE -> SpeedChallengeGame(state, vm, onBack)
        GameModeId.SURVIVAL_MODE -> SurvivalModeGame(state, vm, onBack)
        GameModeId.REVERSE_CHALLENGE -> ReverseChallengeGame(state, vm, onBack)
    }
}
