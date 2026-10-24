package me.unknkriod.kapclient.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.unknkriod.kapclient.MainActivity
import me.unknkriod.kapclient.R
import me.unknkriod.kapclient.data.KapDatabase
import me.unknkriod.kapclient.data.SecurityManager
import me.unknkriod.kapclient.data.VpnConfig
import me.unknkriod.kapclient.native.KapCore
import me.unknkriod.kapclient.util.VpnState
import me.unknkriod.kapclient.util.VpnStatus
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.isActive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

class KapVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var tunInterface: ParcelFileDescriptor? = null
    private var statsJob: Job? = null
    private var connectivityJob: Job? = null
    private var activeEndpoints: List<VpnConfig> = emptyList()
    private var currentConfigId: Long = -1
    private var lastNetwork: Network? = null
    private val vpnLock = Mutex()

    /**
     * Incremented for every command received by [onStartCommand]. A stop/pause that
     * is waiting for [vpnLock] uses it to detect that a newer command arrived in the
     * meantime and that it must not undo the work of that newer command.
     */
    private val commandGeneration = AtomicLong(0L)

    private val database by lazy { KapDatabase.getDatabase(this) }
    private val securityManager by lazy { SecurityManager(this) }

    private val baseClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectionPool(okhttpPool)
            .dispatcher(okhttpDispatcher)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    private val proxyClient by lazy {
        baseClient.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1080)))
            .build()
    }

    companion object {
        private const val TAG = "KapVpnService"
        private const val CHANNEL_ID = "vpn_service_channel"
        private const val ALERT_CHANNEL_ID = "vpn_alert_channel"
        private const val NOTIFICATION_ID = 1
        private const val NO_CONFIGS_NOTIFICATION_ID = 2
        private const val ERROR_NOTIFICATION_ID = 3
        
        const val ACTION_START = "START"
        const val ACTION_STOP = "STOP"
        const val ACTION_PAUSE = "PAUSE"
        const val ACTION_RESUME = "RESUME"
        const val EXTRA_CONFIG_ID = "CONFIG_ID"

        private val okhttpPool = okhttp3.ConnectionPool()
        private val okhttpDispatcher = okhttp3.Dispatcher()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val cm = getSystemService(ConnectivityManager::class.java)
            val capabilities = cm.getNetworkCapabilities(network) ?: return
            
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return

            Log.i(TAG, "Network available: $network, transport: ${getTransportName(capabilities)}")
            
            val isSwitch = lastNetwork != null && lastNetwork != network
            lastNetwork = network

            try {
                setUnderlyingNetworks(arrayOf(network))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to set underlying network", e)
            }

            if (VpnState.status.value == VpnStatus.CONNECTED) {
                Log.i(TAG, "Network switched, checking connectivity...")
                serviceScope.launch {
                    val optimized = checkAndOptimizeConnection()
                    if (isSwitch && !optimized && VpnState.status.value == VpnStatus.CONNECTED) {
                        restartVpn()
                    }
                }
            }
        }
        
        override fun onLost(network: Network) {
            Log.i(TAG, "Network lost: $network")
        }
    }

    private fun getTransportName(capabilities: NetworkCapabilities): String {
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }
    }

    private fun restartVpn(newConfigId: Long? = null) {
        val configId = newConfigId ?: currentConfigId
        if (configId == -1L) return
        
        serviceScope.launch {
            vpnLock.withLock {
                Log.i(TAG, "Restarting VPN (configId=$configId)...")
                VpnState.updateStatus(VpnStatus.CONNECTING, this@KapVpnService)
                try {
                    stopVpnInternal(isRestarting = true)
                    delay(200)
                    if (VpnState.status.value != VpnStatus.CONNECTING) return@withLock
                    runVpnTaskLocked(configId)
                } catch (e: Exception) {
                    Log.e(TAG, "Error in restartVpn", e)
                    stopVpnInternal()
                    VpnState.updateStatus(VpnStatus.DISCONNECTED, this@KapVpnService)
                    notifyConnectionError("Connection failed: ${e.message}")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun checkDirectConnectivity(): Boolean = withContext(Dispatchers.IO) {
        val cm = getSystemService(ConnectivityManager::class.java)
        val networks = cm.allNetworks
        val physicalNetwork = networks.find { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } ?: cm.activeNetwork ?: return@withContext false

        try {
            val factory = physicalNetwork.socketFactory
            val client = baseClient.newBuilder()
                .socketFactory(object : javax.net.SocketFactory() {
                    override fun createSocket() = factory.createSocket().also { protect(it) }
                    override fun createSocket(h: String?, p: Int) = factory.createSocket(h, p).also { protect(it) }
                    override fun createSocket(h: String?, p: Int, lh: java.net.InetAddress?, lp: Int) = factory.createSocket(h, p, lh, lp).also { protect(it) }
                    override fun createSocket(a: java.net.InetAddress?, p: Int) = factory.createSocket(a, p).also { protect(it) }
                    override fun createSocket(a: java.net.InetAddress?, p: Int, la: java.net.InetAddress?, lp: Int) = factory.createSocket(a, p, la, lp).also { protect(it) }
                })
                .build()

            val request = okhttp3.Request.Builder()
                .url("https://ifconfig.me/ip")
                .header("User-Agent", "curl/7.68.0")
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string()?.trim() ?: ""
                body.isNotEmpty()
            }
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun checkAndOptimizeConnection(): Boolean {
        if (VpnState.status.value != VpnStatus.CONNECTED) return false
        val prefs = getSharedPreferences("vpn_prefs", MODE_PRIVATE)
        if (!prefs.getBoolean("wifi_auto_switch", true)) return false

        val directOk = checkDirectConnectivity()
        val config = database.vpnConfigDao().getById(currentConfigId) ?: return false

        val preferredDirectIds = prefs.getString("preferred_direct_config_ids", "")?.split(",")?.mapNotNull { it.toLongOrNull() }?.toSet() ?: emptySet()
        val preferredCdnIds = prefs.getString("preferred_cdn_config_ids", "")?.split(",")?.mapNotNull { it.toLongOrNull() }?.toSet() ?: emptySet()

        if (directOk && config.behindCdn) {
            val targetIds = if (preferredDirectIds.isNotEmpty()) {
                preferredDirectIds
            } else {
                val subId = config.subscriptionId
                if (subId != null) {
                    database.vpnConfigDao().getNonCdnBySubscriptionId(subId).map { it.id }.toSet()
                } else emptySet()
            }

            if (targetIds.isNotEmpty() && !targetIds.contains(currentConfigId)) {
                VpnState.updateStatus(VpnStatus.OPTIMIZING, this)
                updatePoolInDb(database, targetIds)
                restartVpn(targetIds.first())
                return true
            }
        } else if (!directOk && !config.behindCdn) {
            val targetIds = if (preferredCdnIds.isNotEmpty()) {
                preferredCdnIds
            } else {
                val subId = config.subscriptionId
                if (subId != null) {
                    database.vpnConfigDao().getInPoolBySubscriptionId(subId).filter { it.behindCdn }.map { it.id }.toSet()
                } else emptySet()
            }

            if (targetIds.isNotEmpty() && !targetIds.contains(currentConfigId)) {
                VpnState.updateStatus(VpnStatus.OPTIMIZING, this)
                updatePoolInDb(database, targetIds)
                restartVpn(targetIds.first())
                return true
            }
        }
        return false
    }

    private suspend fun updatePoolInDb(db: KapDatabase, targetIds: Set<Long>) {
        val allConfigs = db.vpnConfigDao().getAllConfigs()
        allConfigs.forEach { cfg ->
            val shouldBeInPool = targetIds.contains(cfg.id)
            if (cfg.inPool != shouldBeInPool) {
                db.vpnConfigDao().update(cfg.copy(inPool = shouldBeInPool))
            }
        }
    }

    private fun startConnectivityJob() {
        connectivityJob?.cancel()
        connectivityJob = serviceScope.launch {
            while (isActive) {
                delay(60 * 1000)
                checkAndOptimizeConnection()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(networkCallback)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        commandGeneration.incrementAndGet()

        val action = intent?.action
        if (action == null) {
            // The system re-created the service after killing the process (START_STICKY
            // restart). The tunnel died together with the process, so decide from the
            // persisted user intent - doing nothing here used to leave behind a service
            // that neither reconnected nor shut down, and whose tile was disconnected
            // from reality.
            restoreAfterProcessDeath()
            return START_STICKY
        }

        when (action) {
            ACTION_START -> {
                if (!promoteToForeground(getString(R.string.status_connecting))) return giveUp(action)
                val configId = intent.getLongExtra(EXTRA_CONFIG_ID, -1L)
                if (configId != -1L) startVpn(configId) else startVpnWithPreferredConfig()
            }
            ACTION_RESUME -> {
                if (!promoteToForeground(getString(R.string.status_connecting))) return giveUp(action)
                val configId = currentConfigId.takeIf { it != -1L } ?: VpnState.lastConfigId(this)
                if (configId != -1L) startVpn(configId) else startVpnWithPreferredConfig()
            }
            ACTION_STOP -> {
                // Still go foreground first: the request may arrive through
                // startForegroundService(), which requires startForeground() within 5s.
                promoteToForeground(getString(R.string.status_stopping))
                stopVpn()
            }
            ACTION_PAUSE -> {
                promoteToForeground(getString(R.string.status_paused))
                pauseVpn()
            }
        }
        return START_STICKY
    }

    /**
     * Brings the service to the foreground. Returns false when the system does not
     * allow this process to run a foreground service (Android 12+: background start
     * restrictions, Android 14+: blocked foreground service type). Never throws, so an
     * unhandled exception can no longer crash the process and leave the Quick Settings
     * tile permanently "unavailable".
     */
    private fun promoteToForeground(text: String): Boolean = try {
        startForeground(NOTIFICATION_ID, createNotification(text))
        true
    } catch (e: Exception) {
        Log.e(TAG, "startForeground() failed", e)
        false
    }

    /** The service cannot run right now: fail cleanly instead of lingering half-alive. */
    private fun giveUp(action: String): Int {
        Log.w(TAG, "Ignoring $action: foreground service is not allowed right now")
        VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
        stopSelf()
        return START_NOT_STICKY
    }

    /**
     * Handles a START_STICKY restart: re-establish the tunnel if the user had asked for
     * it, keep the "paused" notification if the tunnel was paused, otherwise stop.
     */
    private fun restoreAfterProcessDeath() {
        val desired = VpnState.desiredStatus(this)
        Log.i(TAG, "Service restarted by the system, desired state = $desired")

        when (desired) {
            VpnStatus.CONNECTED, VpnStatus.CONNECTING, VpnStatus.OPTIMIZING -> {
                if (!promoteToForeground(getString(R.string.status_connecting))) {
                    VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
                    stopSelf()
                    return
                }
                val configId = VpnState.lastConfigId(this)
                if (configId != -1L) startVpn(configId) else startVpnWithPreferredConfig()
            }
            VpnStatus.PAUSED -> {
                VpnState.updateStatus(VpnStatus.PAUSED, this)
                if (!promoteToForeground(getString(R.string.status_paused))) {
                    VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
                    stopSelf()
                }
            }
            VpnStatus.DISCONNECTED, VpnStatus.STOPPING -> {
                VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
                stopSelf()
            }
        }
    }

    /**
     * Picks the server to start when the request did not carry a config id (Quick
     * Settings tile / system restart).
     *
     * Only configs the user put in the pool are used - starting an arbitrary config
     * would silently connect to a server that was never selected in the app.
     */
    private fun startVpnWithPreferredConfig() {
        serviceScope.launch {
            val configId = try {
                database.vpnConfigDao().getAllInPool().firstOrNull()?.id
            } catch (e: Exception) {
                Log.e(TAG, "Failed to pick a config to start", e)
                null
            }

            if (configId == null) {
                Log.w(TAG, "No servers selected, nothing to start")
                VpnState.updateHasPoolConfigs(false, applicationContext)
                VpnState.updateStatus(VpnStatus.DISCONNECTED, this@KapVpnService)
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(applicationContext, R.string.no_configs_available, android.widget.Toast.LENGTH_SHORT).show()
                }
                notifyNoConfigAvailable()
                openMainActivity()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }

            VpnState.updateHasPoolConfigs(true, applicationContext)
            startVpn(configId)
        }
    }

    private fun createAlertNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.alert_channel_desc)
                enableVibration(true)
            }
            try {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create alert notification channel", e)
            }
        }
    }

    private fun notifyNoConfigAvailable() {
        createAlertNotificationChannel()
        val pendingIntent = PendingIntent.getActivity(
            this,
            4,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.tile_label))
            .setContentText(getString(R.string.no_configs_available))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(NO_CONFIGS_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post the no-configs notification", e)
        }
    }

    private fun openMainActivity() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching {
            @Suppress("DEPRECATION")
            sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
        }
        try {
            startActivity(mainIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open MainActivity", e)
        }
    }

    private fun notifyConnectionError(message: String) {
        createAlertNotificationChannel()
        val pendingIntent = PendingIntent.getActivity(
            this,
            5,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(ERROR_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post error notification", e)
        }
    }

    private fun startVpn(configId: Long) {
        serviceScope.launch {
            vpnLock.withLock {
                if (VpnState.status.value == VpnStatus.CONNECTED || VpnState.status.value == VpnStatus.CONNECTING) {
                    if (currentConfigId == configId) return@withLock
                    VpnState.updateStatus(VpnStatus.CONNECTING, this@KapVpnService)
                    stopVpnInternal(isRestarting = true)
                    delay(200)
                }
                try {
                    runVpnTaskLocked(configId)
                } catch (e: Exception) {
                    Log.e(TAG, "Error in startVpn", e)
                    stopVpnInternal()
                    VpnState.updateStatus(VpnStatus.DISCONNECTED, this@KapVpnService)
                    notifyConnectionError("Connection failed: ${e.message}")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun runVpnTaskLocked(configId: Long) {
        try {
            if (!KapCore.isLoaded) throw Exception("KapCore not loaded")

            currentConfigId = configId
            VpnState.updateActiveConfigId(configId)
            VpnState.updateStatus(VpnStatus.CONNECTING, this)
            startForeground(NOTIFICATION_ID, createNotification(getString(R.string.status_connecting)))

            try { tunInterface?.close() } catch (_: Exception) {}
            tunInterface = null
            runCatching { KapCore.stopSingBox() }
            runCatching { KapCore.stop() }
            delay(100)

            if (prepare(this) != null) {
                throw Exception("VPN permission required")
            }

            val config = database.vpnConfigDao().getById(configId) ?: throw Exception("Config not found")
            val endpoints = database.vpnConfigDao().getAllInPool()
            val psk = securityManager.getPsk(configId) ?: throw Exception("PSK not found")

            val prefs = getSharedPreferences("vpn_prefs", MODE_PRIVATE)
            val ipv6Enabled = prefs.getBoolean("ipv6_enabled", false)

            val builder = Builder()
                .addAddress("198.18.0.1", 24)
                .addRoute("0.0.0.0", 0)
                .addRoute("100.64.0.0", 10)
                .addDnsServer("8.8.8.8")
                .setMtu(1280)
                .setSession("KAP Client")
                .setBlocking(false)

            if (ipv6Enabled) {
                builder.addAddress("fd00::1", 128)
                builder.addRoute("::", 0)
            }

            val proxyMode = prefs.getString("proxy_mode", "allowed") ?: "allowed"
            val proxiedApps = database.proxyAppDao().getProxiedPackageNames()

            if (proxyMode == "allowed") {
                if (proxiedApps.isNotEmpty()) {
                    proxiedApps.filter { it != packageName }.forEach { builder.addAllowedApplication(it) }
                } else {
                    builder.addDisallowedApplication(packageName)
                }
            } else {
                builder.addDisallowedApplication(packageName)
                proxiedApps.filter { it != packageName }.forEach { builder.addDisallowedApplication(it) }
            }
            try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}

            var establishedTun: ParcelFileDescriptor? = null
            var attempts = 0
            while (establishedTun == null && attempts < 3) {
                attempts++
                establishedTun = builder.establish()
                if (establishedTun == null && attempts < 3) {
                    Log.w(TAG, "builder.establish() returned null, retrying (attempt $attempts)...")
                    delay(300)
                }
            }

            tunInterface = establishedTun ?: throw Exception("Failed to establish TUN interface")

            val cm = getSystemService(ConnectivityManager::class.java)
            cm.activeNetwork?.let { setUnderlyingNetworks(arrayOf(it)) }

            val finalEndpoints = if (endpoints.isEmpty()) listOf(config) else endpoints
            val urlsJson = Json.encodeToString(finalEndpoints.map { it.server })
            val behindsJson = Json.encodeToString(finalEndpoints.map { it.behindCdn })
            val cookiesJson = Json.encodeToString(finalEndpoints.map { it.cookieUplink })
            val splitsJson = Json.encodeToString(finalEndpoints.map { it.splitUplink })

            val result = KapCore.startMulti(
                serverUrl = config.server,
                endpointsJson = urlsJson,
                endpointsBehindCdnJson = behindsJson,
                endpointsCookieUplinkJson = cookiesJson,
                endpointsSplitUplinkJson = splitsJson,
                psk = psk.toByteArray(),
                uid = config.uid,
                hwid = config.hwid,
                socks5Addr = "127.0.0.1:1080",
                behindCdn = config.behindCdn,
                debug = config.debug,
                downlinkWorkers = config.downlinkWorkers,
                uplinkPipeline = config.uplinkPipeline,
                insecure = config.insecure,
                cookieUplink = config.cookieUplink,
                splitUplink = config.splitUplink
            )
            if (result != 0) throw Exception("Failed to start KapCore: $result")
            
            val sbConfig = generateSingBoxConfig(
                socksPort = 1080,
                directRu = prefs.getBoolean("direct_russian_sites", false), 
                directWhitelist = prefs.getBoolean("direct_whitelist", true), 
                blockRules = prefs.getString("routing_block", "") ?: "", 
                directRules = prefs.getString("routing_direct", "") ?: "", 
                proxyRules = prefs.getString("routing_proxy", "") ?: "", 
                defaultOutbound = prefs.getString("routing_default", "proxy") ?: "proxy",
                ipv6Enabled = ipv6Enabled
            )
            
            val sbResult = KapCore.startSingBox(sbConfig, tunInterface!!.fd)
            if (sbResult != 0) throw Exception("Failed to start sing-box: $sbResult")

            // A stop/pause request may have arrived while the tunnel was being set up.
            // The status is then no longer "up or pending", so tear down what we just
            // built (isRestarting = true keeps the state that stopVpn/pauseVpn set).
            if (!VpnState.status.value.isUp) {
                stopVpnInternal(isRestarting = true)
                return
            }

            VpnState.updateStatus(VpnStatus.CONNECTED, this)
            activeEndpoints = finalEndpoints
            val activeNames = finalEndpoints.joinToString(", ") { it.name }
            updateNotification(getString(R.string.status_connected) + ": $activeNames")

            startStatsJob()
            startConnectivityJob()
        } catch (e: Exception) {
            try {
                tunInterface?.close()
            } catch (_: Exception) {}
            tunInterface = null
            runCatching { KapCore.stopSingBox() }
            runCatching { KapCore.stop() }
            throw e
        }
    }

    private suspend fun measureHttpPing(): String? = withContext(Dispatchers.IO) {
        try {
            val startTime = System.currentTimeMillis()
            val request = okhttp3.Request.Builder().url("https://www.gstatic.com/generate_204").build()
            proxyClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) "${System.currentTimeMillis() - startTime}ms" else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun measureTcpPing(config: VpnConfig): String = withContext(Dispatchers.IO) {
        try {
            val uri = android.net.Uri.parse(config.server)
            val host = uri.host ?: return@withContext "Err"
            val port = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
            val startTime = System.currentTimeMillis()
            Socket().use { socket -> socket.connect(InetSocketAddress(host, port), 2000) }
            "${System.currentTimeMillis() - startTime}ms"
        } catch (e: Exception) {
            "Timeout"
        }
    }

    private fun generateSingBoxConfig(
        socksPort: Int, directRu: Boolean, directWhitelist: Boolean,
        blockRules: String, directRules: String, proxyRules: String, defaultOutbound: String,
        ipv6Enabled: Boolean
    ): String {
        val rules = mutableListOf<String>()
        val ruleSets = mutableListOf<String>()
        
        fun addRuleSet(tag: String): Boolean {
            val localFile = File(filesDir, "rule-sets/$tag.srs")
            return if (localFile.exists() && localFile.length() > 0L) {
                ruleSets.add("""{ "tag": "$tag", "type": "local", "format": "binary", "path": "${localFile.absolutePath}" }""")
                true
            } else false
        }

        fun parseRules(text: String, outbound: String) {
            text.split("\n").map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
                val lower = line.lowercase()
                when {
                    lower == "ip_is_private" -> rules.add("""{ "action": "route", "ip_is_private": true, "outbound": "$outbound" }""")
                    lower.startsWith("ruleset:") || lower.startsWith("geosite:") || lower.startsWith("geoip:") -> {
                        val tag = when {
                            lower.startsWith("ruleset:") -> line.substring(8).trim()
                            lower.startsWith("geosite:") -> "geosite-${line.substring(8).trim()}"
                            lower.startsWith("geoip:") -> "geoip-${line.substring(6).trim()}"
                            else -> ""
                        }
                        if (tag.substringAfter("-") == "private" && tag.startsWith("geoip-")) {
                            rules.add("""{ "action": "route", "ip_is_private": true, "outbound": "$outbound" }""")
                        } else if (addRuleSet(tag)) {
                            rules.add("""{ "action": "route", "rule_set": ["$tag"], "outbound": "$outbound" }""")
                        }
                    }
                    lower.startsWith("domain:") -> rules.add("""{ "action": "route", "domain_suffix": ["${line.substring(7).trim()}"], "outbound": "$outbound" }""")
                    lower.startsWith("full:") -> rules.add("""{ "action": "route", "domain": ["${line.substring(5).trim()}"], "outbound": "$outbound" }""")
                    lower.startsWith("cidr:") -> rules.add("""{ "action": "route", "ip_cidr": ["${line.substring(5).trim()}"], "outbound": "$outbound" }""")
                    line.contains("/") -> rules.add("""{ "action": "route", "ip_cidr": ["$line"], "outbound": "$outbound" }""")
                    else -> rules.add("""{ "action": "route", "domain_suffix": ["$line"], "outbound": "$outbound" }""")
                }
            }
        }
        
        rules.add("""{ "inbound": ["tun-in"], "action": "sniff" }""")
        rules.add("""{ "type": "logical", "mode": "or", "rules": [ { "protocol": "dns" }, { "port": 53 } ], "action": "hijack-dns" }""")
        rules.add("""{ "network": ["icmp"], "action": "route", "outbound": "direct" }""")
        if (!ipv6Enabled) {
            rules.add("""{ "ip_version": 6, "action": "route", "outbound": "block" }""")
        }
        rules.add("""{ "ip_is_private": true, "action": "route", "outbound": "direct" }""")

        if (directRu) {
            if (addRuleSet("geosite-category-ru")) rules.add("""{ "action": "route", "rule_set": ["geosite-category-ru"], "outbound": "direct" }""")
            if (addRuleSet("geoip-ru")) rules.add("""{ "action": "route", "rule_set": ["geoip-ru"], "outbound": "direct" }""")
            rules.add("""{ "action": "route", "domain_suffix": [".ru", ".xn--p1ai", ".su", ".am", ".kz", ".by"], "outbound": "direct" }""")
        }
        if (directWhitelist && addRuleSet("geoip-ru-whitelist")) rules.add("""{ "action": "route", "rule_set": ["geoip-ru-whitelist"], "outbound": "direct" }""")

        parseRules(blockRules, "block")
        parseRules(directRules, "direct")
        parseRules(proxyRules, "proxy")

        val ruleSetJson = if (ruleSets.isNotEmpty()) """ "rule_set": [ ${ruleSets.joinToString(",")} ], """ else ""
        val finalRules = mutableListOf("""{ "domain": ["github.com", "raw.githubusercontent.com", "objects.githubusercontent.com"], "action": "route", "outbound": "direct" }""")
        finalRules.addAll(rules)

        val dnsStrategy = if (ipv6Enabled) "prefer_ipv6" else "ipv4_only"
        val tunAddress = if (ipv6Enabled) """"198.18.0.2/24", "fd00::2/128"""" else """"198.18.0.2/24""""

        return """
        {
          "log": { "level": "info", "timestamp": true },
          "dns": {
            "servers": [
              { "tag": "dns_proxy", "type": "tcp", "server": "8.8.8.8", "server_port": 53, "detour": "proxy" },
              { "tag": "dns_direct", "type": "local" }
            ],
            "rules": [
              { "outbound": "any", "server": "dns_proxy" },
              { "domain": ["github.com", "raw.githubusercontent.com", "objects.githubusercontent.com"], "server": "dns_direct" },
              ${if (directRu) """{ "domain_suffix": [".ru", ".xn--p1ai", ".su", ".am", ".kz", ".by"], "server": "dns_direct" },""" else ""}
              { "query_type": ["A", "AAAA"], "server": "dns_proxy" }
            ],
            "final": "dns_proxy", "strategy": "$dnsStrategy"
          },
          "inbounds": [
            { "type": "tun", "tag": "tun-in", "address": [$tunAddress], "mtu": 1280, "stack": "gvisor", "auto_route": false, "strict_route": false }
          ],
          "outbounds": [
            { "type": "socks", "tag": "proxy", "server": "127.0.0.1", "server_port": $socksPort },
            { "type": "direct", "tag": "direct" },
            { "type": "block", "tag": "block" }
          ],
          "route": {
            "auto_detect_interface": false,
            $ruleSetJson
            "rules": [ ${finalRules.joinToString(",")} ],
            "final": "${if (defaultOutbound == "direct" || defaultOutbound == "block") defaultOutbound else "proxy"}"
          }
        }
        """.trimIndent()
    }

    private fun stopVpn() {
        val generation = commandGeneration.get()
        statsJob?.cancel()
        connectivityJob?.cancel()
        VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
        serviceScope.launch {
            try {
                vpnLock.withLock {
                    // A newer command (e.g. the user immediately reconnecting) may have
                    // arrived while we were waiting for the lock: the newest one wins.
                    if (commandGeneration.get() != generation) return@withLock
                    stopVpnInternal()
                    if (commandGeneration.get() != generation) return@withLock
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in stopVpn", e)
            }
        }
    }

    private fun pauseVpn() {
        val generation = commandGeneration.get()
        statsJob?.cancel()
        connectivityJob?.cancel()
        VpnState.updateStatus(VpnStatus.PAUSED, this)
        serviceScope.launch {
            try {
                vpnLock.withLock {
                    if (commandGeneration.get() != generation) return@withLock
                    stopVpnInternal(isRestarting = true)
                    if (commandGeneration.get() != generation) return@withLock
                    updateNotification(getString(R.string.status_paused))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in pauseVpn", e)
            }
        }
    }

    private suspend fun stopVpnInternal(isRestarting: Boolean = false) = withContext(Dispatchers.IO) {
        try {
            tunInterface?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing tunInterface", e)
        } finally {
            tunInterface = null
        }

        try {
            setUnderlyingNetworks(null)
        } catch (e: Exception) {
            Log.e(TAG, "Error resetting underlying networks", e)
        }

        if (!isRestarting) {
            VpnState.updateStatus(VpnStatus.DISCONNECTED, this@KapVpnService)
        }

        try {
            KapCore.stopSingBox()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping SingBox", e)
        }

        try {
            KapCore.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping KapCore", e)
        }
    }

    private fun startStatsJob() {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            var lastPingTime = 0L
            while (isActive) {
                val now = System.currentTimeMillis()
                if (now - lastPingTime >= 30_000) {
                    if (VpnState.status.value == VpnStatus.CONNECTED) {
                        val tunnelPing = measureHttpPing()
                        val endpointResults = activeEndpoints.associate { it.id to measureTcpPing(it) }
                        val pingInfo = activeEndpoints.joinToString(", ") { "${it.name}: ${endpointResults[it.id] ?: "N/A"}" }
                        updateNotification("${getString(R.string.status_connected)}${if (tunnelPing != null) " (HTTP: $tunnelPing)" else ""}\n$pingInfo")
                    }
                    lastPingTime = now
                }
                delay(1000)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(CHANNEL_ID, "VPN Service Channel", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(content: String): Notification {
        val pendingIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopPendingIntent = PendingIntent.getService(this, 1, Intent(this, KapVpnService::class.java).apply { action = ACTION_STOP }, PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KAP Client VPN").setContentText(content).setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setSmallIcon(R.drawable.ic_vpn_notification).setContentIntent(pendingIntent).setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)

        if (VpnState.status.value == VpnStatus.PAUSED) {
            val resumePendingIntent = PendingIntent.getService(this, 3, Intent(this, KapVpnService::class.java).apply { action = ACTION_RESUME }, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.disconnect), stopPendingIntent)
            builder.addAction(android.R.drawable.ic_media_play, getString(R.string.resume), resumePendingIntent)
        } else {
            val pausePendingIntent = PendingIntent.getService(this, 2, Intent(this, KapVpnService::class.java).apply { action = ACTION_PAUSE }, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.disconnect), stopPendingIntent)
            builder.addAction(android.R.drawable.ic_media_pause, getString(R.string.pause), pausePendingIntent)
        }
        return builder.build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification(content))
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Keep foreground VPN service active even when main activity task is swiped away from Recents
    }

    override fun onRevoke() {
        super.onRevoke()
        stopVpn()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        runBlocking {
            withContext(Dispatchers.IO) {
                vpnLock.withLock {
                    try {
                        tunInterface?.close()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error closing tunInterface in onDestroy", e)
                    } finally {
                        tunInterface = null
                    }
                    try {
                        setUnderlyingNetworks(null)
                    } catch (_: Exception) {}
                    try {
                        KapCore.stopSingBox()
                    } catch (_: Exception) {}
                    try {
                        KapCore.stop()
                    } catch (_: Exception) {}
                }
            }
        }
        if (VpnState.status.value != VpnStatus.DISCONNECTED) VpnState.updateStatus(VpnStatus.DISCONNECTED, this)
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, KapTileService::class.java)
            )
        } catch (_: Exception) {}
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
