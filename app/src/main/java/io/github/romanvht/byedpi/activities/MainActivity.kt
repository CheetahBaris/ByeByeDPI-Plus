package io.github.romanvht.byedpi.activities

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.core.DohProvider
import io.github.romanvht.byedpi.core.LocalDohServer
import io.github.romanvht.byedpi.data.*
import io.github.romanvht.byedpi.databinding.ActivityMainBinding
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.tgws.TgWsController
import io.github.romanvht.byedpi.tgws.TgWsProxyService
import io.github.romanvht.byedpi.tgws.TgWsUiState
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import kotlin.system.exitProcess

class MainActivity : BaseActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var historyUtils: HistoryUtils
    private var haloAnimator: AnimatorSet? = null
    private var updatingTgSwitch = false
    private var appearanceConfig: AppearanceConfig = AppearanceConfig()

    companion object {
        private val TAG: String = MainActivity::class.java.simpleName
        private const val BATTERY_OPTIMIZATION_REQUESTED = "battery_optimization_requested"

        private fun collectLogs(): String? {
            return try {
                val process = Runtime.getRuntime().exec("logcat *:D -d")
                process.inputStream.bufferedReader().use { reader ->
                    reader.lineSequence()
                        .filterNot { line ->
                            line.contains("InsetsSource:") ||
                                line.contains("BLASTBufferQueue:") ||
                                line.contains("BufferQueueConsumer:") ||
                                line.contains("RenderInspector:")
                        }
                        .joinToString("\n")
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to collect logs", exception)
                null
            }
        }
    }

    private val vpnRegister =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                // Для уже запущенной сессии start() — no-op (configure пропускает стартовавшую
                // сессию), поэтому рестартуем, чтобы применились новые аргументы.
                if (appStatus.first == AppStatus.Running && getPreferences().mode() == Mode.VPN) {
                    ServiceManager.restart(this, Mode.VPN)
                    Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
                } else {
                    ServiceManager.start(this, Mode.VPN)
                }
            } else {
                Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_SHORT).show()
                updateStatus()
            }
        }

    private val logsRegister = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
        ::handleLogsFileResult
    )

    private fun handleLogsFileResult(result: ActivityResult) {
        if (result.resultCode != RESULT_OK) return
        val data = result.data ?: return
        val uri = data.data
        val path = data.getStringExtra(FileActivity.EXTRA_PATH)
        val file = if (path == null) null else File(path)
        if (uri == null && file == null) return

        lifecycleScope.launch(Dispatchers.IO) {
            val logs = collectLogs()
            if (logs == null) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, R.string.logs_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val outputStream = when {
                    uri != null -> contentResolver.openOutputStream(uri)
                    file != null -> file.outputStream()
                    else -> null
                }
                if (outputStream == null) {
                    Log.e(TAG, "Failed to open output stream")
                } else {
                    outputStream.use { stream ->
                        stream.write(logs.toByteArray())
                    }
                }
            } catch (exception: Exception) {
                Log.e(TAG, "Failed to save logs", exception)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.d(TAG, "Received intent: ${intent?.action}")

            if (intent == null) {
                Log.w(TAG, "Received null intent")
                return
            }

            val senderOrd = intent.getIntExtra(SENDER, -1)
            val sender = Sender.entries.getOrNull(senderOrd)
            if (sender == null) {
                Log.w(TAG, "Received intent with unknown sender: $senderOrd")
                return
            }

            when (val action = intent.action) {
                STARTED_BROADCAST,
                STOPPED_BROADCAST -> updateStatus()

                FAILED_BROADCAST -> {
                    val error = intent.getStringExtra(EXTRA_ERROR)?.takeIf { it.isNotBlank() }
                    val baseMessage = getString(R.string.failed_to_start, sender.name)
                    val message = if (error != null) "$baseMessage: $error" else baseMessage
                    Toast.makeText(
                        context,
                        message,
                        if (error != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                    ).show()
                    updateStatus()
                }

                else -> Log.w(TAG, "Unknown action: $action")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()

        historyUtils = HistoryUtils(this)

        val intentFilter = IntentFilter().apply {
            addAction(STARTED_BROADCAST)
            addAction(STOPPED_BROADCAST)
            addAction(FAILED_BROADCAST)
        }

        @SuppressLint("UnspecifiedRegisterReceiverFlag")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, intentFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, intentFilter)
        }

        binding.statusButtonCard.setOnClickListener {
            binding.statusButtonCard.isClickable = false
            binding.statusButtonCard.animate()
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(90)
                .withEndAction {
                    binding.statusButtonCard.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(140)
                        .start()
                }
                .start()

            val (status, _) = appStatus
            when (status) {
                AppStatus.Halted -> start()
                AppStatus.Running -> stop()
            }

            binding.statusButtonCard.postDelayed({
                binding.statusButtonCard.isClickable = true
            }, 1000)
        }

        binding.statusButtonCard.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                binding.statusButtonCard.strokeWidth = (3 * resources.displayMetrics.density).toInt()
                binding.statusButtonCard.strokeColor = MaterialColors.getColor(
                    binding.statusButtonCard,
                    androidx.appcompat.R.attr.colorPrimary,
                    android.graphics.Color.WHITE,
                )
            } else {
                binding.statusButtonCard.strokeWidth = 0
            }
        }

        binding.settingsButton.setOnClickListener {
            openSettingsScreen(null)
        }

        val chipClickListener = View.OnClickListener {
            openSettingsScreen(null)
        }
        binding.chipDoh.setOnClickListener(chipClickListener)
        binding.chipAi.setOnClickListener(chipClickListener)
        binding.chipRu.setOnClickListener(chipClickListener)

        binding.editorButton.setOnClickListener {
            val useCmdSettings = getPreferences().getCmdEnable()
            if (!useCmdSettings) {
                openSettingsScreen("ui")
            } else {
                val intent = Intent(this, SettingsActivity::class.java)
                intent.putExtra("open_fragment", "cmd")
                startActivity(intent)
            }
        }

        binding.testProxyButton.setOnClickListener {
            startActivity(Intent(this, TestActivity::class.java))
        }

        binding.domainListsButton.setOnClickListener {
            val intent = Intent(this, TestSettingsActivity::class.java)
            intent.putExtra("open_fragment", "domain_lists")
            startActivity(intent)
        }

        binding.strategyButton.setOnClickListener {
            showStrategyPicker()
        }

        setupTelegramProxyCard()
        applyAppearanceConfig()

        if (!PermissionUtils.hasNotificationPermission(this)) {
            PermissionUtils.requestNotificationPermission(this, 1)
        } else {
            requestBatteryOptimization()
        }

        if (!TestService.isRunning && !SmartStrategySynthesizer.isRunning && getPreferences().getBoolean("auto_connect", false) &&
            appStatus.first != AppStatus.Running) {
            this.start()
        }

        ShortcutUtils.update(this)

        checkForUpdatesOnLaunch()
    }

    override fun onStart() {
        super.onStart()
        TgWsProxyService.onUiVisible()
    }

    override fun onStop() {
        TgWsProxyService.onUiHidden()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ServiceManager.refresh(this)
        applyAppearanceConfig()
        updateStatus()
        updateStrategyButton()
    }

    override fun onPause() {
        super.onPause()
        stopHaloPulse()
    }

    override fun onDestroy() {
        stopHaloPulse()
        super.onDestroy()
        unregisterReceiver(receiver)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 1) {
            requestBatteryOptimization()
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_appearance -> {
                launchSettingsActivity("appearance")
                true
            }

            R.id.action_stats -> {
                startActivity(Intent(this, StatsActivity::class.java))
                true
            }

            R.id.action_diagnostics -> {
                showDiagnostics()
                true
            }

            R.id.action_ai_lab -> {
                startActivity(Intent(this, LabActivity::class.java))
                true
            }

            R.id.action_save_logs -> {
                val intent = Intent(this, FileActivity::class.java)
                intent.putExtra(FileActivity.EXTRA_MODE, FileActivity.MODE_CREATE)
                intent.putExtra(FileActivity.EXTRA_TYPE, FileActivity.TYPE_LOGS)
                logsRegister.launch(intent)
                true
            }

            R.id.action_close_app -> {
                TestService.stop()
                TgWsController.stop(this)
                lifecycleScope.launch {
                    try {
                        TestService.awaitStopped()
                        ServiceManager.waitStop()
                    } catch (exception: Exception) {
                        Log.e(TAG, "Failed to stop service before closing", exception)
                        return@launch
                    }
                    finishAffinity()
                    android.os.Process.killProcess(android.os.Process.myPid())
                    exitProcess(0)
                }
                true
            }

            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun openSettingsScreen(openFragment: String?) {
        if (TestService.isRunning || SmartStrategySynthesizer.isRunning) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }

        if (appStatus.first == AppStatus.Running) {
            AlertDialog.Builder(this)
                .setTitle(R.string.settings_stop_dialog_title)
                .setMessage(R.string.settings_stop_dialog_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_stop_dialog_confirm) { _, _ ->
                    lifecycleScope.launch {
                        ServiceManager.waitStop()
                        if (!isFinishing && !isDestroyed) {
                            launchSettingsActivity(openFragment)
                        }
                    }
                }
                .show()
            return
        }

        launchSettingsActivity(openFragment)
    }

    private fun launchSettingsActivity(openFragment: String?) {
        val intent = Intent(this, SettingsActivity::class.java)
        if (!openFragment.isNullOrBlank()) {
            intent.putExtra("open_fragment", openFragment)
        }
        startActivity(intent)
    }

    private fun setupTelegramProxyCard() {
        val available = TgWsController.isAvailable()
        binding.tgProxyCard.visibility = if (available) View.VISIBLE else View.GONE
        if (!available) return

        binding.tgProxySwitch.setOnCheckedChangeListener { _, isChecked ->
            if (updatingTgSwitch) return@setOnCheckedChangeListener
            if (isChecked) {
                TgWsController.start(this)
            } else {
                TgWsController.stop(this)
            }
        }

        binding.tgProxyCard.setOnClickListener {
            if (!binding.tgProxySwitch.isEnabled) return@setOnClickListener
            binding.tgProxySwitch.toggle()
        }

        binding.tgConnectButton.setOnClickListener {
            TgWsController.openInTelegram(this)
        }

        binding.tgLogsButton.setOnClickListener {
            startActivity(Intent(this, TgWsLogsActivity::class.java))
        }

        binding.tgSettingsButton.setOnClickListener {
            launchSettingsActivity("tg_ws")
        }

        binding.chipTg.setOnClickListener {
            TgWsController.openInTelegram(this)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TgWsProxyService.state.collect { tgState ->
                    renderTelegramProxyState(tgState)
                }
            }
        }
    }

    private fun renderTelegramProxyState(tgState: TgWsUiState) {
        updatingTgSwitch = true
        binding.tgProxySwitch.isChecked = tgState.isRunning || tgState.isBusy
        binding.tgProxySwitch.isEnabled = !tgState.isBusy
        updatingTgSwitch = false

        val tgColor = MaterialColors.getColor(
            binding.tgProxyCard,
            R.attr.appAccentTg,
            ContextCompat.getColor(this, R.color.m3_dark_tg),
        )
        val tgSoftColor = MaterialColors.getColor(
            binding.tgProxyCard,
            R.attr.appAccentTgSoft,
            ContextCompat.getColor(this, R.color.m3_dark_tg_soft),
        )
        val mutedColor = MaterialColors.getColor(
            binding.tgProxyCard,
            R.attr.appTextSecondary,
            ContextCompat.getColor(this, R.color.m3_dark_text_secondary),
        )
        val amberColor = MaterialColors.getColor(
            binding.tgProxyCard,
            R.attr.appAccentAmber,
            ContextCompat.getColor(this, R.color.m3_dark_amber),
        )

        when {
            tgState.isBusy -> {
                binding.tgProxyStatus.setText(R.string.tg_ws_subtitle_starting)
                binding.tgProxyStatus.setTextColor(mutedColor)
                binding.tgProxyActions.visibility = View.GONE
                AppearanceUtils.styleCard(binding.tgProxyCard, appearanceConfig.cardStyle)
                binding.chipTg.visibility = View.GONE
            }
            tgState.isRunning -> {
                val route = when {
                    tgState.cfEnabled && tgState.httpPort80 -> "CF WS :80"
                    tgState.cfEnabled -> "CF WS :443"
                    else -> "Direct WS"
                }
                binding.tgProxyStatus.text = getString(R.string.tg_ws_subtitle_active, tgState.port, route)
                binding.tgProxyStatus.setTextColor(tgColor)
                binding.tgConnectButton.visibility = View.VISIBLE
                binding.tgProxyActions.visibility = View.VISIBLE
                AppearanceUtils.styleCard(binding.tgProxyCard, appearanceConfig.cardStyle, strokeOverrideColor = tgSoftColor)

                binding.chipTgText.text = getString(R.string.tg_ws_chip_format, tgState.port)
                tintOval(binding.chipTgDot, tgColor, 0, 0)
                binding.chipTg.visibility = if (appearanceConfig.showStatusChips) View.VISIBLE else View.GONE
                if (appearanceConfig.showStatusChips) {
                    binding.statusChipsContainer.visibility = View.VISIBLE
                }
            }
            else -> {
                val err = tgState.lastError?.takeIf { it.isNotBlank() }
                if (err != null) {
                    binding.tgProxyStatus.text = err
                    binding.tgProxyStatus.setTextColor(amberColor)
                    binding.tgConnectButton.visibility = View.GONE
                    binding.tgProxyActions.visibility = View.VISIBLE
                    AppearanceUtils.styleCard(binding.tgProxyCard, appearanceConfig.cardStyle, strokeOverrideColor = amberColor)
                } else {
                    binding.tgProxyStatus.setText(R.string.tg_ws_subtitle_off)
                    binding.tgProxyStatus.setTextColor(mutedColor)
                    binding.tgProxyActions.visibility = View.GONE
                    AppearanceUtils.styleCard(binding.tgProxyCard, appearanceConfig.cardStyle)
                }
                binding.chipTg.visibility = View.GONE
            }
        }
    }

    private fun showDiagnostics() {
        val report = DiagnosticUtils.buildReport(this)
        val padding = (24 * resources.displayMetrics.density).toInt()

        val textView = TextView(this).apply {
            text = report
            setPadding(padding, padding / 2, padding, padding / 2)
        }

        val scrollView = ScrollView(this).apply {
            addView(textView)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics)
            .setView(scrollView)
            .setPositiveButton(R.string.diagnostic_copy) { _, _ ->
                ClipboardUtils.copy(this, report, getString(R.string.diagnostics))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val copyButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            copyButton.nextFocusLeftId = cancelButton.id
            copyButton.nextFocusRightId = cancelButton.id
            cancelButton.nextFocusLeftId = copyButton.id
            cancelButton.nextFocusRightId = copyButton.id
            copyButton.requestFocus()
        }
        dialog.show()
    }

    private fun start() {
        if (TestService.isRunning || SmartStrategySynthesizer.isRunning) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        when (getPreferences().mode()) {
            Mode.VPN -> {
                val intentPrepare = VpnService.prepare(this)
                if (intentPrepare != null) {
                    vpnRegister.launch(intentPrepare)
                } else {
                    ServiceManager.start(this, Mode.VPN)
                }
            }

            Mode.Proxy -> ServiceManager.start(this, Mode.Proxy)
        }
    }

    private fun stop() {
        ServiceManager.stop()
    }

    private fun updateStatus() {
        val (status, activeMode) = appStatus
        Log.i(TAG, "Updating status: $status, $activeMode")

        val preferences = getPreferences()
        val displayMode = if (status == AppStatus.Running) activeMode else preferences.mode()
        val modeShort = if (displayMode == Mode.VPN) {
            getString(R.string.mode_vpn_short)
        } else {
            getString(R.string.mode_proxy_short)
        }
        val (ip, port) = getProxyIpAndPort()
        binding.proxyAddress.text = getString(R.string.status_mode_address, modeShort, ip, port)

        val ringStrokePx = (2 * resources.displayMetrics.density).toInt()
        when (status) {
            AppStatus.Halted -> {
                val primaryColor = MaterialColors.getColor(
                    binding.statusButtonCard,
                    androidx.appcompat.R.attr.colorPrimary,
                    ContextCompat.getColor(this, R.color.icon_color),
                )
                val onPrimaryColor = MaterialColors.getColor(
                    binding.statusButtonCard,
                    com.google.android.material.R.attr.colorOnPrimary,
                    ContextCompat.getColor(this, android.R.color.white),
                )
                val haloColor = MaterialColors.getColor(
                    binding.statusHalo,
                    R.attr.appIconContainerBg,
                    ContextCompat.getColor(this, R.color.m3_dark_icon_bg),
                )
                val ringColor = MaterialColors.getColor(
                    binding.statusRing,
                    R.attr.appCardStroke,
                    ContextCompat.getColor(this, R.color.m3_dark_stroke),
                )

                binding.statusButtonCard.setCardBackgroundColor(primaryColor)
                binding.statusButtonIcon.setColorFilter(onPrimaryColor)
                binding.statusButtonLabel.setTextColor(onPrimaryColor)
                binding.statusButtonLabel.setText(R.string.power_pill_connect)
                binding.statusButtonIcon.contentDescription = getString(
                    if (displayMode == Mode.VPN) R.string.vpn_connect else R.string.proxy_start
                )
                val (haloRad, ringRad) = powerOuterRadiiPx()
                tintRoundedShape(binding.statusHalo, haloColor, 0, 0, haloRad)
                tintRoundedShape(binding.statusRing, android.graphics.Color.TRANSPARENT, ringStrokePx, ringColor, ringRad)
                stopHaloPulse()

                binding.statusText.setText(R.string.status_inactive)
                binding.settingsPauseBadge.visibility = View.GONE
            }

            AppStatus.Running -> {
                val greenColor = MaterialColors.getColor(
                    binding.statusButtonCard,
                    R.attr.appAccentGreen,
                    ContextCompat.getColor(this, R.color.green_active),
                )
                val greenRingColor = MaterialColors.getColor(
                    binding.statusHalo,
                    R.attr.appAccentGreenRing,
                    ContextCompat.getColor(this, R.color.m3_dark_green_ring),
                )
                val greenSoftColor = MaterialColors.getColor(
                    binding.statusRing,
                    R.attr.appAccentGreenSoft,
                    ContextCompat.getColor(this, R.color.m3_dark_green_soft),
                )

                val whiteColor = ContextCompat.getColor(this, android.R.color.white)
                binding.statusButtonCard.setCardBackgroundColor(greenColor)
                binding.statusButtonIcon.setColorFilter(whiteColor)
                binding.statusButtonLabel.setTextColor(whiteColor)
                binding.statusButtonLabel.setText(R.string.power_pill_connected)
                binding.statusButtonIcon.contentDescription = getString(
                    if (displayMode == Mode.VPN) R.string.vpn_disconnect else R.string.proxy_stop
                )
                val (haloRad, ringRad) = powerOuterRadiiPx()
                tintRoundedShape(binding.statusHalo, greenRingColor, 0, 0, haloRad)
                tintRoundedShape(binding.statusRing, android.graphics.Color.TRANSPARENT, ringStrokePx, greenSoftColor, ringRad)
                if (appearanceConfig.pulseHalo) {
                    startHaloPulse()
                } else {
                    stopHaloPulse()
                }

                binding.statusText.setText(R.string.status_active)
                binding.settingsPauseBadge.visibility = View.VISIBLE
            }
        }

        updateStatusChips(displayMode, status == AppStatus.Running)
    }

    private fun updateStatusChips(mode: Mode, isRunning: Boolean) {
        if (!appearanceConfig.showStatusChips) {
            binding.statusChipsContainer.visibility = View.GONE
            return
        }

        if (mode != Mode.VPN) {
            binding.chipDoh.visibility = View.GONE
            binding.chipAi.visibility = View.GONE
            binding.chipRu.visibility = View.GONE
            binding.statusChipsContainer.visibility =
                if (binding.chipTg.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            return
        }

        val prefs = getPreferences()
        val privateDnsState = PrivateDnsUtils.getState(this)
        val hasPrivateDns = privateDnsState is PrivateDnsState.Configured
        val dohEnabled = !hasPrivateDns && prefs.getBoolean("doh_enabled", false)
        val aiSplitEnabled = dohEnabled && prefs.getBoolean("doh_ai_split", true)
        val appListType = prefs.getStringNotNull("applist_type", "disable")
        val ruBypassEnabled = prefs.getBoolean("bypass_ru_apps", true) && appListType != "whitelist"

        val greenColor = MaterialColors.getColor(
            binding.statusChipsContainer,
            R.attr.appAccentGreen,
            ContextCompat.getColor(this, R.color.green_active),
        )
        val primaryColor = MaterialColors.getColor(
            binding.statusChipsContainer,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(this, R.color.icon_color),
        )
        val mutedColor = MaterialColors.getColor(
            binding.statusChipsContainer,
            R.attr.appTextSecondary,
            ContextCompat.getColor(this, R.color.m3_dark_text_secondary),
        )

        // Chip 1: DNS / DoH / Private DNS
        binding.chipDoh.visibility = View.VISIBLE
        when {
            hasPrivateDns -> {
                binding.chipDohText.setText(R.string.chip_private_dns)
                tintOval(binding.chipDohDot, if (isRunning) greenColor else mutedColor, 0, 0)
            }
            dohEnabled -> {
                val providerId = prefs.getStringNotNull("doh_provider", DohProvider.CLOUDFLARE.id)
                val providerLabel = when (DohProvider.fromId(providerId)) {
                    DohProvider.CLOUDFLARE -> getString(R.string.dns_cloudflare)
                    DohProvider.GOOGLE -> getString(R.string.dns_google)
                    DohProvider.QUAD9 -> getString(R.string.dns_quad9)
                    DohProvider.ADGUARD -> "AdGuard"
                    DohProvider.CUSTOM -> getString(R.string.dns_custom)
                }
                binding.chipDohText.text = getString(R.string.chip_doh_format, providerLabel)
                tintOval(binding.chipDohDot, if (isRunning) greenColor else primaryColor, 0, 0)
            }
            else -> {
                val dnsIp = prefs.getStringNotNull("dns_ip", "1.1.1.1").ifBlank { getString(R.string.dns_system) }
                binding.chipDohText.text = getString(R.string.chip_dns_format, dnsIp)
                tintOval(binding.chipDohDot, mutedColor, 0, 0)
            }
        }

        // Chip 2: AI Smart-DNS
        if (aiSplitEnabled) {
            val customAi = prefs.getStringNotNull("doh_ai_custom_dns", "").trim()
            val aiHost = LocalDohServer.parseCustomAiEndpoint(customAi)?.sniHost ?: "malw.link"
            val shortAiHost = aiHost.removePrefix("dns.")
            binding.chipAiText.text = getString(R.string.chip_ai_format, shortAiHost)
            tintOval(binding.chipAiDot, if (isRunning) primaryColor else mutedColor, 0, 0)
            binding.chipAi.visibility = View.VISIBLE
        } else {
            binding.chipAi.visibility = View.GONE
        }

        // Chip 3: RU Banks Bypass
        if (ruBypassEnabled) {
            tintOval(binding.chipRuDot, if (isRunning) greenColor else mutedColor, 0, 0)
            binding.chipRu.visibility = View.VISIBLE
        } else {
            binding.chipRu.visibility = View.GONE
        }

        binding.statusChipsContainer.visibility = View.VISIBLE
    }

    private fun applyAppearanceConfig() {
        val config = AppearanceUtils.read(getPreferences())
        appearanceConfig = config

        // Card surface style across all dashboard cards
        listOf(
            binding.strategyButton,
            binding.settingsButton,
            binding.editorButton,
            binding.testProxyButton,
            binding.domainListsButton,
        ).forEach { card ->
            AppearanceUtils.styleCard(card, config.cardStyle)
        }
        renderTelegramProxyState(TgWsProxyService.state.value)

        // Power button geometry (Circle / Squircle / Capsule)
        val density = resources.displayMetrics.density
        val isLand = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val stageLp = binding.powerStage.layoutParams
        val haloLp = binding.statusHalo.layoutParams
        val ringLp = binding.statusRing.layoutParams
        val btnLp = binding.statusButtonCard.layoutParams
        val iconLp = binding.statusButtonIcon.layoutParams

        when (config.buttonShape) {
            PowerButtonShape.CIRCLE -> {
                val stageDp = if (isLand) 148f else 172f
                val haloDp = if (isLand) 140f else 160f
                val ringDp = if (isLand) 126f else 144f
                val btnDp = if (isLand) 106f else 120f
                val iconDp = if (isLand) 44f else 50f
                stageLp.width = (stageDp * density).toInt()
                stageLp.height = (stageDp * density).toInt()
                haloLp.width = (haloDp * density).toInt()
                haloLp.height = (haloDp * density).toInt()
                ringLp.width = (ringDp * density).toInt()
                ringLp.height = (ringDp * density).toInt()
                btnLp.width = (btnDp * density).toInt()
                btnLp.height = (btnDp * density).toInt()
                iconLp.width = (iconDp * density).toInt()
                iconLp.height = (iconDp * density).toInt()
                binding.statusButtonCard.radius = (btnDp / 2f) * density
                binding.statusButtonLabel.visibility = View.GONE
            }
            PowerButtonShape.SQUIRCLE -> {
                val stageDp = if (isLand) 148f else 172f
                val haloDp = if (isLand) 140f else 160f
                val ringDp = if (isLand) 126f else 144f
                val btnDp = if (isLand) 106f else 120f
                val iconDp = if (isLand) 44f else 50f
                stageLp.width = (stageDp * density).toInt()
                stageLp.height = (stageDp * density).toInt()
                haloLp.width = (haloDp * density).toInt()
                haloLp.height = (haloDp * density).toInt()
                ringLp.width = (ringDp * density).toInt()
                ringLp.height = (ringDp * density).toInt()
                btnLp.width = (btnDp * density).toInt()
                btnLp.height = (btnDp * density).toInt()
                iconLp.width = (iconDp * density).toInt()
                iconLp.height = (iconDp * density).toInt()
                binding.statusButtonCard.radius = (if (isLand) 28f else 32f) * density
                binding.statusButtonLabel.visibility = View.GONE
            }
            PowerButtonShape.PILL -> {
                val btnW = if (isLand) 196f else 228f
                val btnH = if (isLand) 52f else 56f
                stageLp.width = ((btnW + 32f) * density).toInt()
                stageLp.height = ((btnH + 26f) * density).toInt()
                haloLp.width = ((btnW + 26f) * density).toInt()
                haloLp.height = ((btnH + 20f) * density).toInt()
                ringLp.width = ((btnW + 14f) * density).toInt()
                ringLp.height = ((btnH + 10f) * density).toInt()
                btnLp.width = (btnW * density).toInt()
                btnLp.height = (btnH * density).toInt()
                iconLp.width = (26f * density).toInt()
                iconLp.height = (26f * density).toInt()
                binding.statusButtonCard.radius = (btnH / 2f) * density
                binding.statusButtonLabel.visibility = View.VISIBLE
            }
        }
        binding.powerStage.layoutParams = stageLp
        binding.statusHalo.layoutParams = haloLp
        binding.statusRing.layoutParams = ringLp
        binding.statusButtonCard.layoutParams = btnLp
        binding.statusButtonIcon.layoutParams = iconLp
    }

    private fun powerOuterRadiiPx(): Pair<Float, Float> {
        val density = resources.displayMetrics.density
        return when (appearanceConfig.buttonShape) {
            PowerButtonShape.CIRCLE -> (80f * density) to (72f * density)
            PowerButtonShape.SQUIRCLE -> (44f * density) to (38f * density)
            PowerButtonShape.PILL -> (38f * density) to (33f * density)
        }
    }

    private fun tintRoundedShape(
        view: View,
        fillColor: Int,
        strokeWidthPx: Int,
        strokeColor: Int,
        cornerRadiusPx: Float,
    ) {
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(fillColor)
            if (strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
        view.background = drawable
    }

    private fun tintOval(view: View, fillColor: Int, strokeWidthPx: Int, strokeColor: Int) {
        val drawable = (view.background?.mutate() as? GradientDrawable) ?: GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }
        drawable.setColor(fillColor)
        if (strokeWidthPx > 0) {
            drawable.setStroke(strokeWidthPx, strokeColor)
        } else {
            drawable.setStroke(0, android.graphics.Color.TRANSPARENT)
        }
        view.background = drawable
    }

    private fun startHaloPulse() {
        if (haloAnimator?.isRunning == true) return
        stopHaloPulse()
        val scaleX = ObjectAnimator.ofFloat(binding.statusHalo, View.SCALE_X, 0.96f, 1.07f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        val scaleY = ObjectAnimator.ofFloat(binding.statusHalo, View.SCALE_Y, 0.96f, 1.07f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        val alpha = ObjectAnimator.ofFloat(binding.statusHalo, View.ALPHA, 0.95f, 0.40f).apply {
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
        haloAnimator = AnimatorSet().apply {
            playTogether(scaleX, scaleY, alpha)
            duration = 1500L
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopHaloPulse() {
        haloAnimator?.cancel()
        haloAnimator = null
        if (::binding.isInitialized) {
            binding.statusHalo.scaleX = 1f
            binding.statusHalo.scaleY = 1f
            binding.statusHalo.alpha = 0.75f
        }
    }

    private fun updateStrategyButton() {
        val useCmdSettings = getPreferences().getCmdEnable()

        if (!useCmdSettings) {
            binding.cmdButtonsRow.visibility = View.GONE
            binding.strategyButton.visibility = View.GONE
            return
        }

        binding.cmdButtonsRow.visibility = View.VISIBLE

        val pinned = historyUtils.getPinnedHistory()
        val currentCmdArgs = NetworkProfileUtils.getActiveCmdArgs(this)
        val networkPrefix = if (NetworkProfileUtils.isEnabled(this)) {
            "[${NetworkProfileUtils.getNetworkLabel(this)}] "
        } else {
            ""
        }

        val trimmedCmd = currentCmdArgs.trim()
        val matchedPinned = pinned.find { it.text.trim() == trimmedCmd }
        val matchedPreset = if (matchedPinned == null) {
            PresetUtils.getPresets(this).find { it.command.trim() == trimmedCmd }
        } else {
            null
        }
        val friendlyName = matchedPinned?.name?.takeIf { it.isNotBlank() }
            ?: matchedPreset?.title
            ?: getString(R.string.strategy_custom_name)

        binding.strategyButtonName.text = "$networkPrefix$friendlyName"
        binding.strategyButtonName.visibility = View.VISIBLE
        binding.strategyButtonText.text = currentCmdArgs.ifBlank { getString(R.string.main_strategy_picker) }
        binding.strategyButton.visibility = View.VISIBLE
    }

    private fun showStrategyPicker() {
        val pinned = historyUtils.getPinnedHistory()
        val items = if (pinned.isNotEmpty()) {
            pinned
        } else {
            PresetUtils.getPresets(this).map { preset ->
                Command(text = preset.command, pinned = false, name = preset.title)
            }
        }

        if (items.isEmpty()) {
            Toast.makeText(this, R.string.main_strategy_no_pinned, Toast.LENGTH_SHORT).show()
            return
        }

        val adapter = object : ArrayAdapter<Command>(
            this,
            R.layout.item_main_strategy,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: layoutInflater.inflate(
                    R.layout.item_main_strategy,
                    parent,
                    false
                )

                val command = getItem(position)!!

                val nameView = view.findViewById<TextView>(R.id.strategyName)
                val textView = view.findViewById<TextView>(R.id.strategyText)
                val dividerView = view.findViewById<View>(R.id.strategyDivider)

                val name = command.name?.takeIf { it.isNotBlank() }

                if (name != null) {
                    nameView.visibility = View.VISIBLE
                    nameView.text = name
                    textView.maxLines = 2
                } else {
                    nameView.visibility = View.GONE
                    textView.maxLines = 3
                }

                textView.text = command.text
                dividerView.visibility = if (position == count - 1) View.GONE else View.VISIBLE

                return view
            }
        }

        val listView = ListView(this).apply {
            divider = null
            setPadding(0, (10 * resources.displayMetrics.density).toInt(), 0, 0)
            this.adapter = adapter
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.main_strategy_picker))
            .setView(listView)
            .setNegativeButton(getString(android.R.string.cancel), null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            applyStrategy(items[position].text)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun applyStrategy(commandText: String) {
        NetworkProfileUtils.saveActiveCmdArgs(this, commandText)

        updateStrategyButton()

        if (appStatus.first == AppStatus.Running) {
            val mode = getPreferences().mode()
            if (mode == Mode.VPN) {
                val intentPrepare = VpnService.prepare(this)
                if (intentPrepare != null) {
                    vpnRegister.launch(intentPrepare)
                    return
                }
            }

            ServiceManager.restart(this, mode)
            Toast.makeText(this, R.string.service_restart, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- In-app обновления (GitHub Releases + CHANGELOG) ----

    private fun checkForUpdatesOnLaunch() {
        val prefs = getPreferences()
        lifecycleScope.launch {
            showWhatsNewAfterUpdate(prefs)
            showUpdateAvailable(prefs)
        }
    }

    /** Сводка «что нового» при запуске после обновления (в т.ч. ручного). */
    private suspend fun showWhatsNewAfterUpdate(prefs: SharedPreferences) {
        val current = UpdateChecker.currentVersion()
        val lastSeen = prefs.getStringNotNull("last_seen_version", "")
        if (lastSeen == current) return
        prefs.edit { putString("last_seen_version", current) }
        if (lastSeen.isEmpty()) return // первый запуск после introducing фичи — без диалога
        val changelog = UpdateChecker.changelogForVersion(current) ?: return
        if (isFinishing || isDestroyed) return
        showScrollableDialog(
            getString(R.string.whats_new_title, current),
            changelog,
        )
    }

    /** Фоновая проверка новой версии; диалог со сводкой (не чаще одного раза на версию). */
    private suspend fun showUpdateAvailable(prefs: SharedPreferences) {
        val update = UpdateChecker.check() ?: return
        if (update.version == prefs.getString("update_dismissed_version", null)) return
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_available_title, update.version))
            .setView(buildScrollableText(update.changelog))
            .setNegativeButton(R.string.update_dismiss) { _, _ ->
                prefs.edit { putString("update_dismissed_version", update.version) }
            }
            .setPositiveButton(R.string.update_download) { _, _ -> installUpdate(update) }
            .show()
    }

    private fun installUpdate(update: UpdateChecker.AppUpdate) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(this, R.string.update_install_permission, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }

        val progressText = TextView(this).apply {
            setPadding(
                (24 * resources.displayMetrics.density).toInt(),
                (16 * resources.displayMetrics.density).toInt(),
                (24 * resources.displayMetrics.density).toInt(),
                (16 * resources.displayMetrics.density).toInt(),
            )
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.update_downloading)
            .setView(progressText)
            .setCancelable(false)
            .create()
        dialog.show()

        lifecycleScope.launch {
            try {
                val file = UpdateChecker.download(this@MainActivity, update) { percent ->
                    progressText.text = getString(R.string.update_downloading_progress, percent)
                }
                dialog.dismiss()
                openInstaller(file)
            } catch (exception: Exception) {
                Log.e(TAG, "Update download failed", exception)
                dialog.dismiss()
                showUpdateError(update, exception.message ?: "")
            }
        }
    }

    private fun openInstaller(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (exception: Exception) {
            Log.e(TAG, "Failed to open installer", exception)
        }
    }

    private fun showUpdateError(update: UpdateChecker.AppUpdate, error: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.update_failed_title)
            .setMessage(error)
            .setNeutralButton(R.string.update_open_release) { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showScrollableDialog(title: String, body: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(buildScrollableText(body))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun buildScrollableText(text: String): View {
        val padding = (24 * resources.displayMetrics.density).toInt()
        val textView = TextView(this).apply {
            this.text = text
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        return ScrollView(this).apply { addView(textView) }
    }

    private fun requestBatteryOptimization() {
        val preferences = getPreferences()
        val alreadyRequested = preferences.getBoolean(BATTERY_OPTIMIZATION_REQUESTED, false)

        if (!alreadyRequested && !PermissionUtils.isBatteryOptimizationDisabled(this)) {
            PermissionUtils.requestBatteryOptimization(this)
            preferences.edit { putBoolean(BATTERY_OPTIMIZATION_REQUESTED, true) }
        }
    }
}
