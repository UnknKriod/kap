package me.unknkriod.kapclient.util

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.unknkriod.kapclient.service.KapTileService

enum class VpnStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    STOPPING,
    PAUSED,
    OPTIMIZING;

    /** True while traffic is (or is about to be) routed through the tunnel. */
    val isUp: Boolean
        get() = this == CONNECTED || this == CONNECTING || this == OPTIMIZING
}

object VpnState {
    private const val PREFS_NAME = "vpn_prefs"
    private const val KEY_DESIRED_STATUS = "vpn_desired_status"
    private const val KEY_LAST_CONFIG_ID = "vpn_last_config_id"

    private const val KEY_HAS_POOL_CONFIGS = "vpn_has_pool_configs"

    private val _status = MutableStateFlow(VpnStatus.DISCONNECTED)
    val status = _status.asStateFlow()

    private val _upSpeed = MutableStateFlow(0L)
    val upSpeed = _upSpeed.asStateFlow()

    private val _downSpeed = MutableStateFlow(0L)
    val downSpeed = _downSpeed.asStateFlow()

    private val _connectionStartTime = MutableStateFlow(0L)
    val connectionStartTime = _connectionStartTime.asStateFlow()

    private val _activeConfigId = MutableStateFlow(-1L)
    val activeConfigId = _activeConfigId.asStateFlow()

    private val _hasPoolConfigs = MutableStateFlow(false)
    val hasPoolConfigs = _hasPoolConfigs.asStateFlow()

    fun initHasPoolConfigs(context: Context) {
        val appContext = context.applicationContext
        knownContext = appContext
        _hasPoolConfigs.value = prefs(appContext).getBoolean(KEY_HAS_POOL_CONFIGS, false)
    }

    fun updateHasPoolConfigs(hasConfigs: Boolean, context: Context? = null) {
        _hasPoolConfigs.value = hasConfigs
        val ctx = context?.applicationContext ?: knownContext
        if (ctx != null) {
            runCatching {
                prefs(ctx).edit().putBoolean(KEY_HAS_POOL_CONFIGS, hasConfigs).apply()
            }
        }
    }

    /** Application context, captured the first time a state change is reported. */
    private var knownContext: Context? = null

    fun updateActiveConfigId(id: Long) {
        _activeConfigId.value = id
        knownContext?.let { persist(it, _status.value, id) }
    }

    fun updateStatus(newStatus: VpnStatus, context: Context? = null) {
        _status.value = newStatus
        when (newStatus) {
            VpnStatus.CONNECTED -> {
                if (_connectionStartTime.value <= 0L) {
                    _connectionStartTime.value = System.currentTimeMillis()
                }
            }
            VpnStatus.CONNECTING -> {
                _connectionStartTime.value = 0L
            }
            VpnStatus.DISCONNECTED, VpnStatus.STOPPING -> {
                _connectionStartTime.value = 0L
            }
            VpnStatus.PAUSED -> {
                // Keep the start time or reset? Usually pause stops the timer.
                _connectionStartTime.value = 0L
            }
            VpnStatus.OPTIMIZING -> {
                // Keep current start time
            }
        }
        if (context != null) {
            val appContext = context.applicationContext
            knownContext = appContext
            persist(appContext, newStatus, _activeConfigId.value)
            requestTileListening(appContext)
        }
    }

    fun updateStats(up: Long, down: Long) {
        _upSpeed.value = up
        _downSpeed.value = down
    }

    /**
     * The state the user last asked for, persisted so that it survives process death.
     *
     * [me.unknkriod.kapclient.service.KapVpnService] reads it when the system restarts
     * the service with a null intent (START_STICKY) to decide whether the tunnel
     * should be re-established or the service should simply stop itself.
     *
     * Note that this is *user intent*, not live state: it must never be used to render
     * the tile or the UI, because a process that was killed while connected cannot
     * write "disconnected" on its way out.
     */
    fun desiredStatus(context: Context): VpnStatus = runCatching {
        prefs(context).getString(KEY_DESIRED_STATUS, null)?.let { VpnStatus.valueOf(it) }
    }.getOrNull() ?: VpnStatus.DISCONNECTED

    /** Config used for the last connection attempt, if any. */
    fun lastConfigId(context: Context): Long = runCatching {
        prefs(context).getLong(KEY_LAST_CONFIG_ID, -1L)
    }.getOrDefault(-1L)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun persist(context: Context, status: VpnStatus, configId: Long) {
        runCatching {
            prefs(context).edit()
                .putString(KEY_DESIRED_STATUS, status.name)
                .putLong(KEY_LAST_CONFIG_ID, configId)
                .apply()
        }
    }

    private fun requestTileListening(context: Context) {
        try {
            TileService.requestListeningState(
                context,
                ComponentName(context, KapTileService::class.java),
            )
        } catch (_: Exception) {
        }
    }
}
