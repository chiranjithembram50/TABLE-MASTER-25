package com.tablemaster25.app.ui.screens

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tablemaster25.app.data.remote.*
import com.tablemaster25.app.domain.model.DifficultyTier
import com.tablemaster25.app.domain.model.MathQuestion
import com.tablemaster25.app.domain.model.MathQuestionGenerator
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun OnlineCompetitionScreen(
    state: MainUiState,
    vm: AppViewModel,
    initialRoomCode: String = "",
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val supabase = vm.repo.supabase
    val isReadyOnline = supabase.isConfigured && supabase.isSignedIn()

    var statusMsg by remember {
        mutableStateOf(
            if (isReadyOnline) "Connected to Supabase! Pick Quick Match, 1v1, Group Battle, or AI Practice."
            else "Sign in or create a free account to use this online feature. You can continue playing without an account — train in the clearly labeled AI Practice mode below!"
        )
    }
    var activeRoom by remember { mutableStateOf<QuickMatchResponse?>(null) }
    var players by remember { mutableStateOf<List<RoomPlayerDto>>(emptyList()) }
    var matchQuestions by remember { mutableStateOf<List<MatchQuestionDto>>(emptyList()) }
    var tournaments by remember { mutableStateOf<List<TournamentDto>>(emptyList()) }

    // AI Practice Battle (clearly labeled as AI Bot, never fake human)
    var inAiPractice by remember { mutableStateOf(false) }

    LaunchedEffect(isReadyOnline, initialRoomCode) {
        if (isReadyOnline) {
            supabase.fetchTournaments().onSuccess { tournaments = it }
            if (initialRoomCode.isNotBlank() && activeRoom == null) {
                supabase.joinRoomByCode(initialRoomCode).onSuccess {
                    activeRoom = it
                    statusMsg = "Joined invited room ${it.roomCode} (${it.status})"
                }
            }
        }
    }

    val rtConnected by supabase.isRealtimeConnected.collectAsState()

    // Listen to Supabase Realtime ONLY while in an active room; avoid redundant polling when WS is healthy
    LaunchedEffect(activeRoom?.roomId) {
        val room = activeRoom ?: return@LaunchedEffect
        supabase.connectRealtimeRoom(room.roomId)
        supabase.fetchRoomPlayers(room.roomId).onSuccess { players = it }
        if (room.matchId != null && matchQuestions.isEmpty()) {
            supabase.fetchMatchQuestions(room.matchId).onSuccess { matchQuestions = it }
        }
        var lastPlayerFetch = System.currentTimeMillis()
        val collector = launch {
            supabase.realtimeEvents.collect {
                val now = System.currentTimeMillis()
                if (now - lastPlayerFetch >= 1500L) {
                    lastPlayerFetch = now
                    supabase.fetchRoomPlayers(room.roomId).onSuccess { players = it }
                }
            }
        }
        while (activeRoom != null) {
            delay(if (rtConnected) 15_000L else 6_000L)
            if (!rtConnected) {
                supabase.fetchRoomPlayers(room.roomId).onSuccess { players = it }
            }
            if (room.matchId != null && matchQuestions.isEmpty()) {
                supabase.fetchMatchQuestions(room.matchId).onSuccess { matchQuestions = it }
            }
        }
        collector.cancel()
        supabase.disconnectRealtime()
    }

    DisposableEffect(Unit) {
        onDispose { supabase.disconnectRealtime() }
    }

    if (inAiPractice) {
        AiPracticeBattleRunner(
            state = state,
            vm = vm,
            onExit = { inAiPractice = false }
        )
        return
    }

    if (activeRoom != null && activeRoom!!.matchId != null && matchQuestions.isNotEmpty()) {
        LiveSupabaseMatchRunner(
            roomId = activeRoom!!.roomId,
            matchId = activeRoom!!.matchId!!,
            roomCode = activeRoom!!.roomCode,
            players = players,
            questions = matchQuestions,
            vm = vm,
            onLeave = {
                val leavingRoomId = activeRoom?.roomId
                scope.launch {
                    if (leavingRoomId != null) supabase.leaveRoom(leavingRoomId, permanent = true)
                    else supabase.disconnectRealtime()
                }
                activeRoom = null
                matchQuestions = emptyList()
            }
        )
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "Online Competition", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MathyBanner(statusMsg, if (isReadyOnline) MathyMood.CELEBRATE else MathyMood.THINKING, state.profile.robotSkinId)
            }

            if (!isReadyOnline) {
                item {
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                        Text("Sign In / Create Free Account")
                    }
                }
            }

            if (activeRoom != null) {
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Waiting in Room: ${activeRoom!!.roomCode}", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                            Text("Players joined (${players.size}):", fontWeight = FontWeight.Bold)
                            players.forEach { p ->
                                Text("• ${p.displayName} (Score: ${p.score})")
                            }
                            Text("Match starts automatically once another real player joins!", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(onClick = {
                                val leavingRoomId = activeRoom?.roomId
                                scope.launch {
                                    if (leavingRoomId != null) supabase.leaveRoom(leavingRoomId, permanent = true)
                                    else supabase.disconnectRealtime()
                                }
                                activeRoom = null
                            }) { Text("Leave Queue") }
                        }
                    }
                }
            }

            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Real-Time Matchmaking (Supabase)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        statusMsg = "Searching for an online opponent..."
                                        supabase.joinOrCreateQuickMatch("QUICK_1V1", state.profile.level)
                                            .onSuccess {
                                                activeRoom = it
                                                statusMsg = "Joined room ${it.roomCode} (${it.status})"
                                            }
                                            .onFailure { statusMsg = it.message ?: "Matchmaking error" }
                                    }
                                },
                                enabled = isReadyOnline,
                                modifier = Modifier.weight(1f)
                            ) { Text("Quick 1v1") }

                            Button(
                                onClick = {
                                    scope.launch {
                                        supabase.joinOrCreateQuickMatch("GROUP_4", state.profile.level)
                                            .onSuccess { activeRoom = it; statusMsg = "Joined 4-player room ${it.roomCode}" }
                                            .onFailure { statusMsg = it.message ?: "Error" }
                                    }
                                },
                                enabled = isReadyOnline,
                                modifier = Modifier.weight(1f)
                            ) { Text("4-Player") }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        supabase.joinOrCreateQuickMatch("GROUP_8", state.profile.level)
                                            .onSuccess { activeRoom = it; statusMsg = "Joined 8-player room ${it.roomCode}" }
                                            .onFailure { statusMsg = it.message ?: "Error" }
                                    }
                                },
                                enabled = isReadyOnline,
                                modifier = Modifier.weight(1f)
                            ) { Text("8-Player Room") }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        supabase.joinOrCreateQuickMatch("GROUP_10", state.profile.level)
                                            .onSuccess { activeRoom = it; statusMsg = "Joined 10-player room ${it.roomCode}" }
                                            .onFailure { statusMsg = it.message ?: "Error" }
                                    }
                                },
                                enabled = isReadyOnline,
                                modifier = Modifier.weight(1f)
                            ) { Text("10-Player Room") }
                        }
                    }
                }
            }

            // Clearly-labeled AI Practice Fallback
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Practice vs MATHY AI Bot (Offline)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text(
                            "No fake human players here! Train 20-question 1v1 speed battles anytime against our transparent AI Bot.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = { inAiPractice = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("Start 20-Question Practice vs AI Bot")
                        }
                    }
                }
            }

            // Tournaments
            item {
                Text("Tournaments (Daily / Weekly / Monthly)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            }
            val displayTournaments = tournaments.ifEmpty {
                listOf(
                    TournamentDto("t1", "Daily Sprint Cup", "DAILY", if (isReadyOnline) "ACTIVE" else "REQUIRES BACKEND", 300, 5),
                    TournamentDto("t2", "Weekly Champions Knockout", "WEEKLY", if (isReadyOnline) "ACTIVE" else "REQUIRES BACKEND", 800, 15),
                    TournamentDto("t3", "Monthly Grandmaster Finals", "MONTHLY", "UPCOMING", 2000, 40)
                )
            }
            items(displayTournaments) { t ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(t.title, fontWeight = FontWeight.Bold)
                        Text("${t.cadence} • 🪙${t.rewardCoins} 💎${t.rewardDiamonds}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(t.status, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF4CC9F0))
                }
            }
        }
    }
}

