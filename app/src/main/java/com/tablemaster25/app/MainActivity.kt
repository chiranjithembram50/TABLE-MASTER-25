package com.tablemaster25.app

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
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.tablemaster25.app.domain.model.GameModeId
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.AuthState
import com.tablemaster25.app.ui.AuthStatus
import com.tablemaster25.app.ui.NavigationPolicy
import com.tablemaster25.app.ui.components.ConfettiBurstOverlay
import com.tablemaster25.app.ui.screens.*
import com.tablemaster25.app.ui.theme.TableMasterTheme

class MainActivity : AppCompatActivity() {

    private val viewModel: AppViewModel by viewModels {
        AppViewModel.Factory(application as TableMasterApp)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val deepLinkRoomCode = intent?.data?.lastPathSegment.orEmpty()

        setContent {
            val state by viewModel.uiState.collectAsState()
            val auth: AuthState by viewModel.authState.collectAsState()
            val navController = rememberNavController()
            val snackbarHostState = remember { SnackbarHostState() }

            LaunchedEffect(state.bannerNotification) {
                val msg = state.bannerNotification ?: return@LaunchedEffect
                snackbarHostState.showSnackbar(msg)
                viewModel.clearBanner()
            }

            TableMasterTheme(
                themeMode = state.settings.themeMode,
                themeSkinId = state.profile.themeId
            ) {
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
                            startDestination = AppRoute.Loading.route
                        ) {
                            composable(AppRoute.Loading.route) {
                                LoadingScreen()
                            }
                            composable(AppRoute.Onboarding.route) {
                                OnboardingScreen(
                                    vm = viewModel,
                                    onDone = {
                                        // The policy effect also navigates once onboardingCompleted flips;
                                        // launchSingleTop keeps this idempotent.
                                        navController.navigate(AppRoute.Dashboard.route) {
                                            popUpTo(0) { inclusive = true }
                                            launchSingleTop = true
                                        }
                                    }
                                )
                            }
                            composable(AppRoute.Dashboard.route) {
                                DashboardScreen(
                                    state = state,
                                    auth = auth,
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
                                    onBack = { navController.popBackStack() }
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
                                ProfileSettingsScreen(
                                    state = state,
                                    vm = viewModel,
                                    onOpenAdminPortal = { navController.navigate(AppRoute.AdminPortal.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            // ---- Admin Portal: discreet entry (Profile & Settings) → admin sign-in → role check ----
                            composable(AppRoute.AdminPortal.route) {
                                AdminPortalScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onOpenAdminDashboard = { navController.navigate(AppRoute.AdminDashboard.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            // ---- Admin routes: each screen re-checks the backend-verified role (AdminGate) ----
                            composable(AppRoute.AdminDashboard.route) {
                                AdminDashboardScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onNavigate = { route -> navController.navigate(route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminMonitoring.route) {
                                AdminMonitoringScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminUsers.route) {
                                AdminUsersScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.AdminPlayers.route) {
                                AdminPlayersScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminGames.route) {
                                AdminGamesScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminReports.route) {
                                AdminReportsScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                            composable(AppRoute.AdminSettings.route) {
                                AdminSettingsScreen(
                                    state = state,
                                    auth = auth,
                                    vm = viewModel,
                                    onOpenMonitoring = { navController.navigate(AppRoute.AdminMonitoring.route) },
                                    onBack = { navController.popBackStack() }
                                )
                            }
                        }

                        ConfettiBurstOverlay(triggerKey = state.confettiTrigger)
                    }
                }

                // ORIGINAL player entry flow (restored; NavigationPolicy is unit tested):
                //   start → load local player profile (+ restore cloud session in the background)
                //        → first run → WELCOME / PLAYER NAME (Onboarding) → Dashboard
                //        → returning → PLAYER DASHBOARD
                // Cloud authentication is NEVER required to open the game. Admin routes are not
                // chosen here: they are reached only through the Admin Portal (Profile & Settings)
                // and every admin screen renders AccessDenied unless the backend verified the role.
                val backStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = backStackEntry?.destination?.route
                val ready = state.initialized && auth.status != AuthStatus.CHECKING
                LaunchedEffect(ready, state.profile.onboardingCompleted) {
                    val targetRoute = when (NavigationPolicy.destinationFor(ready, state.profile.onboardingCompleted)) {
                        NavigationPolicy.Destination.LOADING -> AppRoute.Loading.route
                        NavigationPolicy.Destination.ONBOARDING -> AppRoute.Onboarding.route
                        NavigationPolicy.Destination.DASHBOARD -> AppRoute.Dashboard.route
                    }
                    // null = NavHost has not composited its start destination yet (Loading).
                    if (currentRoute == null || currentRoute == targetRoute) return@LaunchedEffect
                    navController.navigate(targetRoute) {
                        popUpTo(0) { inclusive = true }
                        launchSingleTop = true
                    }
                }
            }
        }
    }
}
