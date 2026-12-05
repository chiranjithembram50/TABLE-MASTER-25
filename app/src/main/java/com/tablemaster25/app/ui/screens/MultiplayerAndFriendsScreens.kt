package com.tablemaster25.app.ui.screens

import android.content.Intent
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
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tablemaster25.app.data.remote.*
import com.tablemaster25.app.domain.model.GameCatalog
import com.tablemaster25.app.domain.model.DifficultyTier
import com.tablemaster25.app.domain.model.MathQuestion
import com.tablemaster25.app.domain.model.MathQuestionGenerator
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun OnlineCompetitionScreen(
    state: MainUiState,
    vm: AppViewModel,
    initialRoomCode: String = "",
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supabase = vm.repo.supabase
    val isReadyOnline = supabase.isConfigured && supabase.isSignedIn()

    var statusMsg by remember {
        mutableStateOf(
            if (isReadyOnline) "Connected to Supabase! Pick Quick Match, 1v1, Group Battle, or AI Practice."
            else "Sign in or create a free account to use this online feature. You can continue playing without an account — train in the clearly labeled AI Practice mode below!"
        )
    }
    // Only the ROOM ID is remembered locally. Everything else - mode, speed, match id, start time,
    // roster, presence - comes from the server snapshot in `supabase.roomState`. Remembering the
    // join/create response instead is exactly why only one phone used to start a match: that
    // response says match_id = null and nothing ever refreshed it.
    var activeRoomId by remember { mutableStateOf<String?>(null) }
    var matchQuestions by remember { mutableStateOf<List<MatchQuestionDto>>(emptyList()) }
    var tournaments by remember { mutableStateOf<List<TournamentDto>>(emptyList()) }
    var joinCodeInput by remember { mutableStateOf("") }

    // Host-chosen shared configuration, applied at creation and editable until the match starts.
    var chosenMode by remember { mutableStateOf(RoomGameMode.ONLY_TABLE) }
    var chosenSpeed by remember { mutableStateOf(BalloonSpeedLevel.MEDIUM) }

    // The shared countdown. Rendered from SERVER timestamps, never from this device's clock.
    var countdownNumber by remember { mutableIntStateOf(0) }
    var serverSaysGo by remember { mutableStateOf(false) }

    // AI Practice Battle (clearly labeled as AI Bot, never fake human)
    var inAiPractice by remember { mutableStateOf(false) }

    val roomState by supabase.roomState.collectAsState()
    val rtConnected by supabase.isRealtimeConnected.collectAsState()
    val myRoom = roomState?.takeIf { it.roomId == activeRoomId }

    /**
     * Once a match exists, the last snapshot is kept so the game and its result stay on screen after
     * the socket is torn down at the end of the match. Everything that can still change - roster,
     * scores, presence - keeps being re-read from [myRoom] while the room is live, so this is a
     * rendering anchor, not a second source of truth.
     */
    var matchRoom by remember { mutableStateOf<RoomStateDto?>(null) }
    LaunchedEffect(myRoom) {
        val snapshot = myRoom
        if (snapshot != null && snapshot.hasMatch) matchRoom = snapshot
    }

    val liveRoom = myRoom ?: matchRoom
    val selfId = liveRoom?.selfId().orEmpty().ifBlank { supabase.getUserId() }
    val roster = liveRoom?.players ?: emptyList()
    val opponentStatus = OpponentWatcher.status(roster, selfId)
    val opponentName = OpponentWatcher.opponentName(roster, selfId)
    val isHost = liveRoom?.isHost == true
    val matchStarted = matchRoom != null
    val configLocked = matchStarted || myRoom?.status == "COUNTDOWN"

    LaunchedEffect(isReadyOnline, initialRoomCode) {
        if (isReadyOnline) {
            supabase.fetchTournaments().onSuccess { tournaments = it }
            if (initialRoomCode.isNotBlank() && activeRoomId == null) {
                supabase.joinRoomByCode(initialRoomCode).onSuccess {
                    chosenMode = it.gameModeEnum
                    chosenSpeed = it.balloonSpeedLevel
                    activeRoomId = it.roomId
                    statusMsg = "Joined invited room ${it.roomCode} (${it.status})"
                }
            }
        }
    }

    // ONE effect owns the whole room lifecycle: subscribe, refresh, poll, and always clean up.
    // The subscription now covers multiplayer_rooms, multiplayer_players AND multiplayer_matches;
    // watching only multiplayer_players (as before) meant starting a match produced no event at all.
    LaunchedEffect(activeRoomId) {
        val roomId = activeRoomId ?: return@LaunchedEffect
        matchQuestions = emptyList()
        matchRoom = null
        serverSaysGo = false
        countdownNumber = 0
        supabase.connectRealtimeRoom(roomId)
        // Read the authoritative state at once: a change that happened before this socket opened,
        // while the app was backgrounded, or over a dropped connection must not be missed.
        supabase.getRoomState(roomId)
        while (isActive && activeRoomId == roomId) {
            val snap = supabase.roomState.value
            val matchId = snap?.matchId?.takeIf { it.isNotBlank() }
            if (matchId != null && matchQuestions.isEmpty()) {
                supabase.fetchMatchQuestions(matchId).onSuccess { matchQuestions = it }
            }
            val connected = supabase.isRealtimeConnected.value
            delay(if (connected) 15_000L else 5_000L)
            // Safety net: when Realtime is not delivering, pull the same snapshot instead of
            // trusting a local timer or leaving the screen stuck on the lobby.
            if (!connected) supabase.getRoomState(roomId)
        }
    }

    // App lifecycle: on resume re-read the server state (a delayed event may have been missed);
    // on stop tell the server we went away so the opponent sees "reconnecting" immediately rather
    // than only after the grace period.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, activeRoomId) {
        val observer = LifecycleEventObserver { _, event ->
            val roomId = activeRoomId
            if (roomId != null) {
                when (event) {
                    Lifecycle.Event.ON_RESUME -> scope.launch { supabase.getRoomState(roomId) }
                    Lifecycle.Event.ON_STOP -> scope.launch { supabase.markRoomDisconnected(roomId) }
                    else -> Unit
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            supabase.disconnectRealtime()
        }
    }

    // Shared countdown: derived from starts_at and server_now, which arrive in the SAME response,
    // so their difference is correct even if this phone's clock is wrong. serverSaysGo is sticky -
    // it is cleared only when the room changes - so a snapshot that stops updating mid-match cannot
    // throw a player back out of a game they are already playing.
    val startsAt = liveRoom?.startsAt
    val serverNow = liveRoom?.serverNow
    LaunchedEffect(startsAt, serverNow) {
        val countdown = MatchCountdown.from(startsAt, serverNow) ?: return@LaunchedEffect
        while (isActive) {
            if (countdown.hasStarted()) {
                countdownNumber = 0
                serverSaysGo = true
                break
            }
            countdownNumber = countdown.displayNumber()
            delay(100L)
        }
    }

    fun leaveRoom() {
        val leavingRoomId = activeRoomId
        activeRoomId = null
        matchQuestions = emptyList()
        matchRoom = null
        serverSaysGo = false
        countdownNumber = 0
        scope.launch {
            if (leavingRoomId != null) supabase.leaveRoom(leavingRoomId, permanent = true)
            else supabase.disconnectRealtime()
        }
    }

    if (inAiPractice) {
        AiPracticeBattleRunner(
            state = state,
            vm = vm,
            onExit = { inAiPractice = false }
        )
        return
    }

    // BOTH phones take this branch from the same server row: the match exists, the shared start
    // instant has passed, and the questions are the same 20 rows read from the same match id.
    val playingRoom = matchRoom
    if (playingRoom != null && serverSaysGo && matchQuestions.isNotEmpty()) {
        LiveSupabaseMatchRunner(
            matchId = playingRoom.matchId.orEmpty(),
            roomCode = playingRoom.roomCode,
            gameMode = playingRoom.gameModeEnum,
            balloonSpeed = playingRoom.balloonSpeedLevel,
            roster = roster,
            selfId = selfId,
            opponentStatus = opponentStatus,
            opponentName = opponentName,
            offlineGraceSeconds = playingRoom.offlineGraceSeconds,
            questions = matchQuestions,
            vm = vm,
            onLeave = ::leaveRoom
        )
        return
    }

    // The countdown both phones see: 3, 2, 1, START - anchored to the server start instant.
    val countingRoom = playingRoom
    if (countingRoom != null && !serverSaysGo) {
        Column(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            GameTopBar(title = "Room ${countingRoom.roomCode}", onBack = ::leaveRoom)
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("MATCH STARTING", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = Color(0xFF4CC9F0))
                Text(
                    if (countdownNumber > 0) "$countdownNumber" else "START",
                    fontSize = if (countdownNumber > 0) 96.sp else 56.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF06D6A0)
                )
                Text(
                    "Both players start together at the same server time.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    "${countingRoom.gameModeEnum.label} • ${countingRoom.balloonSpeedLevel.label} SPEED",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                OutlinedButton(onClick = ::leaveRoom, modifier = Modifier.fillMaxWidth()) { Text("Leave Room") }
            }
        }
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

            // ---------------------------------------------------------------- waiting room
            val lobbyRoom = myRoom?.takeIf { !matchStarted }
            if (lobbyRoom != null) {
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Waiting in Room: ${lobbyRoom.roomCode}", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                            Text("Players joined (${roster.size}/${lobbyRoom.maxPlayers}):", fontWeight = FontWeight.Bold)
                            roster.forEach { p ->
                                Text("• ${p.displayName}${if (p.isHost) " (HOST)" else ""}${if (p.isSelf) " — you" else ""} (Score: ${p.score})")
                            }
                            Text(
                                if (isHost) "You are the host. Choose the game mode, then press START MATCH. Your friend's phone starts automatically."
                                else "Waiting for $opponentName (the host) to press START. Your game opens automatically - do not press anything.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (opponentStatus != OpponentStatus.CONNECTED) {
                                Text(opponentStatus.banner(opponentName), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD166))
                            }
                            if (!rtConnected) {
                                Text(
                                    "Reconnecting to the live room - the current state is re-read from the server as soon as it is back.",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isHost) {
                                Button(
                                    onClick = {
                                        val roomId = myRoom.roomId
                                        scope.launch {
                                            supabase.startMatch(roomId)
                                                .onFailure { statusMsg = it.message ?: "Could not start the match." }
                                        }
                                    },
                                    enabled = isReadyOnline && roster.count { !it.isSelf } > 0,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("START MATCH") }
                                if (roster.count { !it.isSelf } == 0) {
                                    Text(
                                        "A second real player must join before you can start.",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = {
                                        val code = lobbyRoom.roomCode
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(
                                                Intent.EXTRA_TEXT,
                                                "Join my TABLE MASTER 25 duel! Room Code: $code\nLink: tablemaster25://room/$code"
                                            )
                                        }
                                        context.startActivity(Intent.createChooser(shareIntent, "Invite Friend"))
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Share Code")
                                }
                                OutlinedButton(onClick = ::leaveRoom, modifier = Modifier.weight(1f)) { Text("Leave Queue") }
                            }
                        }
                    }
                }
            }

            // ------------------------------------------------- room game mode + balloon speed
            if (myRoom == null || !configLocked) {
                item {
                    GameModeAndSpeedPicker(
                        enabled = isReadyOnline,
                        locked = configLocked,
                        mode = myRoom?.gameModeEnum ?: chosenMode,
                        speed = myRoom?.balloonSpeedLevel ?: chosenSpeed,
                        onModeChange = { picked ->
                            chosenMode = picked
                            val roomId = myRoom?.roomId
                            if (roomId != null && isHost) {
                                scope.launch {
                                    supabase.setRoomGameMode(roomId, picked, myRoom?.balloonSpeedLevel ?: chosenSpeed)
                                        .onFailure { statusMsg = it.message ?: "Could not save the game mode." }
                                }
                            }
                        },
                        onSpeedChange = { picked ->
                            chosenSpeed = picked
                            val roomId = myRoom?.roomId
                            if (roomId != null && isHost) {
                                scope.launch {
                                    supabase.setRoomGameMode(roomId, myRoom?.gameModeEnum ?: chosenMode, picked)
                                        .onFailure { statusMsg = it.message ?: "Could not save the balloon speed." }
                                }
                            }
                        },
                        heading = if (myRoom == null) "Room Game Mode" else "Room ${myRoom.roomCode} Game Mode",
                        footnote = if (myRoom == null) {
                            "Both players play the same mode with the same settings. Choose before creating or joining."
                        } else {
                            "Saved to the room. Your opponent sees this immediately. Locked once the match starts."
                        }
                    )
                }
            } else {
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Room Game Mode (locked)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                            Text("${liveRoom!!.gameModeEnum.label} • ${liveRoom!!.balloonSpeedLevel.label} SPEED", fontWeight = FontWeight.Bold)
                            Text(
                                "The match has started, so the mode and speed can no longer change for either player.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // ------------------------------------------------------------ private room create/join
            if (myRoom == null) {
                item {
                    Card(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Private Room Duel", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                            Button(
                                onClick = {
                                    scope.launch {
                                        statusMsg = "Creating your room..."
                                        supabase.createPrivateRoom("FRIEND_1V1", chosenMode, chosenSpeed)
                                            .onSuccess {
                                                activeRoomId = it.roomId
                                                joinCodeInput = ""
                                                statusMsg = "Room ${it.roomCode} created. Share the code - your friend's phone starts when you press START MATCH."
                                            }
                                            .onFailure { statusMsg = it.message ?: "Could not create the room." }
                                    }
                                },
                                enabled = isReadyOnline,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Create Private Room")
                            }
                            OutlinedTextField(
                                value = joinCodeInput,
                                onValueChange = { joinCodeInput = it.uppercase() },
                                label = { Text("Enter Friend Room Code") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    scope.launch {
                                        supabase.joinRoomByCode(joinCodeInput)
                                            .onSuccess {
                                                chosenMode = it.gameModeEnum
                                                chosenSpeed = it.balloonSpeedLevel
                                                activeRoomId = it.roomId
                                                statusMsg = "Joined room ${it.roomCode}. Waiting for the host to start."
                                            }
                                            .onFailure { statusMsg = it.message ?: "Could not join room." }
                                    }
                                },
                                enabled = isReadyOnline && joinCodeInput.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Join Private Room") }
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
                                                activeRoomId = it.roomId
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
                                            .onSuccess { activeRoomId = it.roomId; statusMsg = "Joined 4-player room ${it.roomCode}" }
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
                                            .onSuccess { activeRoomId = it.roomId; statusMsg = "Joined 8-player room ${it.roomCode}" }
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
                                            .onSuccess { activeRoomId = it.roomId; statusMsg = "Joined 10-player room ${it.roomCode}" }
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

/**
 * The ONLY game-mode choice offered for a room: the two game types the app already ships.
 *
 * Deliberately nothing else appears here - no unrelated game types, no extra configuration. When
 * BALLOON POP-UP is selected a horizontal five-level speed slider appears; MEDIUM is the default
 * and reproduces the single-player balloon drift exactly.
 */
@Composable
private fun GameModeAndSpeedPicker(
    enabled: Boolean,
    locked: Boolean,
    mode: RoomGameMode,
    speed: BalloonSpeedLevel,
    onModeChange: (RoomGameMode) -> Unit,
    onSpeedChange: (BalloonSpeedLevel) -> Unit,
    heading: String,
    footnote: String
) {
    Card(shape = RoundedCornerShape(20.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(heading, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            Text(footnote, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                RoomGameMode.entries.forEach { option ->
                    val selected = option == mode
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (selected) Color(0xFF4CC9F0).copy(alpha = 0.22f) else MaterialTheme.colorScheme.surface)
                            .border(
                                2.dp,
                                if (selected) Color(0xFF4CC9F0) else MaterialTheme.colorScheme.outlineVariant,
                                RoundedCornerShape(16.dp)
                            )
                            .clickable(enabled = enabled && !locked) { onModeChange(option) }
                            .padding(12.dp)
                    ) {
                        Text(option.label, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                        Text(option.description, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (selected) "SELECTED" else "TAP TO CHOOSE", fontSize = 10.sp, fontWeight = FontWeight.Bold,
                            color = if (selected) Color(0xFF06D6A0) else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (mode == RoomGameMode.BALLOON_POPUP) {
                Text("BALLOON POP-UP SPEED", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                Text(
                    "Selected speed: ${speed.label}",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = Color(0xFF06D6A0)
                )
                Slider(
                    value = speed.wire.toFloat(),
                    onValueChange = { onSpeedChange(BalloonSpeedLevel.fromWire(it.roundToInt())) },
                    valueRange = 1f..5f,
                    steps = 3,
                    enabled = enabled && !locked
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    BalloonSpeedLevel.entries.forEach { level ->
                        Text(
                            level.label,
                            fontSize = 9.sp,
                            fontWeight = if (level == speed) FontWeight.ExtraBold else FontWeight.Normal,
                            color = if (level == speed) Color(0xFF4CC9F0) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(
                    "Balloons drift ${if (speed.multiplier > 1f) "faster" else if (speed.multiplier < 1f) "slower" else "at the normal rate"} on both phones.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Runs the live match on BOTH game modes, from the same server-issued question list.
 *
 * [gameMode] and [balloonSpeed] come from the room row, never from local choice, so the two phones
 * cannot diverge. Nothing here decides when the match starts - the caller only reaches this
 * composable once the server's shared `starts_at` has passed.
 */
@Composable
private fun LiveSupabaseMatchRunner(
    matchId: String,
    roomCode: String,
    gameMode: RoomGameMode,
    balloonSpeed: BalloonSpeedLevel,
    roster: List<RoomStatePlayerDto>,
    selfId: String,
    opponentStatus: OpponentStatus,
    opponentName: String,
    offlineGraceSeconds: Int,
    questions: List<MatchQuestionDto>,
    vm: AppViewModel,
    onLeave: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var qIndex by remember { mutableIntStateOf(0) }
    var qStart by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lastStatus by remember {
        mutableStateOf("${gameMode.label} • Room $roomCode • balloon speed ${balloonSpeed.label}")
    }
    var finished by remember { mutableStateOf(false) }
    var finalizedResult by remember { mutableStateOf<FinalizeMatchResponse?>(null) }
    /**
     * Guards against submitting the result twice: a double tap, a retried request or both phones
     * finishing at the same moment must produce exactly ONE finalize call from this device. The
     * server is idempotent as well, so even that cannot pay twice.
     */
    var finalizeInFlight by remember { mutableStateOf(false) }

    fun finishMatch(reason: String) {
        if (finished || finalizeInFlight) return
        finalizeInFlight = true
        finished = true
        scope.launch {
            vm.repo.supabase.finalizeMatch(matchId)
                .onSuccess { res -> finalizedResult = res }
                .onFailure { err -> lastStatus = err.message ?: "Could not record the result." }
            finalizeInFlight = false
            // The subscription is torn down only after the result is stored centrally, so the
            // opponent still receives the final scores.
            vm.repo.supabase.disconnectRealtime()
        }
        lastStatus = reason
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GameTopBar(title = "Live Match • $roomCode", onBack = onLeave)

        // Live scoreboard, from the server roster - never from a locally remembered list.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            roster.take(4).forEach { p ->
                Column(
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surface).padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (p.userId == selfId) "${p.displayName} (you)" else p.displayName,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text("${p.score} pts", fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF06D6A0))
                    if (p.presence.isGone) {
                        Text(
                            if (p.presence == PlayerPresence.LEFT) "LEFT" else "OFFLINE",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFFF6B6B)
                        )
                    } else if (p.presence == PlayerPresence.DISCONNECTED) {
                        Text("RECONNECTING", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD166))
                    }
                }
            }
        }

        // Opponent status. Shown as soon as the SERVER says so, never from one delayed event.
        if (opponentStatus != OpponentStatus.CONNECTED && opponentStatus != OpponentStatus.WAITING_FOR_PLAYER) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        opponentStatus.banner(opponentName),
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 13.sp,
                        color = if (opponentStatus == OpponentStatus.RECONNECTING) Color(0xFFFFD166) else Color(0xFFFF6B6B)
                    )
                    if (opponentStatus == OpponentStatus.RECONNECTING) {
                        Text(
                            "They have $offlineGraceSeconds seconds to come back before the match is awarded to you.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (opponentStatus.forfeitAvailable) {
                        Text(
                            "You can keep playing to the end, or finish now and win by forfeit. The result is stored once on the server.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { finishMatch("Opponent is gone - finishing by forfeit.") },
                            enabled = !finished,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("FINISH & WIN BY FORFEIT") }
                    }
                }
            }
        }

        Text(lastStatus, fontSize = 13.sp, color = Color(0xFF4CC9F0))

        if (finished || qIndex >= questions.size) {
            val result = finalizedResult
            val winnerName = result?.winnerName?.takeIf { it.isNotBlank() }
                ?: roster.maxByOrNull { it.score }?.displayName
                ?: "You"
            val winnerScore = result?.winnerScore ?: roster.maxByOrNull { it.score }?.score ?: 0
            val iWon = result?.winnerId?.let { it == selfId } ?: false
            val headline = when {
                result == null -> "Recording the match result on the server..."
                result.isNoWinner ->
                    "Match complete - no winner. Nobody stayed in the room, so no rewards were given."
                result.isForfeit && iWon ->
                    "You won by forfeit! $opponentName left the match. +$winnerScore pts"
                result.isForfeit -> "$winnerName won by forfeit ($winnerScore pts)."
                iWon -> "You won the duel! $winnerScore pts"
                else -> "Match complete. Winner: $winnerName ($winnerScore pts)"
            }
            MathyBanner(
                headline,
                when {
                    result == null -> MathyMood.HAPPY
                    iWon -> MathyMood.CELEBRATE
                    else -> MathyMood.ENCOURAGE
                }
            )
            Button(onClick = onLeave, modifier = Modifier.fillMaxWidth()) { Text("Exit Arena") }
        } else if (gameMode == RoomGameMode.BALLOON_POPUP) {
            MultiplayerBalloonField(
                question = questions[qIndex],
                speedLevel = balloonSpeed,
                progressLabel = "Question ${qIndex + 1} / ${questions.size}",
                onPopped = { pickedValue ->
                    val elapsed = (System.currentTimeMillis() - qStart).coerceAtLeast(250L)
                    val question = questions[qIndex]
                    scope.launch {
                        vm.repo.supabase.submitMatchAnswer(matchId, question.questionIndex, pickedValue, elapsed)
                            .onSuccess { res ->
                                lastStatus = if (res.isCorrect) "Popped +${res.pointsAwarded} pts!" else "Missed! Answer was ${res.correctAnswer}"
                            }
                            .onFailure { lastStatus = it.message ?: "Submit error" }
                        if (qIndex + 1 >= questions.size) finishMatch("All balloons popped - recording the result.")
                        else {
                            qIndex++
                            qStart = System.currentTimeMillis()
                        }
                    }
                }
            )
        } else {
            val q = questions[qIndex]
            Text("Question ${qIndex + 1} / ${questions.size}", fontWeight = FontWeight.Bold)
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
                                    if (qIndex + 1 >= questions.size) finishMatch("All questions answered - recording the result.")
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

/**
 * The BALLOON POP-UP field for a live match.
 *
 * The drift is the single-player Balloon Pop movement exactly - the same 45 ms tick, the same
 * per-balloon offset, the same wrap point and the same 74.dp circle - with one difference: the base
 * drift is `balloonSpeed.baseSpeed()` from the room row instead of a hard-coded 0.012f. MEDIUM is
 * 0.012f, so the default reproduces existing behaviour, and the other four levels are the only
 * thing that changes. Scoring stays server-side and identical to ONLY TABLE.
 */
@Composable
private fun MultiplayerBalloonField(
    question: MatchQuestionDto,
    speedLevel: BalloonSpeedLevel,
    progressLabel: String,
    onPopped: (value: Int) -> Unit
) {
    // One balloon per option, laid out exactly like the single-player game.
    val balloons = remember(question.questionIndex, speedLevel) {
        val cols = listOf(Color(0xFF4CC9F0), Color(0xFFFF6B6B), Color(0xFF06D6A0), Color(0xFFFFD166))
        question.options.mapIndexed { idx, opt ->
            Balloon(
                value = opt,
                xFraction = 0.12f + idx * 0.23f,
                yFraction = 0.72f + (idx % 2) * 0.12f,
                color = cols[idx % cols.size],
                speed = speedLevel.baseSpeed() + (idx % 2) * 0.004f
            )
        }
    }
    var drifting by remember(question.questionIndex) { mutableStateOf(balloons) }

    LaunchedEffect(question.questionIndex, speedLevel) {
        while (isActive) {
            delay(45L)
            drifting = drifting.map { b ->
                val ny = b.yFraction - b.speed
                b.copy(yFraction = if (ny < 0.05f) 0.85f else ny)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        Text(progressLabel, fontWeight = FontWeight.Bold)
        Text("SPEED: ${speedLevel.label}", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFFFFD166))
        Box(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("Pop: ${question.tableNumber} × ${question.multiplier} = ?", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold)
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF0E1B42))
        ) {
            val maxW = constraints.maxWidth.toFloat()
            val maxH = constraints.maxHeight.toFloat()
            drifting.forEach { b ->
                Box(
                    modifier = Modifier
                        .offset { IntOffset((b.xFraction * maxW).roundToInt(), (b.yFraction * maxH).roundToInt()) }
                        .size(74.dp)
                        .clip(CircleShape)
                        .background(b.color)
                        .border(2.dp, Color.White.copy(alpha = 0.6f), CircleShape)
                        .clickable { onPopped(b.value) },
                    contentAlignment = Alignment.Center
                ) {
                    Text("${b.value}", color = Color(0xFF091024), fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                }
            }
        }
    }
}

/** A single drifting answer balloon in the multiplayer field. Mirrors the single-player layout. */
private data class Balloon(
    val value: Int,
    val xFraction: Float,
    val yFraction: Float,
    val color: Color,
    val speed: Float
)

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
    onBack: () -> Unit,
    /**
     * Called with the shared room id after a challenge is accepted, so both phones land on the same
     * match screen with the same server countdown. Defaults to a no-op so existing previews and
     * call sites keep compiling.
     */
    onOpenMatch: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supabase = vm.repo.supabase
    var searchQuery by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<FriendSearchDto>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }
    var roomCodeInput by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf("Your Player Code: ${state.profile.playerCode}") }
    var friends by remember { mutableStateOf<List<FriendEntryDto>>(emptyList()) }
    var incoming by remember { mutableStateOf<List<FriendRequestEntryDto>>(emptyList()) }
    var outgoing by remember { mutableStateOf<List<FriendRequestEntryDto>>(emptyList()) }
    var invitations by remember { mutableStateOf<List<GameInvitationEntryDto>>(emptyList()) }
    var challengeMode by remember { mutableStateOf("ONLY_TABLE") }
    var challengeSpeed by remember { mutableStateOf(3) }
    val pendingInvitations by supabase.pendingInvitations.collectAsState()

    /**
     * Re-reads every social row from Supabase. The database - not this screen's memory - decides
     * who is a friend, what a request's status is and which invitations are still open.
     */
    suspend fun refreshSocial() {
        supabase.fetchFriends().onSuccess { friends = it }
        supabase.fetchFriendRequests("INCOMING").onSuccess { incoming = it }
        supabase.fetchFriendRequests("OUTGOING").onSuccess { outgoing = it }
        supabase.fetchGameInvitations().onSuccess { invitations = it }
    }

    LaunchedEffect(Unit) {
        if (supabase.isConfigured && supabase.isSignedIn()) {
            supabase.connectRealtimeSocial()
            refreshSocial()
        }
    }

    // A Realtime event changes the badge; the lists follow from the same authoritative re-read.
    LaunchedEffect(pendingInvitations.size) {
        if (supabase.isConfigured && supabase.isSignedIn()) refreshSocial()
    }

    // Coming back from the background must restore the real state, not a remembered snapshot.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                supabase.connectRealtimeSocial()
                supabase.refreshPendingInvitations()
                scope.launch { refreshSocial() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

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
                                                    statusText = "Created Private Room ${room.roomCode}! Pick ONLY TABLE or BALLOON POP-UP in Online Competition, then press START MATCH - your friend's phone starts automatically."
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
                                            .onSuccess { statusText = "Joined room ${it.roomCode} (${it.status})! Open Online Competition - the game opens automatically when the host presses START." }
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
                        Text("Find Friend by Player ID", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text(
                            "Search with a Player ID only. Nobody's email address or private account detail is ever shown.",
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text("Player ID (TM25-XXXXXX)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    searched = true
                                    supabase.searchPlayers(searchQuery)
                                        .onSuccess { found ->
                                            results = found
                                            statusText = if (found.isEmpty()) {
                                                "PLAYER NOT FOUND"
                                            } else {
                                                "Found ${found.first().displayName} (${found.first().playerCode})."
                                            }
                                        }
                                        .onFailure { statusText = it.message ?: "Search requires Supabase sign-in." }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("SEARCH") }
                        if (searched && results.isEmpty()) {
                            Text(
                                "PLAYER NOT FOUND",
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            items(results) { friend ->
                SocialCard {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(friend.displayName, fontWeight = FontWeight.Bold)
                        Text("${friend.playerCode} \u2022 Lv.${friend.level}", fontSize = 12.sp)
                    }
                    FriendAvatar(friend.avatarId, friend.displayName)
                    when {
                        friend.isSelf -> SocialChip("THIS IS YOU")
                        friend.relationship == "ALREADY_FRIENDS" -> SocialChip("FRIENDS")
                        friend.relationship == "REQUEST_SENT" -> SocialChip("REQUEST SENT")
                        friend.relationship == "REQUEST_RECEIVED" -> Button(onClick = {
                            scope.launch {
                                val requestId = friend.requestId
                                if (requestId != null) {
                                    supabase.respondToFriendRequest(requestId, true)
                                        .onSuccess { statusText = "You are now friends with ${friend.displayName}." }
                                        .onFailure { statusText = it.message ?: "Could not accept." }
                                    refreshSocial()
                                }
                            }
                        }) { Text("ACCEPT") }
                        else -> Button(onClick = {
                            scope.launch {
                                supabase.sendFriendRequest(friend.id)
                                    .onSuccess { result ->
                                        statusText = when (result.status) {
                                            "SENT" -> "FRIEND REQUEST SENT"
                                            "ALREADY_PENDING" -> "Your friend request is already waiting."
                                            "ALREADY_FRIENDS" -> "You are already friends."
                                            "THEY_ALREADY_ASKED" -> "${friend.displayName} already asked you - accept it below."
                                            else -> result.message
                                        }
                                    }
                                    .onFailure { statusText = it.message ?: "Invite failed" }
                                refreshSocial()
                            }
                        }) { Text("SEND FRIEND REQUEST") }
                    }
                }
            }

            if (incoming.isNotEmpty()) {
                item { SectionTitle("Friend Requests (${incoming.size})") }
                items(incoming) { request ->
                    SocialCard {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(request.displayName, fontWeight = FontWeight.Bold)
                            Text("${request.playerCode} \u2022 Lv.${request.level}", fontSize = 12.sp)
                        }
                        FriendAvatar(request.avatarId, request.displayName)
                        Button(onClick = {
                            scope.launch {
                                supabase.respondToFriendRequest(request.requestId, true)
                                    .onSuccess { statusText = "You are now friends with ${request.displayName}." }
                                    .onFailure { statusText = it.message ?: "Could not accept." }
                                refreshSocial()
                            }
                        }) { Text("ACCEPT") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                supabase.respondToFriendRequest(request.requestId, false)
                                    .onSuccess { statusText = "Request from ${request.displayName} rejected." }
                                    .onFailure { statusText = it.message ?: "Could not reject." }
                                refreshSocial()
                            }
                        }) { Text("REJECT") }
                    }
                }
            }

            if (outgoing.isNotEmpty()) {
                item { SectionTitle("Requests You Sent") }
                items(outgoing) { request ->
                    SocialCard {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(request.displayName, fontWeight = FontWeight.Bold)
                            Text("${request.playerCode} \u2022 ${request.status}", fontSize = 12.sp)
                        }
                        SocialChip(request.status)
                    }
                }
            }

            item { SectionTitle("Friends (${friends.size})") }
            if (friends.isEmpty()) {
                item { Text("No friends yet. Find a player by their Player ID and send a request.", fontSize = 12.sp) }
            }
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Challenge Settings", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = challengeMode == "ONLY_TABLE",
                                onClick = { challengeMode = "ONLY_TABLE" },
                                label = { Text("ONLY TABLE") }
                            )
                            FilterChip(
                                selected = challengeMode == "BALLOON_POPUP",
                                onClick = { challengeMode = "BALLOON_POPUP" },
                                label = { Text("BALLOON POP-UP") }
                            )
                        }
                        Text("Balloon speed: $challengeSpeed", fontSize = 12.sp)
                        Slider(
                            value = challengeSpeed.toFloat(),
                            onValueChange = { challengeSpeed = it.toInt().coerceIn(1, 5) },
                            valueRange = 1f..5f,
                            steps = 3
                        )
                    }
                }
            }
            items(friends) { friend ->
                SocialCard {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(friend.displayName, fontWeight = FontWeight.Bold)
                        Text("${friend.playerCode} \u2022 Lv.${friend.level}", fontSize = 12.sp)
                    }
                    FriendAvatar(friend.avatarId, friend.displayName)
                    Button(onClick = {
                        scope.launch {
                            supabase.sendGameInvitation(friend.userId, challengeMode, challengeSpeed)
                                .onSuccess { result ->
                                    statusText = when (result.status) {
                                        "SENT" -> "GAME REQUEST SENT - WAITING FOR OPPONENT"
                                        "ALREADY_PENDING" -> "Your challenge is already waiting for ${friend.displayName}."
                                        "THEY_ALREADY_CHALLENGED" -> "${friend.displayName} already challenged you - answer it below."
                                        else -> result.message
                                    }
                                }
                                .onFailure { statusText = it.message ?: "Could not send the challenge." }
                            refreshSocial()
                        }
                    }) { Text("CHALLENGE") }
                }
            }

            val openInvitations = invitations.filter { it.status == "PENDING" }
            if (openInvitations.isNotEmpty()) {
                item { SectionTitle("Game Invitations") }
                items(openInvitations) { invitation ->
                    SocialCard {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (invitation.direction == "INCOMING") "GAME INVITATION" else "WAITING FOR OPPONENT",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 13.sp
                            )
                            Text("${invitation.displayName} \u2022 ${invitation.playerCode}", fontSize = 12.sp)
                            Text(
                                "${invitation.gameMode.replace('_', ' ')} \u2022 speed ${invitation.balloonSpeed} \u2022 ${invitation.secondsLeft}s left",
                                fontSize = 12.sp
                            )
                        }
                        if (invitation.direction == "INCOMING") {
                            Button(onClick = {
                                scope.launch {
                                    supabase.respondToGameInvitation(invitation.invitationId, true)
                                        .onSuccess { accepted ->
                                            statusText = "Challenge accepted - the match is already starting."
                                            val roomId = accepted.roomId
                                            if (!roomId.isNullOrBlank()) {
                                                supabase.connectRealtimeRoom(roomId)
                                                onOpenMatch(roomId)
                                            }
                                        }
                                        .onFailure { statusText = it.message ?: "Could not accept the challenge." }
                                    refreshSocial()
                                }
                            }) { Text("ACCEPT") }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    supabase.respondToGameInvitation(invitation.invitationId, false)
                                        .onSuccess { statusText = "Challenge declined." }
                                        .onFailure { statusText = it.message ?: "Could not decline." }
                                    refreshSocial()
                                }
                            }) { Text("REJECT") }
                        } else {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    supabase.cancelGameInvitation(invitation.invitationId)
                                        .onSuccess { statusText = "Challenge cancelled." }
                                        .onFailure { statusText = it.message ?: "Could not cancel." }
                                    refreshSocial()
                                }
                            }) { Text("CANCEL") }
                        }
                    }
                }
            }

            val answered = invitations.filter { it.status != "PENDING" }.take(5)
            if (answered.isNotEmpty()) {
                item { SectionTitle("Recent Challenge Results") }
                items(answered) { invitation ->
                    SocialCard {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${invitation.displayName} \u2022 ${invitation.playerCode}", fontWeight = FontWeight.Bold)
                            Text(invitation.status, fontSize = 12.sp)
                        }
                        SocialChip(invitation.status)
                        if (invitation.status == "ACCEPTED" && !invitation.roomId.isNullOrBlank()) {
                            Button(onClick = {
                                val roomId = invitation.roomId
                                if (roomId != null) {
                                    supabase.connectRealtimeRoom(roomId)
                                    onOpenMatch(roomId)
                                }
                            }) { Text("OPEN MATCH") }
                        }
                    }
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


// =====================================================================================
// Friend system building blocks (migration 010)
// =====================================================================================

/**
 * The GAME INVITATION card. It is rendered by MainActivity ABOVE the NavHost, so an invitation
 * reaches a player on ANY screen - not only while the Friends screen is open - and receiving one
 * never starts a game: only ACCEPT does, and only the server's answer creates the match.
 */
@Composable
fun GameInvitationBanner(
    invitations: List<GameInvitationEntryDto>,
    onRespond: (invitationId: String, accept: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    if (invitations.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        invitations.forEach { invitation ->
            Card(shape = RoundedCornerShape(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FriendAvatar(invitation.avatarId, invitation.displayName)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("GAME INVITATION", fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                        Text("${invitation.displayName} \u2022 ${invitation.playerCode}", fontSize = 12.sp)
                        Text(
                            "${invitation.gameMode.replace('_', ' ')} \u2022 speed ${invitation.balloonSpeed} \u2022 ${invitation.secondsLeft}s left",
                            fontSize = 12.sp
                        )
                    }
                    Button(onClick = { onRespond(invitation.invitationId, true) }) { Text("ACCEPT") }
                    OutlinedButton(onClick = { onRespond(invitation.invitationId, false) }) { Text("REJECT") }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
}

/** One row of the social lists: the same card shape the rest of this screen already uses. */
@Composable
private fun SocialCard(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

/** A status the player cannot act on any more. */
@Composable
private fun SocialChip(label: String) {
    Text(
        label,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

/**
 * The friend's avatar, coloured from the same shop catalogue the profile screen uses, with their
 * initial as the mark. Only public fields are involved: an avatar id, never anything private.
 */
@Composable
private fun FriendAvatar(avatarId: String?, displayName: String) {
    val colour = Color(
        GameCatalog.shopItems.firstOrNull { it.id == avatarId }?.previewHex ?: 0xFF4CC9F0
    )
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(colour),
        contentAlignment = Alignment.Center
    ) {
        Text(
            displayName.trim().take(1).uppercase(),
            color = Color.White,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 15.sp
        )
    }
}