@Composable
private fun LiveSupabaseMatchRunner(
    roomId: String,
    matchId: String,
    roomCode: String,
    players: List<RoomPlayerDto>,
    questions: List<MatchQuestionDto>,
    vm: AppViewModel,
    onLeave: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var qIndex by remember { mutableIntStateOf(0) }
    var qStart by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lastStatus by remember { mutableStateOf("Server-validated 1v1 Battle • Room $roomCode") }
    var finished by remember { mutableStateOf(false) }
    var finalizedResult by remember { mutableStateOf<FinalizeMatchResponse?>(null) }

    LaunchedEffect(finished) {
        if (finished) {
            vm.repo.supabase.finalizeMatch(matchId).onSuccess { res ->
                finalizedResult = res
            }
            vm.repo.supabase.disconnectRealtime()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Live Match • $roomCode", onBack = onLeave)
        // Live Scoreboard
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            players.take(4).forEach { p ->
                Column(
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surface).padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(p.displayName, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Text("${p.score} pts", fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF06D6A0))
                }
            }
        }
        Text(lastStatus, fontSize = 13.sp, color = Color(0xFF4CC9F0))

        if (finished || qIndex >= questions.size) {
            val winnerName = finalizedResult?.winnerName ?: players.maxByOrNull { it.score }?.displayName ?: "You"
            val winnerScore = finalizedResult?.winnerScore ?: players.maxByOrNull { it.score }?.score ?: 0
            MathyBanner("Match Complete! Winner: $winnerName ($winnerScore pts)", MathyMood.CELEBRATE)
            Button(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Exit Arena") }
        } else {
            val q = questions[qIndex]
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surface).padding(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("${q.tableNumber} × ${q.multiplier} = ?", fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
            }
            q.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val elapsed = (System.currentTimeMillis() - qStart).coerceAtLeast(250L)
                                scope.launch {
                                    vm.repo.supabase.submitMatchAnswer(matchId, q.questionIndex, opt, elapsed)
                                        .onSuccess { res ->
                                            lastStatus = if (res.isCorrect) "Server confirmed +${res.pointsAwarded} pts!"
                                            else "Missed! Answer was ${res.correctAnswer}"
                                        }
                                        .onFailure { lastStatus = it.message ?: "Submit error" }
                                    if (qIndex + 1 >= questions.size) finished = true
                                    else {
                                        qIndex++
                                        qStart = System.currentTimeMillis()
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).height(62.dp)
                        ) { Text("$opt", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AiPracticeBattleRunner(
    state: MainUiState,
    vm: AppViewModel,
    onExit: () -> Unit
) {
    val questions = remember { MathQuestionGenerator.generateBatch(2..25, 20) }
    var idx by remember { mutableIntStateOf(0) }
    var playerScore by remember { mutableIntStateOf(0) }
    var botScore by remember { mutableIntStateOf(0) }
    var done by remember { mutableStateOf(false) }

    LaunchedEffect(idx, done) {
        if (!done) {
            delay(2600)
            if ((0..9).random() < 7) botScore += 14
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "20Q Practice vs AI Bot", onBack = onExit)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${state.profile.displayName}: $playerScore", fontWeight = FontWeight.ExtraBold, color = Color(0xFF06D6A0))
            Text("MATHY Bot (AI): $botScore", fontWeight = FontWeight.ExtraBold, color = Color(0xFFFFD166))
        }
        if (done) {
            val won = playerScore >= botScore
            MathyBanner(
                if (won) "You defeated the AI Bot ($playerScore vs $botScore)!" else "AI Bot edged ahead ($botScore vs $playerScore) — rematch!",
                if (won) MathyMood.CELEBRATE else MathyMood.ENCOURAGE,
                state.profile.robotSkinId
            )
            Button(onClick = onExit, modifier = Modifier.fillMaxWidth()) { Text("Back to Arena") }
        } else {
            val q = questions[idx]
            Text("Question ${idx + 1} / 20", fontWeight = FontWeight.Bold)
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surface).padding(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(q.promptText, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold)
            }
            q.options.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { opt ->
                        Button(
                            onClick = {
                                val ok = opt == q.expectedNumericAnswer
                                vm.recordAnswer(q.tableNumber, q.multiplier, opt, q.expectedNumericAnswer, ok, 1800L, "AI 1v1 Practice")
                                if (ok) playerScore += 16
                                if (idx + 1 >= questions.size) done = true else idx++
                            },
                            modifier = Modifier.weight(1f).height(62.dp)
                        ) { Text("$opt", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}

@Composable
fun FriendsChallengeScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<FriendSearchDto>>(emptyList()) }
    var roomCodeInput by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf("Your Player Code: ${state.profile.playerCode}") }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "Friends Challenge", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MathyBanner(statusText, MathyMood.HAPPY, state.profile.robotSkinId)
            }

            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Create & Share Private Room", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        if (vm.repo.supabase.isConfigured && vm.repo.supabase.isSignedIn()) {
                                            vm.repo.supabase.createPrivateRoom("FRIEND_1V1")
                                                .onSuccess { room ->
                                                    statusText = "Created Private Room ${room.roomCode}!"
                                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/plain"
                                                        putExtra(
                                                            Intent.EXTRA_TEXT,
                                                            "Join my TABLE MASTER 25 multiplication duel! Room Code: ${room.roomCode}\nLink: tablemaster25://room/${room.roomCode}"
                                                        )
                                                    }
                                                    context.startActivity(Intent.createChooser(shareIntent, "Invite Friend"))
                                                }
                                                .onFailure { statusText = it.message ?: "Could not create room." }
                                        } else {
                                            statusText = "Sign in or create a free account to use this online feature. You can continue playing without an account."
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Create & Share Room")
                            }
                        }
                        OutlinedTextField(
                            value = roomCodeInput,
                            onValueChange = { roomCodeInput = it.uppercase() },
                            label = { Text("Enter Friend Room Code") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    if (vm.repo.supabase.isConfigured && vm.repo.supabase.isSignedIn()) {
                                        vm.repo.supabase.joinRoomByCode(roomCodeInput)
                                            .onSuccess { statusText = "Joined room ${it.roomCode} (${it.status})! Open Online Competition to play." }
                                            .onFailure { statusText = it.message ?: "Could not join room." }
                                    } else {
                                        statusText = "Sign in or create a free account to use this online feature. You can continue playing without an account."
                                    }
                                }
                            },
                            enabled = roomCodeInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Join Private Room") }
                    }
                }
            }

            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Find Friends by Player ID", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text("Username or TM25-XXXX") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    vm.repo.supabase.searchPlayers(searchQuery)
                                        .onSuccess { results = it; statusText = "Found ${it.size} players." }
                                        .onFailure { statusText = it.message ?: "Search requires Supabase sign-in." }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Search Players") }
                    }
                }
            }

            items(results) { friend ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surface).padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(friend.profile?.displayName ?: friend.playerCode, fontWeight = FontWeight.Bold)
                        Text("${friend.playerCode} • Lv.${friend.profile?.level ?: 1}", fontSize = 12.sp)
                    }
                    Button(onClick = {
                        scope.launch {
                            vm.repo.supabase.sendFriendRequest(friend.id)
                                .onSuccess { statusText = "Invite sent to ${friend.playerCode}!" }
                                .onFailure { statusText = it.message ?: "Invite failed" }
                        }
                    }) { Text("Add") }
                }
            }
        }
    }
}

