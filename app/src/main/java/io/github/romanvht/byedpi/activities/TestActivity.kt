package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.graphics.Typeface
import android.net.VpnService
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.adapters.StrategyResultAdapter
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.StrategyResult
import io.github.romanvht.byedpi.data.TestState
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.ClipboardUtils
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.SmartStrategySynthesizer
import io.github.romanvht.byedpi.utility.SynthResult
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TestActivity : BaseActivity() {

    private lateinit var strategiesRecyclerView: RecyclerView
    private lateinit var progressTextView: TextView
    private lateinit var disclaimerTextView: TextView
    private lateinit var startStopButton: MaterialButton
    private lateinit var smartSynthButton: MaterialButton
    private lateinit var aiLabButton: MaterialButton
    private lateinit var smartSynthProgressBox: LinearLayout
    private lateinit var smartSynthPhaseText: TextView
    private lateinit var smartSynthPercentText: TextView
    private lateinit var smartSynthProgressBar: ProgressBar
    private lateinit var smartSynthDetailText: TextView
    private lateinit var listProgressWrap: LinearLayout
    private lateinit var listProgressCounter: TextView
    private lateinit var listBestTextView: TextView
    private lateinit var listProgressBar: ProgressBar
    private lateinit var applyBestButton: MaterialButton
    private lateinit var resultsHeader: LinearLayout

    private lateinit var strategyAdapter: StrategyResultAdapter
    private lateinit var cmdHistoryUtils: HistoryUtils

    private val strategies = mutableListOf<StrategyResult>()
    private var renderedRunId = -1L
    private var synthJob: Job? = null
    private val isSynthesizing: Boolean get() = (synthJob?.isCompleted == false) || SmartStrategySynthesizer.isRunning
    private val isTesting: Boolean get() = TestService.isRunning
    private val prefs by lazy { getPreferences() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        setContentView(R.layout.activity_proxy_test)
        setupToolbar()

        cmdHistoryUtils = HistoryUtils(this)
        strategiesRecyclerView = findViewById(R.id.strategiesRecyclerView)
        startStopButton = findViewById(R.id.startStopButton)
        progressTextView = findViewById(R.id.progressTextView)
        disclaimerTextView = findViewById(R.id.disclaimerTextView)

        smartSynthButton = findViewById(R.id.smartSynthButton)
        aiLabButton = findViewById(R.id.aiLabButton)
        smartSynthProgressBox = findViewById(R.id.smartSynthProgressBox)
        smartSynthPhaseText = findViewById(R.id.smartSynthPhaseText)
        smartSynthPercentText = findViewById(R.id.smartSynthPercentText)
        smartSynthProgressBar = findViewById(R.id.smartSynthProgressBar)
        smartSynthDetailText = findViewById(R.id.smartSynthDetailText)

        listProgressWrap = findViewById(R.id.listProgressWrap)
        listProgressCounter = findViewById(R.id.listProgressCounter)
        listBestTextView = findViewById(R.id.listBestTextView)
        listProgressBar = findViewById(R.id.listProgressBar)
        applyBestButton = findViewById(R.id.applyBestButton)
        resultsHeader = findViewById(R.id.resultsHeader)

        strategyAdapter = StrategyResultAdapter(
            this,
            onApply = { command ->
                addToHistory(command)
            }
        )

        strategiesRecyclerView.layoutManager = LinearLayoutManager(this)
        strategiesRecyclerView.adapter = strategyAdapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TestService.state.collect { state ->
                    renderState(state)
                    if (!state.isLoaded && !state.isRunning) TestService.loadResults(applicationContext)
                }
            }
        }

        smartSynthButton.setOnClickListener {
            if (isSynthesizing) {
                synthJob?.cancel()
            } else {
                confirmAndStartSmartSynthesizer()
            }
        }

        startStopButton.setOnClickListener {
            if (isSynthesizing) {
                Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startStopButton.isClickable = false

            if (isTesting) TestService.stop() else TestService.start(this)

            startStopButton.postDelayed({ startStopButton.isClickable = true }, 1000)
        }

        applyBestButton.setOnClickListener {
            applyBestStrategy()
        }

        aiLabButton.setOnClickListener {
            // Лаборатория сама проверяет занятость движка при старте прогона.
            startActivity(Intent(this, LabActivity::class.java))
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    val intent = Intent(this@TestActivity, MainActivity::class.java)
                    intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    startActivity(intent)
                }
                finish()
            }
        })

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onDestroy() {
        synthJob?.cancel()
        synthJob = null
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_test, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_copy_log -> {
                copyLog()
                true
            }
            R.id.action_settings -> {
                if (!isTesting && !isSynthesizing) {
                    val intent = Intent(this, TestSettingsActivity::class.java)
                    startActivity(intent)
                } else {
                    Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
                }
                true
            }
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun renderState(state: TestState) {
        startStopButton.text = getString(if (state.isRunning) R.string.test_stop_short else R.string.test_start_short)
        startStopButton.isEnabled = !state.isStopping && !isSynthesizing
        smartSynthButton.isEnabled = !state.isRunning

        if (state.isRunning || isSynthesizing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        progressTextView.text = when {
            state.isRunning && state.currentStrategy > 0 ->
                getString(R.string.test_process, state.currentStrategy, state.strategies.size)
            state.isRunning -> getString(R.string.test_start)
            state.failed || state.wasInterrupted -> getString(R.string.test_proxy_error)
            state.strategies.isNotEmpty() -> getString(R.string.test_complete)
            else -> getString(R.string.test_list_subtitle)
        }

        val totalStrategies = state.strategies.size
        val completedCount = state.strategies.count { it.isCompleted }
        val bestStrategy = state.strategies
            .filter { it.isCompleted && it.successCount > 0 }
            .sortedWith(
                compareByDescending<StrategyResult> { it.successPercentage }
                    .thenByDescending { it.successCount }
                    .thenBy { if (it.avgLatencyMs > 0) it.avgLatencyMs else Long.MAX_VALUE }
            )
            .firstOrNull()

        if (state.isRunning && totalStrategies > 0) {
            listProgressWrap.visibility = View.VISIBLE
            val currentIdx = state.currentStrategy.coerceIn(0, totalStrategies)
            listProgressCounter.text = getString(R.string.test_process, currentIdx, totalStrategies)
            listProgressBar.max = totalStrategies
            listProgressBar.progress = completedCount.coerceAtLeast(currentIdx - 1).coerceIn(0, totalStrategies)
            listBestTextView.text = if (bestStrategy != null) {
                getString(R.string.test_best_label, bestStrategy.successPercentage)
            } else {
                ""
            }
        } else {
            listProgressWrap.visibility = View.GONE
        }

        if (!state.isRunning && !isSynthesizing && bestStrategy != null) {
            applyBestButton.visibility = View.VISIBLE
            applyBestButton.text = getString(R.string.test_apply_best_pct, bestStrategy.successPercentage)
        } else {
            applyBestButton.visibility = View.GONE
        }

        resultsHeader.visibility = if (state.strategies.isNotEmpty()) View.VISIBLE else View.GONE
        disclaimerTextView.visibility = if (state.wasInterrupted || (!state.isRunning && state.strategies.isEmpty())) {
            View.VISIBLE
        } else {
            View.GONE
        }
        disclaimerTextView.text = getString(if (state.wasInterrupted) R.string.test_crash else R.string.test_disclaimer)

        strategyAdapter.setTestingState(state.isRunning)
        val replace = renderedRunId != state.runId || strategies.map { it.command } != state.strategies.map { it.command }
        val reorder = replace || strategies.indices.any { strategies[it].isCompleted != state.strategies[it].isCompleted }
        if (replace) {
            strategies.clear()
            strategies.addAll(state.strategies.map { it.copy(siteResults = it.siteResults.toMutableList()) })
            renderedRunId = state.runId
        } else {
            strategies.forEachIndexed { index, strategy ->
                val value = state.strategies[index]
                if (strategy.copy(isExpanded = value.isExpanded) != value) {
                    strategy.successCount = value.successCount
                    strategy.totalRequests = value.totalRequests
                    strategy.currentProgress = value.currentProgress
                    strategy.totalLatencyMs = value.totalLatencyMs
                    strategy.isCompleted = value.isCompleted
                    strategy.siteResults.clear()
                    strategy.siteResults.addAll(value.siteResults)
                    if (!reorder) strategyAdapter.updateStrategy(strategy)
                }
            }
        }
        if (reorder) strategyAdapter.updateStrategies(strategies)
    }

    private fun applyBestStrategy() {
        if (isTesting || isSynthesizing) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val best = strategies
            .filter { it.isCompleted && it.successCount > 0 }
            .sortedWith(
                compareByDescending<StrategyResult> { it.successPercentage }
                    .thenByDescending { it.successCount }
                    .thenBy { if (it.avgLatencyMs > 0) it.avgLatencyMs else Long.MAX_VALUE }
            )
            .firstOrNull()

        if (best == null) {
            Toast.makeText(this, R.string.test_no_best_strategy, Toast.LENGTH_SHORT).show()
            return
        }
        addToHistory(best.command, pin = true)
    }

    private fun confirmAndStartSmartSynthesizer() {
        if (isTesting || isSynthesizing) {
            Toast.makeText(this, R.string.test_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.smart_synth_title)
            .setMessage(R.string.smart_synth_confirm_message)
            .setPositiveButton(R.string.smart_synth_start) { _, _ ->
                runSmartSynthesizer()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runSmartSynthesizer() {
        if (isTesting || isSynthesizing) return

        smartSynthProgressBox.visibility = View.VISIBLE
        smartSynthPhaseText.text = getString(R.string.smart_synth_running)
        smartSynthPercentText.text = "0%"
        smartSynthProgressBar.progress = 0
        smartSynthDetailText.text = ""
        smartSynthButton.setText(R.string.test_smart_cancel_btn)
        startStopButton.isEnabled = false
        applyBestButton.visibility = View.GONE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        synthJob = lifecycleScope.launch {
            try {
                ServiceManager.waitStop()
                val synthesizer = SmartStrategySynthesizer(applicationContext)
                val result = synthesizer.synthesize(
                    onProgress = { progress ->
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                val pct = progress.percent.coerceIn(0, 100)
                                smartSynthPhaseText.text = progress.phaseTitle
                                smartSynthPercentText.text = "$pct%"
                                smartSynthProgressBar.progress = pct
                                smartSynthDetailText.text = progress.detail
                            }
                        }
                    }
                )
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        showSynthResultDialog(result)
                    }
                }
            } catch (_: CancellationException) {
                if (!isFinishing && !isDestroyed) {
                    smartSynthProgressBox.visibility = View.GONE
                    Toast.makeText(this@TestActivity, R.string.smart_synth_cancelled, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    smartSynthProgressBox.visibility = View.GONE
                    Toast.makeText(
                        this@TestActivity,
                        getString(R.string.smart_synth_failed, e.message ?: "Error"),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            } finally {
                synthJob = null
                if (!isFinishing && !isDestroyed) {
                    smartSynthButton.setText(R.string.test_smart_start_btn)
                    startStopButton.isEnabled = !TestService.state.value.isStopping
                    if (!isTesting) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    renderState(TestService.state.value)
                }
            }
        }
    }

    private fun showSynthResultDialog(result: SynthResult) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val currentNet = NetworkProfileUtils.getCurrentNetworkType(this)
        val netLabel = NetworkProfileUtils.getNetworkLabel(this, currentNet)
        val summary = buildString {
            appendLine("Network: $netLabel")
            appendLine("YouTube / GoogleVideo (64KB): ${result.youtubeScore}")
            appendLine("  ${result.youtubeWinner}")
            appendLine()
            appendLine("Discord / Cloudflare / General: ${result.generalScore}")
            appendLine("  ${result.generalWinner}")
            appendLine()
            appendLine("QUIC UDP: ${result.quicMode}")
            appendLine("Discord Voice STUN UDP: ${if (result.stunOk) "OK" else "FAIL"}")
            if (result.avgLatencyMs > 0L) {
                appendLine("Avg latency: ${result.avgLatencyMs} ms")
            }
            appendLine()
            appendLine("Command:")
            append(result.command)
        }

        val tv = TextView(this).apply {
            text = summary
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(pad, pad / 2, pad, pad / 2)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }

        val applyLabel = if (currentNet == io.github.romanvht.byedpi.utility.NetworkType.WIFI ||
            currentNet == io.github.romanvht.byedpi.utility.NetworkType.MOBILE
        ) {
            getString(R.string.smart_synth_apply_for_network, netLabel)
        } else {
            getString(R.string.smart_synth_apply_pin)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.smart_synth_result_title)
            .setView(scroll)
            .setPositiveButton(applyLabel) { _, _ ->
                if (currentNet == io.github.romanvht.byedpi.utility.NetworkType.WIFI ||
                    currentNet == io.github.romanvht.byedpi.utility.NetworkType.MOBILE
                ) {
                    NetworkProfileUtils.saveForNetworkProfile(this, result.command, commit = true, networkType = currentNet)
                }
                addToHistory(result.command, pin = true)
            }
            .setNeutralButton(R.string.diagnostic_copy) { _, _ ->
                ClipboardUtils.copy(this, result.command, "smart_strategy", showToast = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addToHistory(command: String, pin: Boolean = false) {
        if (isTesting) return

        NetworkProfileUtils.saveActiveCmdArgs(this, command, commit = true)
        lifecycleScope.launch(Dispatchers.IO) {
            cmdHistoryUtils.addCommand(command)
            if (pin) {
                cmdHistoryUtils.pinCommand(command)
            }

            val mode = prefs.mode()
            if (mode == Mode.VPN && VpnService.prepare(this@TestActivity) != null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@TestActivity,
                        R.string.cmd_history_vpn_required,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return@launch
            }

            val toastText = withContext(Dispatchers.Main) {
                if (!isTesting && appStatus.first == AppStatus.Running) {
                    ServiceManager.restart(this@TestActivity, mode)
                    R.string.service_restart
                } else {
                    R.string.cmd_history_applied
                }
            }

            withContext(Dispatchers.Main) {
                Toast.makeText(this@TestActivity, toastText, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun copyLog() {
        val completeStrategies = strategies.filter { it.isCompleted }

        if (completeStrategies.isEmpty()) {
            Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            return
        }

        val sb = StringBuilder()

        completeStrategies.forEach { strategy ->
            sb.appendLine("${strategy.command}\n")

            strategy.siteResults.forEach { site ->
                sb.appendLine("${site.site} - ${site.successCount}/${site.totalCount}")
            }

            sb.appendLine("\n${strategy.successCount}/${strategy.totalRequests}")
            sb.appendLine("-------------")
        }

        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("proxy_test_log", sb.toString())
        clipboard.setPrimaryClip(clip)

        Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }
}
