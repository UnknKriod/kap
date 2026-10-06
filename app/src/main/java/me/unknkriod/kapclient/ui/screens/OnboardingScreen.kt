package me.unknkriod.kapclient.ui.screens

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import me.unknkriod.kapclient.R

private const val PAGE_COUNT = 4

private const val PAGE_INFO = 0
private const val PAGE_VPN = 1
private const val PAGE_NOTIFICATIONS = 2
private const val PAGE_AUTOSTART = 3

/**
 * First-run onboarding.
 *
 * Page 1 explains the app; each following page asks for exactly one permission and
 * updates its state as soon as the permission is granted (the grant state is also
 * re-checked whenever the screen is resumed, e.g. after coming back from a system
 * settings screen). Navigation works both by swiping the pager and via the bottom
 * arrow. The bottom-left button opts out of the Quick Settings tile setup and skips
 * straight to the app.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun OnboardingScreen(onFinish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(pageCount = { PAGE_COUNT })

    var vpnGranted by remember { mutableStateOf(isVpnGranted(context)) }
    var notificationsGranted by remember { mutableStateOf(isNotificationsGranted(context)) }
    var autostartVisited by remember { mutableStateOf(false) }
    var pendingAutostartCheck by remember { mutableStateOf(false) }
    var showAutostartConfirmDialog by remember { mutableStateOf(false) }
    var showSkipDialog by remember { mutableStateOf(false) }

    // Re-check on every resume: the user may grant a permission in a system screen
    // (auto-start) and come back without going through an ActivityResult.
    LifecycleResumeEffect(Unit) {
        vpnGranted = isVpnGranted(context)
        notificationsGranted = isNotificationsGranted(context)
        if (pendingAutostartCheck) {
            pendingAutostartCheck = false
            showAutostartConfirmDialog = true
        }
        onPauseOrDispose { }
    }

    if (showAutostartConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showAutostartConfirmDialog = false },
            title = { Text(stringResource(R.string.autostart_dialog_title)) },
            text = { Text(stringResource(R.string.autostart_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAutostartConfirmDialog = false
                        autostartVisited = true
                    }
                ) {
                    Text(stringResource(R.string.autostart_dialog_yes))
                }
            },
            dismissButton = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            showAutostartConfirmDialog = false
                            onFinish()
                        }
                    ) {
                        Text(stringResource(R.string.autostart_dialog_skip))
                    }
                    TextButton(
                        onClick = {
                            showAutostartConfirmDialog = false
                            pendingAutostartCheck = true
                            openAutostartSettings(context)
                        }
                    ) {
                        Text(stringResource(R.string.autostart_dialog_reopen))
                    }
                }
            }
        )
    }

    if (showSkipDialog) {
        AlertDialog(
            onDismissRequest = { showSkipDialog = false },
            title = { Text(stringResource(R.string.onboarding_skip_dialog_title)) },
            text = { Text(stringResource(R.string.onboarding_skip_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSkipDialog = false
                        onFinish()
                    }
                ) {
                    Text(stringResource(R.string.onboarding_skip))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSkipDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    Column(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .statusBarsPadding(),
        ) { page ->
            when (page) {
                PAGE_INFO -> InfoPage()
                PAGE_VPN -> VpnPermissionPage(granted = vpnGranted, onGranted = { vpnGranted = true })
                PAGE_NOTIFICATIONS -> NotificationsPage(granted = notificationsGranted, onGranted = { notificationsGranted = true })
                PAGE_AUTOSTART -> AutostartPage(onOpenSettings = { pendingAutostartCheck = true })
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            PagerIndicator(pagerState.currentPage)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { showSkipDialog = true },
                ) {
                    Text(
                        text = stringResource(R.string.onboarding_skip),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                val allPermissionsGranted = vpnGranted && notificationsGranted && autostartVisited
                val isLastPage = pagerState.currentPage == PAGE_COUNT - 1
                FilledIconButton(
                    onClick = {
                        if (isLastPage) {
                            if (allPermissionsGranted) {
                                onFinish()
                            }
                        } else {
                            scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                        }
                    },
                    enabled = !isLastPage || allPermissionsGranted,
                ) {
                    if (isLastPage) {
                        Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.onboarding_finish))
                    } else {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = stringResource(R.string.onboarding_next),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PagerIndicator(currentPage: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        repeat(PAGE_COUNT) { index ->
            val selected = index == currentPage
            Box(
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .size(if (selected) 10.dp else 8.dp)
                    .background(
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
                        },
                        shape = CircleShape,
                    ),
            )
        }
    }
}

@Composable
private fun InfoPage() {
    val context = LocalContext.current
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "—"
        } catch (_: Exception) {
            "—"
        }
    }
    val author = stringResource(R.string.author_name)

    CenteredPage {
        Icon(
            imageVector = Icons.Filled.VpnKey,
            contentDescription = null,
            modifier = Modifier.size(96.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(32.dp))
        Text(
            text = stringResource(R.string.onboarding_info_title),
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.onboarding_info_desc),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        Text(
            text = stringResource(R.string.onboarding_version, versionName),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_author, author),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun VpnPermissionPage(granted: Boolean, onGranted: () -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (isVpnGranted(context)) onGranted()
    }

    PermissionPage(
        icon = Icons.Filled.VpnKey,
        title = stringResource(R.string.onboarding_vpn_title),
        description = stringResource(R.string.onboarding_vpn_desc),
        granted = granted,
        buttonText = stringResource(R.string.onboarding_vpn_button),
        onRequest = {
            val intent = try {
                VpnService.prepare(context)
            } catch (_: Exception) {
                null
            }
            if (intent == null) onGranted() else launcher.launch(intent)
        },
    )
}

@Composable
private fun NotificationsPage(granted: Boolean, onGranted: () -> Unit) {
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { result ->
        if (result) onGranted()
    }

    PermissionPage(
        icon = Icons.Filled.Notifications,
        title = stringResource(R.string.onboarding_notifications_title),
        description = stringResource(R.string.onboarding_notifications_desc),
        granted = granted,
        buttonText = stringResource(R.string.onboarding_notifications_button),
        onRequest = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                // Notifications are granted by default before Android 13.
                onGranted()
            }
        },
    )
}

@Composable
private fun AutostartPage(onOpenSettings: () -> Unit) {
    val context = LocalContext.current

    // Auto-start is an OEM setting with no public API to read its state, so this page
    // cannot reactively flip to "granted"; it guides the user to the system settings.
    PermissionPage(
        icon = Icons.Filled.PowerSettingsNew,
        title = stringResource(R.string.onboarding_autostart_title),
        description = stringResource(R.string.onboarding_autostart_desc),
        granted = null,
        buttonText = stringResource(R.string.onboarding_autostart_button),
        onRequest = {
            onOpenSettings()
            openAutostartSettings(context)
        },
    )
}

@Composable
private fun PermissionPage(
    icon: ImageVector,
    title: String,
    description: String,
    granted: Boolean?,
    buttonText: String,
    onRequest: () -> Unit,
) {
    CenteredPage {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(96.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(32.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(32.dp))
        when (granted) {
            true -> GrantedBadge()
            null -> {
                Button(
                    onClick = onRequest,
                    shape = RoundedCornerShape(12.dp),
                ) { Text(buttonText) }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.onboarding_manual_hint),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> Button(
                onClick = onRequest,
                shape = RoundedCornerShape(12.dp),
            ) { Text(buttonText) }
        }
    }
}

@Composable
private fun GrantedBadge() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.onboarding_granted),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}

/** Shared layout: vertically centered, horizontally padded page content. */
@Composable
private fun CenteredPage(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        content()
    }
}