@Composable
fun LeaderboardScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    val tabs = listOf(
        "all_time_xp" to "All-Time",
        "daily_xp" to "Daily",
        "weekly_xp" to "Weekly",
        "monthly_xp" to "Monthly",
        "friends" to "Friends",
        "accuracy_percent" to "Accuracy",
        "highest_streak" to "Streak"
    )
    var selectedCol by remember { mutableStateOf("all_time_xp") }
    var entries by remember { mutableStateOf<List<LeaderboardEntryDto>>(emptyList()) }
    var infoMsg by remember {
        mutableStateOf(
            "Showing your local profile rank. Sign in or create a free account to use this online " +
                "feature. You can continue playing without an account."
        )
    }

    LaunchedEffect(selectedCol) {
        if (vm.repo.supabase.isConfigured) {
            val res = if (selectedCol == "friends") {
                vm.repo.supabase.fetchFriendsLeaderboard()
            } else {
                vm.repo.supabase.fetchLeaderboard(selectedCol)
            }
            res.onSuccess {
                entries = it
                infoMsg = if (selectedCol == "friends") "Friends Leaderboard (${it.size} players • 60s cached)"
                else "Live Global Leaderboard (${it.size} players • 60s cached)"
            }.onFailure { infoMsg = "Offline or unauthenticated — showing local rank." }
        }
    }

    val acc = if (state.profile.totalQuestionsAnswered == 0) 100
    else (state.profile.totalCorrectAnswers * 100 / state.profile.totalQuestionsAnswered)

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        GameTopBar(title = "Global Leaderboard", onBack = onBack)

        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(tabs) { (col, label) ->
                        FilterChip(selected = selectedCol == col, onClick = { selectedCol = col }, label = { Text(label) })
                    }
                }
            }
            item {
                Text(infoMsg, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF1E2952)).padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("You • ${state.profile.displayName}", fontWeight = FontWeight.ExtraBold, color = Color.White)
                    Text("${state.profile.totalXp} XP • $acc% • 🔥${state.profile.longestStreak}", color = Color(0xFF06D6A0), fontWeight = FontWeight.Bold)
                }
            }
            items(entries.mapIndexed { i, e -> i + 1 to e }) { (rank, entry) ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surface).padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("#$rank  ${entry.displayName}", fontWeight = FontWeight.Bold)
                    Text("${entry.allTimeXp} XP • ${entry.accuracyPercent}%", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
