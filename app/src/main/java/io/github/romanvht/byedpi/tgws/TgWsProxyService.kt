package io.github.romanvht.byedpi.tgws

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.utility.getPreferences
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

class TgWsProxyService : Service() {

    companion object {
        private const val TAG = "TgWsProxyService"
        private const val CHANNEL_ID = "ByeByeDPI_TgWsProxy"
        private const val NOTIFICATION_ID = 5

        // Adaptive polling: responsive while UI is open, battery-friendly in background/Doze
        private const val POLL_UI_MS = 3_000L
        private const val POLL_BG_MS = 15_000L
        private const val PORT_PROBE_TIMEOUT_MS = 1_500

        // Network switch debounce (Wi-Fi <-> 4G/5G): avoids flapping on brief handoffs
        private const val NETWORK_GRACE_MS = 15_000L
        private const val NETWORK_DEBOUNCE_MS = 20_000L

        const val ACTION_START = "${BuildConfig.APPLICATION_ID}.tgws.START"
        const val ACTION_STOP = "${BuildConfig.APPLICATION_ID}.tgws.STOP"
        const val ACTION_RESTART = "${BuildConfig.APPLICATION_ID}.tgws.RESTART"

        private val mutableState = MutableStateFlow(TgWsUiState())
        val state: StateFlow<TgWsUiState> = mutableState.asStateFlow()

        private val uiSubscribers = AtomicInteger(0)

        fun onUiVisible() {
            uiSubscribers.incrementAndGet()
        }

        fun onUiHidden() {
            uiSubscribers.updateAndGet { if (it > 0) it - 1 else 0 }
        }

        fun markStarting() {
            val cur = mutableState.value
            if (!cur.isRunning) {
                mutableState.value = cur.copy(isBusy = true, lastError = null)
            }
        }

        fun reportFailure(error: String) {
            val cur = mutableState.value
            mutableState.value = cur.copy(
                isRunning = false,
                isBusy = false,
                lastError = error,
            )
        }
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val msg = "${throwable.javaClass.simpleName}: ${throwable.message ?: "unknown"}"
        Log.e(TAG, "Unhandled error in TgWsProxyService coroutine: $msg", throwable)
        TgWsController.appendAppLog(applicationContext, "coroutine error: $msg")
        reportFailure(msg)
        stopSelf()
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    private val opMutex = Mutex()
    private val watchdog = TgWsWatchdog()
    private var monitorJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var networkRegisteredAtMs: Long = 0L
    @Volatile
    private var lastNetworkRestartMs: Long = 0L
    @Volatile
    private var activeNetworkId: Long = -1L
    @Volatile
    private var manualStopRequested: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                manualStopRequested = true
                scope.launch {
                    opMutex.withLock { stopInternal() }
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                manualStopRequested = false
                if (!promoteToForeground(getString(R.string.tg_ws_notif_starting))) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                scope.launch {
                    opMutex.withLock {
                        watchdog.resetAll()
                        restartLocked("manual/config restart")
                    }
                }
                return START_STICKY
            }
            else -> {
                manualStopRequested = false
                if (!promoteToForeground(getString(R.string.tg_ws_notif_starting))) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                scope.launch {
                    opMutex.withLock {
                        watchdog.resetAll()
                        startInternal()
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val cur = mutableState.value
        if (cur.isRunning && !manualStopRequested) {
            TgWsController.appendAppLog(this, "task removed while proxy running; verifying socket")
            scope.launch {
                opMutex.withLock {
                    val stateNow = mutableState.value
                    if (stateNow.isRunning && !manualStopRequested && !probeLocalPort(stateNow.port)) {
                        restartLocked("task-removed recovery")
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        unregisterNetworkCallback()
        try {
            if (mutableState.value.isRunning) {
                TgWsNativeProxy.stopProxy()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping native TG proxy in onDestroy", t)
        }
        // Preserve lastError so MainActivity displays the reason if startup failed
        mutableState.value = mutableState.value.copy(isRunning = false, isBusy = false)
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun restartLocked(reason: String) {
        if (manualStopRequested) return
        TgWsController.appendAppLog(this, "restarting native engine ($reason)")
        monitorJob?.cancel()
        monitorJob = null
        if (mutableState.value.isRunning) {
            runCatching { TgWsNativeProxy.stopProxy() }
            delay(200L)
        }
        watchdog.resetWindowOnly()
        // Keep isRunning = false briefly so startInternal() initializes fresh state
        mutableState.value = mutableState.value.copy(isRunning = false, isBusy = true)
        startInternal()
    }

    private suspend fun startInternal() {
        if (mutableState.value.isRunning) {
            updateNotification(buildRunningNotifText(mutableState.value))
            return
        }

        try {
            if (!TgWsNativeProxy.isAvailable()) {
                val detail = TgWsNativeProxy.lastLoadError?.let { " ($it)" }.orEmpty()
                failStartup(getString(R.string.tg_ws_unsupported_abi) + detail)
                return
            }

            val prefs = getPreferences()
            val secret = TgWsController.ensureSecret(prefs)
            val cfEnabled = prefs.getBoolean(TgWsController.PREF_CF_ENABLED, true)
            val disableSecure = prefs.getBoolean(TgWsController.PREF_DISABLE_SECURE, true)
            val cfDomain = if (cfEnabled) prefs.getString(TgWsController.PREF_CF_DOMAIN, "")?.trim().orEmpty() else ""
            val cfWorkerDomains = prefs.getString(TgWsController.PREF_CF_WORKER_DOMAINS, "")?.trim().orEmpty()
            val fakeTlsDomain = prefs.getString(TgWsController.PREF_FAKETLS_DOMAIN, "")?.trim().orEmpty()
            val poolSize = prefs.getString(TgWsController.PREF_POOL_SIZE, "4")?.toIntOrNull() ?: 4
            val bufferKb = prefs.getString(TgWsController.PREF_BUFFER_KB, "256")?.toIntOrNull() ?: 256
            val verbose = prefs.getBoolean(TgWsController.PREF_VERBOSE, false)
            val dcIps = if (cfEnabled) "" else TgWsController.DEFAULT_DC_IPS

            mutableState.value = mutableState.value.copy(
                isBusy = true,
                cfEnabled = cfEnabled,
                httpPort80 = disableSecure,
                lastError = null,
            )

            val cacheDir = TgWsController.getCacheDir(this).absolutePath
            TgWsController.appendAppLog(
                this,
                "starting: cf=$cfEnabled http80=$disableSecure pool=$poolSize buf=${bufferKb}KB"
            )

            TgWsNativeProxy.setPoolSize(poolSize)
            TgWsNativeProxy.setBufferSizeKb(bufferKb)
            TgWsNativeProxy.setCfProxyCacheDir(cacheDir)
            TgWsNativeProxy.setCfProxyConfig(enabled = cfEnabled, priority = true, userDomain = cfDomain)
            TgWsNativeProxy.setCfWorkerDomains(cfWorkerDomains)
            TgWsNativeProxy.setFakeTlsDomain(fakeTlsDomain)
            TgWsNativeProxy.setDisableSecure(disableSecure)
            TgWsNativeProxy.setForceTestDc(false)
            TgWsNativeProxy.setProxyProtocol(false)
            TgWsNativeProxy.setSecret(secret)

            var chosenPort = TgWsController.DEFAULT_PORT
            var rc = -3
            val candidates = TgWsController.selectCandidatePorts(TgWsController.DEFAULT_PORT)
            for (port in candidates) {
                if (!TgWsController.isPortAvailable(port)) {
                    TgWsController.appendAppLog(this, "port $port busy, trying next")
                    continue
                }
                chosenPort = port
                rc = TgWsNativeProxy.startProxy("127.0.0.1", port, dcIps, secret, verbose)
                if (rc == -1) {
                    TgWsController.appendAppLog(this, "engine already active (rc=-1), resetting")
                    TgWsNativeProxy.stopProxy()
                    delay(150L)
                    rc = TgWsNativeProxy.startProxy("127.0.0.1", port, dcIps, secret, verbose)
                }
                if (rc == 0) break
                TgWsController.appendAppLog(this, "StartProxy on port $port returned rc=$rc")
                if (rc != -3) break
            }

            if (rc != 0) {
                Log.e(TAG, "StartProxy failed with rc=$rc")
                val errMsg = if (rc == -3) {
                    "Порты заняты (код -3)"
                } else {
                    "Ошибка запуска (код $rc)"
                }
                failStartup(errMsg, cfEnabled, disableSecure)
                return
            }

            TgWsController.appendAppLog(this, "proxy ready on 127.0.0.1:$chosenPort")
            val activeDomain = TgWsController.readActiveDomain(this)
            val runningState = TgWsUiState(
                isRunning = true,
                isBusy = false,
                port = chosenPort,
                cfEnabled = cfEnabled,
                httpPort80 = disableSecure,
                activeDomain = activeDomain,
                stats = TgWsStats.parse(runCatching { TgWsNativeProxy.getStats() }.getOrNull()),
                lastError = null,
            )
            mutableState.value = runningState
            updateNotification(buildRunningNotifText(runningState))
            registerNetworkCallback()
            startMonitoring()
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
            Log.e(TAG, "Exception starting TG proxy: $msg", t)
            failStartup(msg)
        }
    }

    private suspend fun failStartup(
        error: String,
        cfEnabled: Boolean = mutableState.value.cfEnabled,
        httpPort80: Boolean = mutableState.value.httpPort80,
    ) {
        TgWsController.appendAppLog(this, "start failed: $error")
        unregisterNetworkCallback()
        mutableState.value = TgWsUiState(
            isRunning = false,
            isBusy = false,
            cfEnabled = cfEnabled,
            httpPort80 = httpPort80,
            lastError = error,
        )
        withContext(Dispatchers.Main) {
            Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show()
        }
        runCatching {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private suspend fun stopInternal() {
        monitorJob?.cancel()
        monitorJob = null
        unregisterNetworkCallback()
        watchdog.resetAll()
        if (mutableState.value.isRunning) {
            mutableState.value = mutableState.value.copy(isBusy = true)
            runCatching { TgWsNativeProxy.stopProxy() }
            delay(100L)
        }
        mutableState.value = TgWsUiState(isRunning = false, isBusy = false, lastError = null)
        runCatching {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun startMonitoring() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var ticks = 0
            while (isActive && mutableState.value.isRunning && !manualStopRequested) {
                val intervalMs = if (uiSubscribers.get() > 0) POLL_UI_MS else POLL_BG_MS
                delay(intervalMs)
                val current = mutableState.value
                if (!current.isRunning || manualStopRequested) break

                val parsed = TgWsStats.parse(runCatching { TgWsNativeProxy.getStats() }.getOrNull())
                val domain = TgWsController.readActiveDomain(this@TgWsProxyService)
                mutableState.value = current.copy(
                    stats = parsed,
                    activeDomain = domain.ifBlank { current.activeDomain },
                )

                // Check for Cloudflare wedge storm on every tick
                val stormDecision = watchdog.recordStatsSample(parsed, SystemClock.elapsedRealtime())
                if (stormDecision == TgWsWatchdog.Decision.RESTART_WEDGE_STORM) {
                    TgWsController.appendAppLog(
                        this@TgWsProxyService,
                        "watchdog: CF wedge storm detected -> rotating engine (${watchdog.wedgeRestarts}/${TgWsWatchdog.DEFAULT_MAX_WEDGE_RESTARTS})"
                    )
                    scope.launch {
                        opMutex.withLock {
                            if (mutableState.value.isRunning && !manualStopRequested) {
                                restartLocked("CF wedge watchdog")
                            }
                        }
                    }
                    return@launch
                }

                // Local TCP port liveness check every ~15s (every 5 UI ticks or every BG tick)
                ticks++
                val shouldProbe = (uiSubscribers.get() == 0) || (ticks % 5 == 0)
                if (shouldProbe) {
                    val reachable = probeLocalPort(current.port)
                    val probeDecision = watchdog.recordPortProbe(reachable)
                    if (probeDecision == TgWsWatchdog.Decision.RESTART_PORT_UNHEALTHY) {
                        TgWsController.appendAppLog(
                            this@TgWsProxyService,
                            "watchdog: local port ${current.port} unresponsive -> restarting (${watchdog.healthRestarts}/${TgWsWatchdog.DEFAULT_MAX_HEALTH_RESTARTS})"
                        )
                        scope.launch {
                            opMutex.withLock {
                                if (mutableState.value.isRunning && !manualStopRequested) {
                                    restartLocked("port health watchdog")
                                }
                            }
                        }
                        return@launch
                    }
                }
            }
        }
    }

    private fun probeLocalPort(port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), PORT_PROBE_TIMEOUT_MS)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkRegisteredAtMs = SystemClock.elapsedRealtime()
        activeNetworkId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { cm.activeNetwork?.networkHandle ?: -1L }.getOrDefault(-1L)
        } else {
            -1L
        }

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return

                val now = SystemClock.elapsedRealtime()
                val netId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    network.networkHandle
                } else {
                    network.hashCode().toLong()
                }
                if (activeNetworkId == -1L) {
                    activeNetworkId = netId
                    return
                }
                if (netId == activeNetworkId) return
                activeNetworkId = netId

                if (now - networkRegisteredAtMs < NETWORK_GRACE_MS) return
                if (now - lastNetworkRestartMs < NETWORK_DEBOUNCE_MS) return
                if (!mutableState.value.isRunning || manualStopRequested) return

                lastNetworkRestartMs = now
                TgWsController.appendAppLog(
                    this@TgWsProxyService,
                    "network switched (Wi-Fi/mobile) -> refreshing WS pool"
                )
                scope.launch {
                    delay(800L)
                    opMutex.withLock {
                        if (mutableState.value.isRunning && !manualStopRequested) {
                            restartLocked("network switch")
                        }
                    }
                }
            }
        }

        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(cb)
            } else {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(req, cb)
            }
            true
        }.getOrDefault(false)

        if (registered) {
            networkCallback = cb
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun buildRunningNotifText(s: TgWsUiState): String {
        val route = when {
            s.cfEnabled && s.httpPort80 -> "CF WS :80"
            s.cfEnabled -> "CF WS :443"
            else -> "Direct WS"
        }
        return "127.0.0.1:${s.port} · $route"
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.tg_ws_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun createNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TgWsProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.tg_ws_title))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, getString(R.string.service_stop_btn), stopIntent)
            .build()
    }

    private fun promoteToForeground(contentText: String): Boolean {
        return try {
            val notification = createNotification(contentText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            val msg = "FGS error: ${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
            Log.e(TAG, msg, t)
            TgWsController.appendAppLog(applicationContext, msg)
            reportFailure(msg)
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun updateNotification(contentText: String) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, createNotification(contentText))
        }.onFailure {
            Log.w(TAG, "Failed to update TG proxy notification", it)
        }
    }
}
