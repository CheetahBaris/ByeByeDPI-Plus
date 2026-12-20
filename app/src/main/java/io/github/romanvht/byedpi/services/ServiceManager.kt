package io.github.romanvht.byedpi.services

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.util.Log
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.SmartStrategySynthesizer
import io.github.romanvht.byedpi.utility.createPauseNotification
import io.github.romanvht.byedpi.utility.getCmdEnable
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.registerNotificationChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

object ServiceManager {
    private const val TAG = "ServiceManager"
    private const val PAUSE_NOTIFICATION_ID = 3
    private val scope = CoroutineScope(
        Dispatchers.Main.immediate + SupervisorJob() + CoroutineExceptionHandler {
            _, error -> Log.e(TAG, "Service command failed", error)
        }
    )
    private val commands = AtomicLong()
    private val mutex = Mutex()
    private var application: Application? = null
    private var session: Session? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkSwitchJob: Job? = null
    private var lastActiveCommand: String? = null
    @Volatile
    private var lastDohStatsSummary: String = ""
    @Volatile
    var lastError: String? = null
        private set

    init {
        EngineStatsBridge.fetchStats = { fetchLiveStats() }
        EngineStatsBridge.fetchDohStats = { lastDohStatsSummary }
    }

    private class Session(val mode: Mode, val engine: NativeEngine) {
        val configuration = CompletableDeferred<Configuration>()
        val configured = CompletableDeferred<Boolean>()
        val started = CompletableDeferred<Boolean>()
        val stopped = CompletableDeferred<Unit>()
        var stopping = false
        var job: Job? = null
    }

    fun start(context: Context, mode: Mode) {
        val app = context.applicationContext as Application
        scope.launch { waitStart(app, mode) }
    }

    suspend fun waitStart(context: Context, mode: Mode): Boolean {
        val app = context.applicationContext as Application
        val command = commands.incrementAndGet()
        return withContext(Dispatchers.Main.immediate) {
            startSession(app, mode, command)
        }
    }

    fun stop() {
        scope.launch { waitStop() }
    }

