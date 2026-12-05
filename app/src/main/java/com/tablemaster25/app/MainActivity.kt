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
                            composable(AppRoute.Auth.route) {
                                AuthScreen(vm = viewModel)
                            }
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
                                    onOpenAuth = { navController.navigate(AppRoute.Auth.route) },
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
                                    onOpenAdminDashboard = { navController.navigate(AppRoute.AdminDashboard.route) },
                                    onOpenAuth = { navController.navigate(AppRoute.Auth.route) },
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

                // Role-based routing (NavigationPolicy is unit tested):
                //   session? ─ no → Auth (Log In / Register)
                //           └ yes → onboarding (first run) → Dashboard
                // Admin routes are never chosen here; they are reachable only through
                // UI that is rendered exclusively for backend-verified admins, and every
                // admin screen additionally renders AccessDenied unless the role is verified.
                val backStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = backStackEntry?.destination?.route
                LaunchedEffect(auth.status, state.profile.onboardingCompleted) {
                    val targetRoute = when (NavigationPolicy.destinationFor(auth.status, state.profile.onboardingCompleted)) {
                        NavigationPolicy.Destination.LOADING -> AppRoute.Loading.route
                        NavigationPolicy.Destination.AUTH -> AppRoute.Auth.route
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