private fun isVpnGranted(context: Context): Boolean = try {
    VpnService.prepare(context) == null
} catch (_: Exception) {
    false
}

private fun isNotificationsGranted(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
    return nm.areNotificationsEnabled()
}

/**
 * Opens system settings / OEM autostart management where the user can allow auto-start.
 */
private fun openAutostartSettings(context: Context) {
    val autostartIntents = mutableListOf<Intent>()

    // 1. Highest priority Transsion / Infinix / Tecno / itel autostart components
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemanager", "com.cyin.himgr.autostart.AutoStartActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemaster", "com.transsion.phonemaster.startupmanager.StartupManagerActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemanager", "com.transsion.phonemanager.startupmanager.StartupManagerActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemanager", "com.itel.autobootmanager.activity.AutoBootMgrActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.itel.autobootmanager", "com.itel.autobootmanager.activity.AutoBootMgrActivity")))
    autostartIntents.add(Intent("com.mediatek.autobootcontroller.AUTO_BOOT").setComponent(ComponentName("com.mediatek.autobootcontroller", "com.mediatek.autobootcontroller.AutoBootAppManageActivity")))

    val transsionPkgs = listOf("com.transsion.phonemanager", "com.transsion.phonemaster")
    val transsionActions = listOf(
        "action.AUTOSTART",
        "action.AUTO_START",
        "AUTOSTART",
        "AUTO_START",
        "action.STARTUP",
        "action.STARTUP_MANAGER",
    )
    val transsionClasses = listOf(
        "autostart.AutostartManagementActivity",
        "autostart.AutostartActivity",
        "autostart.AutoStartManagementActivity",
        "autostart.AutoStartActivity",
        "startup.StartupManagementActivity",
        "startup.StartupActivity",
        "startup.AutoStartActivity",
        "startup.AutoStartManagementActivity",
        "module.autostart.AutostartActivity",
        "module.autostart.AutostartManagementActivity",
        "activity.AutostartManagementActivity",
        "activity.AutostartActivity",
        "appmanagement.AutostartManagementActivity",
        "appmanagement.AutostartActivity",
        "permission.AutostartManagementActivity",
        "permission.AutostartActivity",
        "ui.AutostartManagementActivity",
        "ui.AutostartActivity",
    )

    // 2. Programmatic Transsion actions with CATEGORY_DEFAULT
    for (pkg in transsionPkgs) {
        for (act in transsionActions) {
            autostartIntents.add(
                Intent("$pkg.$act")
                    .setPackage(pkg)
                    .addCategory(Intent.CATEGORY_DEFAULT)
            )
            autostartIntents.add(
                Intent("$pkg.$act")
                    .addCategory(Intent.CATEGORY_DEFAULT)
            )
        }
    }

    // 3. Programmatic Transsion explicit components
    for (pkg in transsionPkgs) {
        for (cls in transsionClasses) {
            autostartIntents.add(
                Intent().setComponent(ComponentName(pkg, "$pkg.$cls"))
            )
        }
    }

    // Settings Autostart management
    autostartIntents.add(
        Intent().setComponent(
            ComponentName(
                "com.android.settings",
                "com.android.settings.Settings" + "$" + "AutostartManagementActivity",
            )
        )
    )

    // Xiaomi / MIUI / HyperOS
    autostartIntents.add(Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT))
    autostartIntents.add(Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").addCategory(Intent.CATEGORY_DEFAULT))
    autostartIntents.add(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartDetailManagementActivity")))

    // Oppo / Realme / OnePlus
    autostartIntents.add(Intent("coloros.intent.action.AUTO_BOOT").addCategory(Intent.CATEGORY_DEFAULT))
    autostartIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startupapp.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup1.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup2.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startupapp.StartupAppListActivity")))

    // Vivo / IQOO
    autostartIntents.add(Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")))

    // Huawei / Honor
    autostartIntents.add(Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")))

    // Samsung
    autostartIntents.add(Intent().setComponent(ComponentName("com.samsung.android.looper", "com.samsung.android.sm.ui.battery.BatteryActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")))

    // Asus
    autostartIntents.add(Intent().setComponent(ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity")))

    // Transsion App Management screen ("Управление приложениями" - Screenshot 1)
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemanager", "com.transsion.phonemanager.appmanagement.AppManagementActivity")))
    autostartIntents.add(Intent().setComponent(ComponentName("com.transsion.phonemaster", "com.transsion.phonemaster.appmanagement.AppManagementActivity")))

    // App Details fallback ("Свойства приложения")
    autostartIntents.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))

    for (intent in autostartIntents) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                return
            }
        } catch (_: Exception) {
            // try next intent if this one fails
        }
    }
}