    suspend fun waitStop() {
        commands.incrementAndGet()
        withContext(Dispatchers.Main.immediate + NonCancellable) {
            application?.let {
                restore(it)
                (it.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(PAUSE_NOTIFICATION_ID)
            }
            val current = session ?: return@withContext
            stopSession(current)
        }
    }

    private val isBusyTesting: Boolean
        get() = TestService.isRunning || SmartStrategySynthesizer.isRunning

    fun restart(context: Context, mode: Mode) {
        val app = context.applicationContext as Application
        val command = commands.incrementAndGet()
        scope.launch {
            if (isBusyTesting) return@launch
            restore(app)
            session?.let { stopSession(it) }
            if (commands.get() == command) startSession(app, mode, command)
        }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext as Application
        scope.launch { restore(app) }
    }

    suspend fun fetchLiveStats(): EngineStats? {
        val activeEngine = withContext(Dispatchers.Main.immediate) {
            session?.takeIf { !it.stopping }?.engine
        } ?: run {
            lastDohStatsSummary = ""
            EngineStatsBridge.lastStats = null
            return null
        }
        val (json, doh) = activeEngine.queryStats() ?: return null
        lastDohStatsSummary = doh
        return EngineStats.fromJson(json).also { EngineStatsBridge.lastStats = it }
    }

    suspend fun handleAction(context: Context, action: String, mode: Mode, sourcePid: Int = 0) {
        val app = context.applicationContext as Application
        withContext(Dispatchers.Main.immediate) {
            if (isBusyTesting) return@withContext
            restore(app)
            val activePid = session?.engine?.processId?.takeIf { it > 0 } ?: NativeEngine.running(app)?.second
            if (sourcePid > 0 && sourcePid != activePid) return@withContext
            if (sourcePid > 0 && (action == STOP_ACTION || action == PAUSE_ACTION) && session?.mode != mode) {
                return@withContext
            }
            when (action) {
                START_ACTION, RESUME_ACTION, RESTART_ACTION -> {
                    if (mode != Mode.VPN || VpnService.prepare(app) == null) {
                        val configured = CompletableDeferred<Boolean>()
                        val command = commands.incrementAndGet()
                        val startup = scope.launch {
                            try {
                                if (action == RESTART_ACTION) {
                                    session?.let { stopSession(it) }
                                }
                                startSession(app, mode, command, configured)
                            } finally {
                                configured.complete(false)
                            }
                        }
                        if (withTimeoutOrNull(8_000) { configured.await() } != true) {
                            startup.cancel()
                            if (commands.get() == command) {
                                session?.let {
                                    stopSession(it, await = false)
                                    it.engine.abort()
                                }
                                waitStop()
                            }
                        }
                    } else if (session?.mode == mode) {
                        waitStop()
                    }
                }
                STOP_ACTION, PAUSE_ACTION -> {
                    val activeMode = session?.mode ?: mode
                    waitStop()
                    if (session != null || isBusyTesting) return@withContext
                    if (action == PAUSE_ACTION) {
                        val notifications = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        val channel = if (activeMode == Mode.VPN) "ByeDPIVpn" else "ByeDPI Proxy"
                        val name = if (activeMode == Mode.VPN) R.string.vpn_channel_name else R.string.proxy_channel_name
                        registerNotificationChannel(app, channel, name)
                        notifications.notify(PAUSE_NOTIFICATION_ID, createPauseNotification(
                            app, channel, R.string.notification_title, R.string.service_paused_text, activeMode,
                        ))
                    }
                }
            }
        }
    }

    private suspend fun startSession(
        app: Application,
        mode: Mode,
        command: Long,
        configured: CompletableDeferred<Boolean>? = null,
    ): Boolean = mutex.withLock {
        if (isBusyTesting || commands.get() != command) return@withLock false
        restore(app)
        session?.let { previous ->
            if (!previous.stopping && previous.mode == mode) {
                configure(previous, app)
                configured?.complete(previous.configured.await())
                return@withLock previous.started.await()
            }
            stopSession(previous)
        }
        if (isBusyTesting || commands.get() != command) return@withLock false

        val current = Session(mode, NativeEngine(app, mode))
        session = current
        lastError = null
        lastActiveCommand = NetworkProfileUtils.getActiveCmdArgs(app)
        startNetworkObserver(app)
        configure(current, app)
        publish(mode, AppStatus.Running, STARTED_BROADCAST)
        if (io.github.romanvht.byedpi.tgws.TgWsController.isAvailable() &&
            io.github.romanvht.byedpi.tgws.TgWsController.isAutoStartEnabled(app)
        ) {
            io.github.romanvht.byedpi.tgws.TgWsController.start(app)
        }
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(PAUSE_NOTIFICATION_ID)
        monitor(current, launchService = true)
        try {
            configured?.complete(current.configured.await())
            current.started.await()
        } catch (e: CancellationException) {
            stopSession(current, await = false)
            throw e
        }
    }

    private suspend fun stopSession(current: Session, await: Boolean = true) {
        if (!current.stopping) {
            current.stopping = true
            current.started.complete(false)
            current.job?.cancel()
        }
        if (await) current.stopped.await()
    }

    private fun configure(current: Session, app: Application) {
        if (current.configuration.isCompleted || current.started.isCompleted) return
        try {
            current.configuration.complete(NativeEngine.configuration(app))
        } catch (e: Exception) {
            current.configuration.completeExceptionally(e)
        }
    }

    private fun restore(app: Application) {
        application = app
        if (session != null || isBusyTesting) return
        val running = NativeEngine.running(app)
        if (running == null) {
            app.stopService(Intent(app, ByeDpiVpnService::class.java))
            app.stopService(Intent(app, ByeDpiProxyService::class.java))
            val notifications = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notifications.cancel(ByeDpiVpnService.FOREGROUND_SERVICE_ID)
            notifications.cancel(ByeDpiProxyService.FOREGROUND_SERVICE_ID)
            if (appStatus.first != AppStatus.Halted) publish(appStatus.second, AppStatus.Halted, STOPPED_BROADCAST)
            return
        }
        val current = Session(running.first, NativeEngine(app, running.first, running.second))
        session = current
        lastActiveCommand = NetworkProfileUtils.getActiveCmdArgs(app)
        startNetworkObserver(app)
        publish(current.mode, AppStatus.Running, STARTED_BROADCAST)
        monitor(current, launchService = false)
    }

    private fun monitor(current: Session, launchService: Boolean) {
        current.engine.onStopping = {
            if (session === current && !current.stopping) stop()
        }
        current.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var failed = false
            var failureReason: String? = null
            try {
                current.engine.connect(launchService)
                coroutineScope {
                    launch {
                        current.engine.awaitConfigured()
                        current.configured.complete(true)
                    }
                    val ready = async { current.engine.awaitStarted() }
                    try {
                        if (current.engine.needsConfiguration) {
                            select {
                                ready.onAwait { }
                                current.configuration.onAwait { current.engine.start(it) }
                            }
                        } else {
                            ready.await()
                        }
                    } finally {
                        ready.cancel()
                    }
                }
                if (!current.stopping) {
                    lastError = null
                    publish(current.mode, AppStatus.Running, STARTED_BROADCAST)
                    current.started.complete(true)
                }
                current.engine.awaitExit()
            } catch (_: CancellationException) {
                failed = !current.stopping
            } catch (e: Exception) {
                failed = !current.stopping
                if (failed) {
                    failureReason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    Log.e(TAG, "Native service failed", e)
                }
            } finally {
                current.configured.complete(false)
                withContext(NonCancellable) {
                    try {
                        current.engine.stop()
                        finish(current, failed && !current.stopping, failureReason)
                    } catch (e: Exception) {
                        val stopReason = failureReason ?: e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                        Log.e(TAG, "Could not confirm native process exit", e)
                        lastError = stopReason
                        current.started.complete(false)
                        current.stopped.completeExceptionally(e)
                        publish(current.mode, AppStatus.Halted, FAILED_BROADCAST, stopReason)
                        scope.launch {
                            current.engine.awaitStopped()
                            finish(current, failed = true, error = stopReason)
                        }
                    }
                }
            }
        }
    }

