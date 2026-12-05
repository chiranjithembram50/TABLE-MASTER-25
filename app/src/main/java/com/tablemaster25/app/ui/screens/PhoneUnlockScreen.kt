package com.tablemaster25.app.ui.screens

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.core.content.ContextCompat
import com.tablemaster25.app.unlock.AppMonitorService
import com.tablemaster25.app.unlock.MathUnlockChallengeActivity
import com.tablemaster25.app.ui.AppViewModel
import com.tablemaster25.app.ui.MainUiState
import com.tablemaster25.app.ui.components.GameTopBar
import com.tablemaster25.app.ui.components.MathyBanner
import com.tablemaster25.app.ui.components.MathyMood
import kotlinx.coroutines.launch

private data class LaunchableAppInfo(
    val packageName: String,
    val appName: String
)

@Composable
fun PhoneUnlockScreen(
    state: MainUiState,
    vm: AppViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var hasUsage by remember { mutableStateOf(AppMonitorService.hasUsageAccessPermission(context)) }
    var hasOverlay by remember { mutableStateOf(AppMonitorService.hasOverlayPermission(context)) }

    val installedApps = remember {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (AppMonitorService.isSystemOrEmergencyPackage(pkg, context.packageName)) return@mapNotNull null
                LaunchableAppInfo(pkg, ri.loadLabel(pm).toString())
            }
            .distinctBy { it.packageName }
            .sortedBy { it.appName }
    }

    val protectedMap = state.protectedApps.associateBy { it.packageName }
    val settings = state.settings

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        GameTopBar(title = "MATH TO UNLOCK", onBack = onBack)

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MathyBanner(
                    message = "Pick distracting apps (YouTube, social apps, games) to require a quick multiplication challenge before opening. Emergency calls & system apps are NEVER blocked!",
                    mood = MathyMood.HAPPY,
                    skinId = state.profile.robotSkinId
                )
            }

            // Permissions & Honest Android Disclosure Card
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Permissions & Compatibility", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text(
                            "• Usage Access (PACKAGE_USAGE_STATS): Detects when a selected app opens.\n" +
                                "• Display Over Other Apps (SYSTEM_ALERT_WINDOW): Allows launching the challenge screen from background on Android 10+.\n" +
                                "• Note: Some OEM skins (MIUI/OneUI/ColorOS) may pause background services under aggressive battery saver; disable battery optimization for TABLE MASTER 25 if needed. You can disable this anytime, and Emergency Override is always one tap away.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = {
                                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                    hasUsage = AppMonitorService.hasUsageAccessPermission(context)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (hasUsage) "Usage: OK ✅" else "Grant Usage", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    context.startActivity(i)
                                    hasOverlay = AppMonitorService.hasOverlayPermission(context)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (hasOverlay) "Overlay: OK ✅" else "Grant Overlay", fontSize = 12.sp)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Enable Math To Unlock Guard", fontWeight = FontWeight.Bold)
                            Switch(
                                checked = settings.appLockEnabled,
                                onCheckedChange = { enable ->
                                    scope.launch {
                                        vm.repo.updateSettings { it.copy(appLockEnabled = enable) }
                                        val svc = Intent(context, AppMonitorService::class.java)
                                        if (enable) {
                                            ContextCompat.startForegroundService(context, svc)
                                        } else {
                                            context.stopService(svc)
                                        }
                                    }
                                }
                            )
                        }

                        Button(
                            onClick = {
                                val testIntent = Intent(context, MathUnlockChallengeActivity::class.java).apply {
                                    putExtra(MathUnlockChallengeActivity.EXTRA_PKG, "demo.preview")
                                    putExtra(MathUnlockChallengeActivity.EXTRA_APP_NAME, "Preview App")
                                }
                                context.startActivity(testIntent)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Preview Unlock Challenge Screen")
                        }
                    }
                }
            }

            // Challenge Rules Configuration
            item {
                Card(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Challenge Settings", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                        Text("Questions required: ${settings.appLockQuestionsCount}", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1, 2, 3, 5).forEach { cnt ->
                                FilterChip(
                                    selected = settings.appLockQuestionsCount == cnt,
                                    onClick = { scope.launch { vm.repo.updateSettings { it.copy(appLockQuestionsCount = cnt) } } },
                                    label = { Text("$cnt Q") }
                                )
                            }
                        }
                        Text("Access duration after unlock: ${settings.appLockAccessMinutes} min", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(5, 15, 30, 60).forEach { mins ->
                                FilterChip(
                                    selected = settings.appLockAccessMinutes == mins,
                                    onClick = { scope.launch { vm.repo.updateSettings { it.copy(appLockAccessMinutes = mins) } } },
                                    label = { Text("${mins}m") }
                                )
                            }
                        }
                        Text("Difficulty: ${settings.appLockDifficulty}", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("EASY", "MEDIUM", "HARD").forEach { diff ->
                                FilterChip(
                                    selected = settings.appLockDifficulty == diff,
                                    onClick = { scope.launch { vm.repo.updateSettings { it.copy(appLockDifficulty = diff) } } },
                                    label = { Text(diff) }
                                )
                            }
                        }
                    }
                }
            }

            // Selectable Installed Apps
            item {
                Text("Select Apps to Protect (${installedApps.size} found)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            }

            items(installedApps.take(40)) { appInfo ->
                val isChecked = protectedMap[appInfo.packageName]?.isProtected == true
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(appInfo.appName, fontWeight = FontWeight.SemiBold)
                        Text(appInfo.packageName, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = isChecked,
                        onCheckedChange = { checked ->
                            scope.launch {
                                vm.repo.toggleProtectedApp(appInfo.packageName, appInfo.appName, checked)
                            }
                        }
                    )
                }
            }

            // Unlock History
            item {
                Text("Daily Unlock History", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
            }
            if (state.unlockHistory.isEmpty()) {
                item {
                    Text("No unlock challenges recorded yet.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                items(state.unlockHistory.take(15)) { entry ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(entry.appName, fontWeight = FontWeight.Bold)
                        Text(
                            if (entry.wasEmergencyOverride) "Emergency (5m)"
                            else "${entry.questionsSolved} Qs → ${entry.grantedMinutes}m",
                            fontSize = 12.sp,
                            color = if (entry.wasEmergencyOverride) Color(0xFFFF9F1C) else Color(0xFF06D6A0)
                        )
                    }
                }
            }
        }
    }
}
