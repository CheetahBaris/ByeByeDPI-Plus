package io.github.romanvht.byedpi.activities

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.textview.MaterialTextView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.AdviceStats
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.EngineStats
import io.github.romanvht.byedpi.data.EngineStatsBridge
import io.github.romanvht.byedpi.data.GroupStats
import io.github.romanvht.byedpi.databinding.ActivityStatsBinding
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.ExportUtils
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class StatsActivity : BaseActivity() {

    companion object {
        private const val REFRESH_INTERVAL_MS = 1000L
    }

    private lateinit var binding: ActivityStatsBinding
    private val refreshMutex = Mutex()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var lastStats: EngineStats? = null
    private var lastDohStatus: String = ""
    private var lastNetworkLabel: String = ""
    private var lastAdvice: AdviceStats? = null
    private var lastGroups: List<GroupStats>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        binding = ActivityStatsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.stats_title)

        applyLocalizedStaticLabels()

        binding.btnRefresh.setOnClickListener {
            lifecycleScope.launch {
                refreshStats()
            }
        }

        // A5.3: экспорт отчёта файлом (FileProvider) вместо копирования в буфер.
        binding.btnExport.setOnClickListener {
            val report = buildReport()
            val file = ExportUtils.writeLog(this, "stats_report", report)
            ExportUtils.shareFile(this, getString(R.string.stats_title), file)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refreshStats()
                    delay(REFRESH_INTERVAL_MS)
                }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun applyLocalizedStaticLabels() {
        binding.btnRefresh.text = getString(R.string.stats_refresh)
        binding.tvNetworkProfileLabel.text = getString(R.string.stats_network_profile)
        binding.tvDohStatusLabel.text = getString(R.string.stats_doh_status)
        binding.tvConnectionsHeader.text = getString(R.string.stats_connections_header)
        binding.tvIpCacheLabel.text = getString(R.string.stats_ip_cache)
        binding.tvCachesHeader.text = getString(R.string.stats_caches_header)
        binding.tvHostCacheLabel.text = getString(R.string.stats_host_cache)
        binding.tvAutottlLabel.text = getString(R.string.stats_autottl_cache)
        binding.tvGroupsEmpty.text = getString(R.string.stats_groups_empty)
    }

    private suspend fun refreshStats() {
        if (!refreshMutex.tryLock()) return
        try {
            val fetchedStats = withContext(Dispatchers.IO) {
                try {
                    EngineStatsBridge.fetchStats?.invoke()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            val dohStatus = try {
                EngineStatsBridge.fetchDohStats?.invoke()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            } ?: getString(R.string.stats_doh_inactive)

            val networkBase = NetworkProfileUtils.getNetworkLabel(this)
            val networkLabel = if (NetworkProfileUtils.isEnabled(this)) {
                "$networkBase (${getString(R.string.stats_profile_auto)})"
            } else {
                networkBase
            }

            lastStats = fetchedStats
            lastDohStatus = dohStatus
            lastNetworkLabel = networkLabel

            renderStats(fetchedStats, networkLabel, dohStatus)
        } finally {
            refreshMutex.unlock()
        }
    }

    private fun renderStats(stats: EngineStats?, networkLabel: String, dohStatus: String) {
        val (serviceStatus, mode) = appStatus
        val isRunning = stats?.running ?: (serviceStatus == AppStatus.Running)

        val statusText = when {
            stats?.running == true -> "${getString(R.string.stats_running)} (${mode.name})"
            serviceStatus == AppStatus.Running -> "${getString(R.string.stats_running)} (${mode.name})"
            else -> getString(R.string.stats_stopped)
        }

        val dotColor = if (isRunning) {
            ContextCompat.getColor(this, R.color.green_active)
        } else {
            Color.parseColor("#9E9E9E")
        }
        binding.viewStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }

        binding.tvEngineStatus.text = statusText
        binding.tvEngineVersion.text = stats?.version?.takeIf { it.isNotBlank() } ?: "—"
        binding.tvNetworkProfile.text = networkLabel
        binding.tvDohStatus.text = dohStatus
        binding.tvLastUpdated.text =
            "${getString(R.string.stats_updated)}: ${timeFormat.format(Date())}"

        val effective = stats ?: EngineStats()
        binding.tvTotalTcp.text = effective.totalTcp.toString()
        binding.tvTotalUdp.text = effective.totalUdp.toString()
        binding.tvIpCacheCount.text = effective.ipCacheCount.toString()

        val entriesWord = getString(R.string.stats_entries)
        val hitsWord = getString(R.string.stats_hits)
        binding.tvHostCacheValue.text = "${effective.hostCacheCount} $entriesWord • ${effective.hostCacheHits} $hitsWord"
        binding.tvAutottlValue.text = "${effective.autoTtlCount} $entriesWord • ${effective.autoTtlHits} $hitsWord"

        val groupsTitle = getString(R.string.stats_groups_header)
        binding.tvGroupsHeader.text = "$groupsTitle (${effective.groups.size})"

        // Пропускаем перестроение view при 1 Гц, если данные не изменились
        // (removeAllViews + addView каждого виджета на каждый кадр).
        if (effective.advice != lastAdvice) {
            lastAdvice = effective.advice
            renderAdvice(effective.advice)
        }
        if (effective.groups != lastGroups) {
            lastGroups = effective.groups
            renderGroups(effective.groups)
        }
    }

    /**
     * Блок ADVICE (A5.1): пять счётчиков движка (только ненулевые) + расшифровка
     * простыми словами. Формулировки — из знаний PromptBuilder (ADVICE-секция).
     */
    private fun renderAdvice(advice: AdviceStats) {
        val parts = ArrayList<String>()
        if (advice.torst > 0) parts.add("torst=${advice.torst}")
        if (advice.tlsErr > 0) parts.add("tls_err=${advice.tlsErr}")
        if (advice.redirect > 0) parts.add("redirect=${advice.redirect}")
        if (advice.connect > 0) parts.add("connect=${advice.connect}")
        if (advice.ret > 0) parts.add("ret=${advice.ret}")
        binding.tvAdviceValue.text =
            if (parts.isEmpty()) getString(R.string.stats_advice_empty)
            else parts.joinToString("  ")

        val container = binding.adviceDecode
        container.removeAllViews()
        val secondaryColor = resolveThemeColor(android.R.attr.textColorSecondary, Color.DKGRAY)
        val decodeStrings = listOf(
            advice.torst to R.string.stats_advice_decode_torst,
            advice.tlsErr to R.string.stats_advice_decode_tls,
            advice.redirect to R.string.stats_advice_decode_redirect,
            advice.connect to R.string.stats_advice_decode_connect,
            advice.ret to R.string.stats_advice_decode_ret
        )
        for ((count, res) in decodeStrings) {
            if (count <= 0) continue
            container.addView(MaterialTextView(this).apply {
                text = getString(res)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(secondaryColor)
                setPadding(0, dp(2), 0, dp(2))
            })
        }
    }

    private fun renderGroups(groups: List<GroupStats>) {
        val container = binding.groupsContainer
        container.removeAllViews()

        if (groups.isEmpty()) {
            binding.tvGroupsEmpty.visibility = View.VISIBLE
            return
        }
        binding.tvGroupsEmpty.visibility = View.GONE

        val primaryTextColor = resolveThemeColor(android.R.attr.textColorPrimary, Color.BLACK)
        val secondaryTextColor = resolveThemeColor(android.R.attr.textColorSecondary, Color.DKGRAY)
        val accentColor = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
        val greenColor = ContextCompat.getColor(this, R.color.green_active)
        val amberColor = Color.parseColor("#F59E0B")
        val redColor = Color.parseColor("#EF4444")

        val groupWord = getString(R.string.stats_group)
        val callsWord = getString(R.string.stats_calls)
        val failsWord = getString(R.string.stats_fails)
        val successWord = getString(R.string.stats_success)
        val priWord = getString(R.string.stats_priority)

        groups.forEachIndexed { index, group ->
            if (index > 0) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(1),
                    ).apply {
                        topMargin = dp(8)
                        bottomMargin = dp(8)
                    }
                    setBackgroundColor(Color.argb(32, 128, 128, 128))
                }
                container.addView(divider)
            }

            val rowRoot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            val titleBuilder = StringBuilder("$groupWord #${group.id}")
            if (group.comment.isNotBlank()) {
                titleBuilder.append(" — ").append(group.comment.trim())
            }
            val titleView = MaterialTextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                text = titleBuilder.toString()
                setTextColor(primaryTextColor)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            }

            val priView = MaterialTextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                text = "$priWord ${group.pri}"
                setTextColor(accentColor)
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }

            headerRow.addView(titleView)
            headerRow.addView(priView)
            rowRoot.addView(headerRow)

            val rate = group.successRatePercent
            val metricsView = MaterialTextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(4)
                }
                text = "$callsWord: ${group.calls}  •  $failsWord: ${group.fails}  •  $successWord: $rate%"
                setTextColor(secondaryTextColor)
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            rowRoot.addView(metricsView)

            val barColor = when {
                group.calls <= 0 -> accentColor
                rate >= 80 -> greenColor
                rate >= 40 -> amberColor
                else -> redColor
            }
            val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(6),
                ).apply {
                    topMargin = dp(4)
                }
                max = 100
                progress = if (group.calls <= 0) 0 else rate
                progressTintList = ColorStateList.valueOf(barColor)
            }
            rowRoot.addView(progressBar)

            container.addView(rowRoot)
        }
    }

    private fun buildReport(): String {
        val stats = lastStats
        val (serviceStatus, mode) = appStatus
        val running = stats?.running ?: (serviceStatus == AppStatus.Running)
        return buildString {
            appendLine("=== ByeByeDPI+ Live Engine Stats ===")
            appendLine("Status: ${if (running) "Running (${mode.name})" else "Stopped"}")
            appendLine("Version: ${stats?.version?.ifBlank { "unknown" } ?: "unavailable"}")
            appendLine("Network Profile: ${lastNetworkLabel.ifBlank { NetworkProfileUtils.getNetworkLabel(this@StatsActivity) }}")
            appendLine("DoH Resolver: ${lastDohStatus.ifBlank { "System / Inactive" }}")
            if (stats != null) {
                appendLine("Connections: TCP=${stats.totalTcp}, UDP=${stats.totalUdp}")
                appendLine("IP Cache: ${stats.ipCacheCount} entries")
                appendLine("Host Autolearn Cache: ${stats.hostCacheCount} entries, ${stats.hostCacheHits} hits")
                appendLine("Auto-TTL Cache: ${stats.autoTtlCount} entries, ${stats.autoTtlHits} hits")
                val advice = stats.advice
                val adviceParts = ArrayList<String>()
                if (advice.torst > 0) adviceParts.add("torst=${advice.torst}")
                if (advice.tlsErr > 0) adviceParts.add("tls_err=${advice.tlsErr}")
                if (advice.redirect > 0) adviceParts.add("redirect=${advice.redirect}")
                if (advice.connect > 0) adviceParts.add("connect=${advice.connect}")
                if (advice.ret > 0) adviceParts.add("ret=${advice.ret}")
                appendLine("ADVICE: ${if (adviceParts.isEmpty()) "all counters zero" else adviceParts.joinToString(" ")}")
                appendLine("Groups (${stats.groups.size}):")
                for (g in stats.groups) {
                    val label = if (g.comment.isNotBlank()) " (${g.comment})" else ""
                    appendLine(
                        "  #${g.id}$label: calls=${g.calls}, fails=${g.fails}, success=${g.successRatePercent}%, pri=${g.pri}"
                    )
                }
            } else {
                appendLine("Live engine metrics unavailable.")
            }
        }.trimEnd()
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val typedValue = TypedValue()
        return if (theme.resolveAttribute(attr, typedValue, true)) {
            if (typedValue.resourceId != 0) {
                ContextCompat.getColor(this, typedValue.resourceId)
            } else {
                typedValue.data
            }
        } else {
            fallback
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()
}