    private fun finish(current: Session, failed: Boolean, error: String? = null) {
        current.engine.onStopping = null
        if (session === current) {
            session = null
            lastDohStatsSummary = ""
            lastError = if (failed) error else null
            stopNetworkObserver()
            publish(
                current.mode,
                AppStatus.Halted,
                if (failed) FAILED_BROADCAST else STOPPED_BROADCAST,
                if (failed) error else null,
            )
        }
        current.started.complete(false)
        current.stopped.complete(Unit)
    }

    private fun startNetworkObserver(app: Application) {
        if (networkCallback != null) return
        var registered: ConnectivityManager.NetworkCallback? = null
        registered = NetworkProfileUtils.registerNetworkCallback(app) { newType ->
            scope.launch {
                if (networkCallback == null || networkCallback !== registered) return@launch
                networkSwitchJob?.cancel()
                networkSwitchJob = scope.launch {
                    delay(1_500)
                    if (networkCallback == null || networkCallback !== registered) return@launch
                    val activeSession = session ?: return@launch
                    if (activeSession.stopping || isBusyTesting) return@launch
                    if (!NetworkProfileUtils.isEnabled(app) || !app.getPreferences().getCmdEnable()) return@launch
                    val targetCmd = NetworkProfileUtils.getActiveCmdArgs(app, newType)
                    if (targetCmd == lastActiveCommand) return@launch
                    if (activeSession.mode == Mode.VPN && VpnService.prepare(app) != null) return@launch
                    Log.i(TAG, "Network changed to $newType; restarting with matching profile")
                    restart(app, activeSession.mode)
                }
            }
        }
        networkCallback = registered
    }

    private fun stopNetworkObserver() {
        networkSwitchJob?.cancel()
        networkSwitchJob = null
        val app = application
        if (app != null && networkCallback != null) {
            NetworkProfileUtils.unregisterNetworkCallback(app, networkCallback)
        }
        networkCallback = null
    }

    private fun publish(mode: Mode, status: AppStatus, action: String, error: String? = null) {
        setStatus(status, mode)
        val sender = if (mode == Mode.VPN) Sender.VPN else Sender.Proxy
        application?.let {
            val intent = Intent(action).setPackage(it.packageName).putExtra(SENDER, sender.ordinal)
            if (!error.isNullOrBlank()) {
                intent.putExtra(EXTRA_ERROR, error)
            }
            it.sendBroadcast(intent)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) QuickTileService.updateTile()
    }
}
