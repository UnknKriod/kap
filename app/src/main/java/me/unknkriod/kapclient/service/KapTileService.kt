package me.unknkriod.kapclient.service

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import me.unknkriod.kapclient.MainActivity
import me.unknkriod.kapclient.R
import me.unknkriod.kapclient.data.KapDatabase
import me.unknkriod.kapclient.util.VpnState
import me.unknkriod.kapclient.util.VpnStatus
import kotlinx.coroutines.runBlocking

/**
 * Quick Settings tile for the VPN.
 *
 * The tile is deliberately "dumb" and only does two things: it renders the state
 * owned by [KapVpnService] and it forwards a single intent to it.
 *
 * Why the actual work must not happen here:
 *  - A TileService is created when the shade is opened and destroyed as soon as the
 *    shade collapses, so anything launched in its own coroutine scope is cancelled
 *    almost immediately after a tap. Previously the tile itself read the database
 *    to pick a server, and that read was cancelled by the collapsing shade - the
 *    command was never sent, while the tile had already been painted as "connecting"
 *    and stayed that way until the next rebind.
 *  - [VpnState] lives in the same process as [KapVpnService] (no android:process is
 *    used), so its in-memory value is an exact representation of this process' tunnel.
 *    A freshly created process starts as DISCONNECTED, which is correct: the tunnel
 *    died together with the old process.
 *
 * The tile is intentionally *not* directBootAware (see AndroidManifest.xml): it needs
 * the credential-encrypted database/app storage, so before the first unlock it could
 * only fail - and a failing TileService is reported by SystemUI as "unavailable".
 */
class KapTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var statusJob: Job? = null
    private var lastClickTime = 0L

    // What was last pushed to SystemUI. Used to skip redundant updateTile() calls
    // (on some HiOS/XOS builds redundant updates during shade expansion produce
    // phantom onClick() events). Reset on every bind so the first update always
    // goes through - SystemUI caches the state and that cache can be stale.
    private var pushedState: Int? = null
    private var pushedSubtitle: String? = null

    override fun onDestroy() {
        statusJob?.cancel()
        statusJob = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        render(VpnState.status.value)
    }

    override fun onStartListening() {
        super.onStartListening()

        VpnState.initHasPoolConfigs(this)

        // Always re-push once per bind: after the app process was killed SystemUI
        // still shows the last state it was given (e.g. "active" for a tunnel that
        // no longer exists), and the user would tap a tile that lies.
        pushedState = null
        pushedSubtitle = null
        render(VpnState.status.value)

        statusJob?.cancel()
        statusJob = scope.launch {
            launch(Dispatchers.IO) {
                try {
                    val db = KapDatabase.getDatabase(applicationContext)
                    val hasConfigs = db.vpnConfigDao().getAllInPool().isNotEmpty()
                    VpnState.updateHasPoolConfigs(hasConfigs, applicationContext)
                } catch (e: Exception) {
                    Log.e(TAG, "Error checking pool configs in tile", e)
                }
            }
            VpnState.status.drop(1).collect { render(it) }
        }
    }

    override fun onStopListening() {
        statusJob?.cancel()
        statusJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastClickTime < 1000L) {
            return
        }
        lastClickTime = now

        val action = Runnable { handleClick() }
        if (isLocked) {
            unlockAndRun(action)
        } else {
            action.run()
        }
    }

    private fun handleClick() {
        when (VpnState.status.value) {
            VpnStatus.CONNECTED, VpnStatus.CONNECTING, VpnStatus.OPTIMIZING ->
                sendToVpnService(KapVpnService.ACTION_STOP)

            VpnStatus.PAUSED ->
                sendToVpnService(KapVpnService.ACTION_RESUME)

            VpnStatus.DISCONNECTED, VpnStatus.STOPPING -> {
                val hasConfigs = try {
                    runBlocking(Dispatchers.IO) {
                        val db = KapDatabase.getDatabase(applicationContext)
                        db.vpnConfigDao().getAllInPool().isNotEmpty()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error checking DB for pool configs", e)
                    VpnState.initHasPoolConfigs(this)
                    VpnState.hasPoolConfigs.value
                }

                VpnState.updateHasPoolConfigs(hasConfigs, applicationContext)

                if (!hasConfigs) {
                    Toast.makeText(this, R.string.no_configs_available, Toast.LENGTH_SHORT).show()
                    notifyNoConfigAvailable()
                    openMainActivity()
                } else if (hasVpnPermission()) {
                    sendToVpnService(KapVpnService.ACTION_START)
                }
            }
        }
    }

    /**
     * Hands the command over to [KapVpnService]; the service - not the tile - decides
     * which server to use and owns the connection state. Nothing suspending happens
     * here, so the request cannot be cancelled when the shade collapses.
     */
    private fun sendToVpnService(action: String) {
        val intent = Intent(this, KapVpnService::class.java).setAction(action)
        try {
            // Works both when the service is already running and when it must be created.
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            // Android 12+: starting a foreground service from the background may be
            // refused; Android 14+: the foreground service type may be blocked.
            Log.w(TAG, "startForegroundService($action) refused", e)
            try {
                startService(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "Unable to reach KapVpnService for $action", e2)
                Toast.makeText(this, R.string.vpn_service_unavailable, Toast.LENGTH_SHORT).show()
                openMainActivity()
            }
        }
    }

    /** The VPN consent dialog can only be shown by an activity. */
    private fun hasVpnPermission(): Boolean {
        val prepareIntent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            Log.e(TAG, "VpnService.prepare() failed", e)
            return false
        }
        if (prepareIntent == null) return true

        Toast.makeText(this, R.string.vpn_permission_required, Toast.LENGTH_SHORT).show()
        openMainActivity()
        return false
    }

    private fun render(status: VpnStatus) {
        val tile = qsTile ?: return

        val (targetState, subtitleRes) = when (status) {
            VpnStatus.CONNECTED -> Tile.STATE_ACTIVE to R.string.status_connected
            VpnStatus.CONNECTING -> Tile.STATE_ACTIVE to R.string.status_connecting
            VpnStatus.OPTIMIZING -> Tile.STATE_ACTIVE to R.string.status_optimizing
            VpnStatus.STOPPING -> Tile.STATE_INACTIVE to R.string.status_stopping
            VpnStatus.PAUSED -> Tile.STATE_INACTIVE to R.string.status_paused
            VpnStatus.DISCONNECTED -> Tile.STATE_INACTIVE to R.string.status_disconnected
        }
        val targetSubtitle = getString(subtitleRes)

        if (pushedState == targetState && pushedSubtitle == targetSubtitle && tile.state == targetState) {
            return
        }

        tile.label = getString(R.string.tile_label)
        tile.icon = Icon.createWithResource(this, R.mipmap.ic_launcher_monochrome)
        tile.state = targetState
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = targetSubtitle
        }
        tile.updateTile()

        pushedState = targetState
        pushedSubtitle = targetSubtitle
    }

    private fun notifyNoConfigAvailable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                "vpn_alert_channel",
                getString(R.string.alert_channel_name),
                android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.alert_channel_desc)
                enableVibration(true)
            }
            try {
                getSystemService(android.app.NotificationManager::class.java)?.createNotificationChannel(channel)
            } catch (_: Exception) {}
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            4,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = androidx.core.app.NotificationCompat.Builder(this, "vpn_alert_channel")
            .setSmallIcon(R.mipmap.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.tile_label))
            .setContentText(getString(R.string.no_configs_available))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setDefaults(androidx.core.app.NotificationCompat.DEFAULT_ALL)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            getSystemService(android.app.NotificationManager::class.java).notify(2, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post the no-configs notification", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun openMainActivity() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching {
            @Suppress("DEPRECATION")
            sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                mainIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            try {
                startActivityAndCollapse(pendingIntent)
            } catch (_: Exception) {
                try {
                    startActivity(mainIntent)
                } catch (_: Exception) {}
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(mainIntent)
            } catch (_: Exception) {
                try {
                    startActivity(mainIntent)
                } catch (_: Exception) {}
            }
        }
    }

    private companion object {
        private const val TAG = "KapTileService"
    }
}
