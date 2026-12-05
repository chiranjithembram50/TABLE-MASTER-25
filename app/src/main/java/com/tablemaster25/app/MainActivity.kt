package com.tablemaster25.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.tablemaster25.app.data.remote.OAuthCallbackParser
import com.tablemaster25.app.domain.model.GameModeId
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.components.ConfettiBurstOverlay
import com.tablemaster25.app.ui.screens.*
import com.tablemaster25.app.ui.theme.TableMasterTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val viewModel: AppViewModel by viewModels {
        AppViewModel.Factory(application as TableMasterApp)
    }

    /**
     * OAuth deep links captured before/while Compose is running
     * (`tablemaster25://auth-callback#access_token=...` or `?code=...`).
     */
    private val pendingOAuthCallback = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        captureOAuthCallback(intent)
        val deepLinkRoomCode = if (OAuthCallbackParser.isAuthCallback(intent?.data?.toString())) {
            ""
        } else {
            intent?.data?.lastPathSegment.orEmpty()
        }

        setContent {
            val state by viewModel.uiState.collectAsState()
            val navController = rememberNavController()
            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()

            // Finish the Supabase OAuth flow as soon as the browser redirects back, then show the
            // real result on the Account & Sync card.
            val oauthCallback by pendingOAuthCallback.collectAsState()
            LaunchedEffect(oauthCallback) {
                val uri = oauthCallback ?: return@LaunchedEffect
                pendingOAuthCallback.value = null
                // Covers OAuth tokens/PKCE codes AND the token-free notices that the
                // TABLE MASTER 25 verification website sends back into the app.
                viewModel.handleAuthCallback(uri)
                navController.navigate(AppRoute.ProfileSettings.route) { launchSingleTop = true }
            }

            LaunchedEffect(state.bannerNotification) {
                val msg = state.bannerNotification ?: return@LaunchedEffect
                snackbarHostState.showSnackbar(msg)
                viewModel.clearBanner()
            }

            TableMasterTheme(
                themeMode = state.settings.themeMode,
                themeSkinId = state.profile.themeId
            ) {
                val startDest = if (state.profile.onboardingCompleted) {
                    AppRoute.Dashboard.route
                } else {
                    AppRoute.Onboarding.route
                }

                // The friend-system channel is app-wide, so a challenge that arrives while the
                // player is anywhere in the app is delivered without a restart or a manual refresh.
                LaunchedEffect(Unit) {
                    viewModel.repo.supabase.connectRealtimeSocial()
                    viewModel.repo.supabase.refreshPendingInvitations()
                }

                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = startDest
                        ) {
                            composable(AppRoute.Onboarding.route) {
                                OnboardingScreen(
                                    vm = viewModel,
                                    onDone = {
                                        navController.navigate(AppRoute.Dashboard.route) {
                                            popUpTo(AppRoute.Onboarding.route) { inclusive = true }
                                        }
                                    }
                                )
                            }
                            composable(AppRoute.Dashboard.route) {
                                DashboardScreen(
                                    state = state,
                                    onNavigate = { route -> navController.navigate(route) }
                                )
                            }
                            composable(AppRoute.LearnTables.route) {
                                LearnTablesScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.DailyMission.route) {
                                DailyMissionScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.PlayGames.route) {
                                PlayGamesHubScreen(
                                    state = state,
                                    onSelectMode = { mode ->
                                        navController.navigate(AppRoute.GameSession(mode.name).route)
                                    },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable("game_session/{modeId}") { backStackEntry ->
                                val modeName = backStackEntry.arguments?.getString("modeId") ?: GameModeId.BALLOON_POP.name
                                val mode = runCatching { GameModeId.valueOf(modeName) }.getOrDefault(GameModeId.BALLOON_POP)
                                GameSessionRouter(
                                    modeId = mode,
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.PhoneUnlock.route) {
                                PhoneUnlockScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.OnlineCompetition.route) {
                                OnlineCompetitionScreen(
                                    state = state,
                                    vm = viewModel,
                                    initialRoomCode = deepLinkRoomCode,
                                    onOpenSettings = { navController.navigate(AppRoute.ProfileSettings.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.FriendsChallenge.route) {
                                FriendsChallengeScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() },
                                    onOpenMatch = { roomId ->
                                        // The match already exists and is already counting down:
                                        // neither player presses Start again.
                                        viewModel.repo.supabase.connectRealtimeRoom(roomId)
                                        navController.navigate(AppRoute.OnlineCompetition.route)
                                    }
                                )
                            }
                            composable(AppRoute.Leaderboard.route) {
                                LeaderboardScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.MyProgress.route) {
                                MyProgressScreen(
                                    state = state,
                                    onOpenDailyMission = { navController.navigate(AppRoute.DailyMission.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AchievementsShop.route) {
                                AchievementsShopScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.ProfileSettings.route) {
                                LaunchedEffect(Unit) { viewModel.verifyAdminRole() }
                                ProfileSettingsScreen(
                                    state = state,
                                    vm = viewModel,
                                    onOpenSignUp = { navController.navigate(AppRoute.CloudSignUp.route) },
                                    onOpenAdminPortal = { navController.navigate(AppRoute.AdminMonitoring.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.CloudSignUp.route) {
                                CloudSignUpScreen(
                                    vm = viewModel,
                                    onBackToSignIn = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminMonitoring.route) {
                                // The screen itself re-verifies the admin role against the backend on
                                // every entry and renders nothing but an ACCESS DENIED panel otherwise.
                                AdminMonitoringScreen(
                                    state = state,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                        }

                        // GAME INVITATION on ANY screen: rendered above the NavHost, driven only by
                        // what Supabase says is still PENDING for this player.
                        GameInvitationBanner(
                            invitations = viewModel.repo.supabase.pendingInvitations.collectAsState().value,
                            onRespond = { invitationId, accept ->
                                scope.launch {
                                    viewModel.repo.supabase
                                        .respondToGameInvitation(invitationId, accept)
                                        .onSuccess { accepted ->
                                            viewModel.repo.supabase.refreshPendingInvitations()
                                            val roomId = accepted.roomId
                                            if (accepted.matchStarted && !roomId.isNullOrBlank()) {
                                                viewModel.repo.supabase.connectRealtimeRoom(roomId)
                                                navController.navigate(AppRoute.OnlineCompetition.route)
                                            }
                                        }
                                }
                            },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )

                        ConfettiBurstOverlay(triggerKey = state.confettiTrigger)
                    }
                }
            }
        }
    }

    /**
     * The activity is `singleTop`, so the browser redirect returns here while the app is alive.
     * Only genuine `tablemaster25://auth-callback` links are treated as sign-in callbacks.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureOAuthCallback(intent)
    }

    private fun captureOAuthCallback(intent: Intent?) {
        val uri = intent?.data?.toString().orEmpty()
        if (OAuthCallbackParser.isAuthCallback(uri)) {
            pendingOAuthCallback.value = uri
        }
    }
}
