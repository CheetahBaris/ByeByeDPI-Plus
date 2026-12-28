package io.github.romanvht.byedpi.fragments

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.*
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.TestActivity
import io.github.romanvht.byedpi.core.LocalDohServer
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.PrivateDnsState
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

class MainSettingsFragment : PreferenceFragmentCompat() {
    companion object {
        private val TAG: String = MainSettingsFragment::class.java.simpleName
    }

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            updatePreferences()
        }

    private var flowsealUpdateJob: Job? = null
    private var flowsealProgressDialog: AlertDialog? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var cardDecoration: GroupedPreferenceCardDecoration? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.main_settings, rootKey)

        setEditTextPreferenceListener("byedpi_proxy_ip") { checkIp(it) }
        setEditTestPreferenceListenerPort("byedpi_proxy_port")
        setEditTextPreferenceListener("dns_ip") { it.isBlank() || checkNotLocalIp(it) }
        setEditTextPreferenceListener("doh_custom_url") { value ->
            val trimmed = value.trim()
            if (trimmed.isEmpty()) true
            else runCatching {
                val uri = URI(trimmed)
                uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
            }.getOrDefault(false)
        }
        setEditTextPreferenceListener("doh_ai_custom_dns") { value ->
            val trimmed = value.trim()
            trimmed.isEmpty() || LocalDohServer.parseCustomAiEndpoint(trimmed) != null
        }

        findPreferenceNotNull<ListPreference>("language")
            .setOnPreferenceChangeListener { _, newValue ->
                SettingsUtils.setLang(newValue as String)
                true
            }

        findPreferenceNotNull<Preference>("proxy_test")
            .setOnPreferenceClickListener {
                val intent = Intent(context, TestActivity::class.java)
                startActivity(intent)
                true
            }

        findPreferenceNotNull<Preference>("update_flowseal")
            .setOnPreferenceClickListener {
                startFlowsealUpdate()
                true
            }

        findPreferenceNotNull<Preference>("check_updates")
            .setOnPreferenceClickListener {
                val activity = requireActivity() as ComponentActivity
                val prefs = requireContext().getPreferences()
                viewLifecycleOwner.lifecycleScope.launch {
                    UpdateDialogs.checkManually(activity, prefs)
                }
                true
            }

        findPreferenceNotNull<Preference>("battery_optimization")
            .setOnPreferenceClickListener {
                PermissionUtils.requestBatteryOptimization(requireContext())
                true
            }

        findPreferenceNotNull<Preference>("storage_access")
            .setOnPreferenceClickListener {
                PermissionUtils.requestStorageAccess(this)
                true
            }

        configureExternalLinks()

        findPreferenceNotNull<Preference>("open_source_licenses")
            .setOnPreferenceClickListener {
                showLicensesDialog()
                true
            }

        findPreferenceNotNull<Preference>("dns_ip_picker")
            .setOnPreferenceClickListener {
                if (PrivateDnsUtils.getState(requireContext()) is PrivateDnsState.Configured) {
                    updatePreferences()
                    PrivateDnsUtils.openSettings(requireContext())
                } else {
                    showDnsDialog()
                }
                true
            }

        findPreferenceNotNull<Preference>("private_dns")
            .setOnPreferenceClickListener {
                PrivateDnsUtils.openSettings(requireContext())
                true
            }

        findPreferenceNotNull<Preference>("version").summary = BuildConfig.VERSION_NAME
        findPreferenceNotNull<Preference>("byedpi_version").summary = "0.17.6-max (97bdf6b) + hev 2.20.0"

        updatePreferences()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null)
        setDividerHeight(0)

        val density = resources.displayMetrics.density
        listView.apply {
            clipToPadding = false
            setPadding(0, (4 * density).toInt(), 0, (24 * density).toInt())
            cardDecoration?.let { removeItemDecoration(it) }
            val decoration = GroupedPreferenceCardDecoration(this@MainSettingsFragment)
            cardDecoration = decoration
            addItemDecoration(decoration)
        }
    }

    override fun onDestroyView() {
        flowsealUpdateJob?.cancel()
        flowsealUpdateJob = null
        mainHandler.removeCallbacksAndMessages(null)
        try {
            flowsealProgressDialog?.dismiss()
        } catch (_: Exception) {
        }
        flowsealProgressDialog = null
        cardDecoration = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        sharedPreferences?.registerOnSharedPreferenceChangeListener(preferenceListener)
        updatePreferences()
    }

    override fun onPause() {
        super.onPause()
        sharedPreferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
    }

    private fun configureExternalLinks() {
        val donatePref = findPreferenceNotNull<Preference>("donate")
        val cloudTipsUrl = AppLinks.CLOUDTIPS_URL.trim()
        donatePref.isVisible = cloudTipsUrl.isNotEmpty()
        donatePref.setOnPreferenceClickListener {
            if (cloudTipsUrl.isNotEmpty()) {
                showDonateDialog(cloudTipsUrl)
            }
            true
        }

        val telegramChannelPref = findPreferenceNotNull<Preference>("telegram_channel")
        val telegramChannelUrl = AppLinks.TELEGRAM_CHANNEL_URL.trim()
        telegramChannelPref.isVisible = telegramChannelUrl.isNotEmpty()
        telegramChannelPref.setOnPreferenceClickListener {
            if (telegramChannelUrl.isNotEmpty()) {
                openUrl(telegramChannelUrl)
            }
            true
        }

        val telegramPref = findPreferenceNotNull<Preference>("telegram_group")
        val telegramUrl = AppLinks.TELEGRAM_URL.trim()
        telegramPref.isVisible = telegramUrl.isNotEmpty()
        telegramPref.setOnPreferenceClickListener {
            if (telegramUrl.isNotEmpty()) {
                openUrl(telegramUrl)
            }
            true
        }

        val sourceCodePref = findPreferenceNotNull<Preference>("source_code")
        val sourceUrl = AppLinks.SOURCE_CODE_URL.trim()
        sourceCodePref.isVisible = sourceUrl.isNotEmpty()
        sourceCodePref.setOnPreferenceClickListener {
            if (sourceUrl.isNotEmpty()) {
                openUrl(sourceUrl)
            }
            true
        }
    }

    private fun updatePreferences() {
        val cmdEnable = findPreferenceNotNull<SwitchPreference>("byedpi_enable_cmd_settings").isChecked
        val mode = findPreferenceNotNull<ListPreference>("byedpi_mode").value.let { Mode.fromString(it) }
        val dns = findPreferenceNotNull<Preference>("dns_ip_picker")
        val dnsEdit = findPreferenceNotNull<EditTextPreference>("dns_ip")
        val dohEnabled = findPreferenceNotNull<SwitchPreference>("doh_enabled")
        val dohProvider = findPreferenceNotNull<ListPreference>("doh_provider")
        val dohCustomUrl = findPreferenceNotNull<EditTextPreference>("doh_custom_url")
        val dohAiSplit = findPreferenceNotNull<SwitchPreference>("doh_ai_split")
        val dohAiCustomDns = findPreferenceNotNull<EditTextPreference>("doh_ai_custom_dns")
        val privateDns = findPreferenceNotNull<Preference>("private_dns")
        val privateDnsState = PrivateDnsUtils.getState(requireContext())
        val ipv6 = findPreferenceNotNull<SwitchPreference>("ipv6_enable")

        val categoryDns = findPreferenceNotNull<PreferenceCategory>("category_dns")
        val categoryApps = findPreferenceNotNull<PreferenceCategory>("category_apps")
        findPreference<Preference>("tg_ws_settings")?.isVisible =
            io.github.romanvht.byedpi.tgws.TgWsController.isAvailable()

        val applistType = findPreferenceNotNull<ListPreference>("applist_type")
        val selectedApps = findPreferenceNotNull<Preference>("selected_apps")
        val bypassRuApps = findPreferenceNotNull<SwitchPreference>("bypass_ru_apps")
        val batteryOptimization = findPreferenceNotNull<Preference>("battery_optimization")
        val storageAccess = findPreferenceNotNull<Preference>("storage_access")

        val uiSettings = findPreferenceNotNull<Preference>("byedpi_ui_settings")
        val cmdSettings = findPreferenceNotNull<Preference>("byedpi_cmd_settings")
        val proxyTest = findPreferenceNotNull<Preference>("proxy_test")
        val proxyIp = findPreferenceNotNull<EditTextPreference>("byedpi_proxy_ip")
        val proxyPort = findPreferenceNotNull<EditTextPreference>("byedpi_proxy_port")

        val showLocalProxy = if (cmdEnable) {
            val (cmdIp, cmdPort) = requireContext().checkIpAndPortInCmd()
            cmdIp == null && cmdPort == null
        } else {
            true
        }
        proxyIp.isVisible = showLocalProxy
        proxyPort.isVisible = showLocalProxy

        uiSettings.isVisible = !cmdEnable
        uiSettings.isEnabled = !cmdEnable
        cmdSettings.isVisible = cmdEnable
        cmdSettings.isEnabled = cmdEnable
        proxyTest.isVisible = cmdEnable
        proxyTest.isEnabled = cmdEnable

        dns.summary = dnsSummary()
        dnsEdit.isVisible = false
        privateDns.summary = (privateDnsState as? PrivateDnsState.Configured)?.hostname
        privateDns.isVisible = mode == Mode.VPN && privateDnsState is PrivateDnsState.Configured

        when (mode) {
            Mode.VPN -> {
                categoryDns.isVisible = true
                categoryApps.isVisible = true

                val noPrivateDns = privateDnsState !is PrivateDnsState.Configured
                dohEnabled.isVisible = noPrivateDns
                val dohActive = noPrivateDns && dohEnabled.isChecked
                dns.isVisible = noPrivateDns && !dohActive
                dohProvider.isVisible = dohActive
                dohCustomUrl.isVisible = dohActive && dohProvider.value == "custom"
                dohAiSplit.isVisible = dohActive
                dohAiCustomDns.isVisible = dohActive && dohAiSplit.isChecked
                dohAiCustomDns.summary = dohAiCustomDns.text?.trim()?.takeIf { it.isNotEmpty() }
                    ?: getString(R.string.doh_ai_custom_dns_summary_default)
                ipv6.isVisible = true

                when (applistType.value) {
                    "disable" -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = false
                        bypassRuApps.isVisible = true
                    }
                    "blacklist" -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = true
                        bypassRuApps.isVisible = true
                    }
                    "whitelist" -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = true
                        bypassRuApps.isVisible = false
                    }
                    else -> {
                        applistType.isVisible = true
                        selectedApps.isVisible = false
                        bypassRuApps.isVisible = true
                        Log.w(TAG, "Unexpected applistType value: ${applistType.value}")
                    }
                }
            }

            Mode.Proxy -> {
                categoryDns.isVisible = false
                categoryApps.isVisible = false
                dns.isVisible = false
                dohEnabled.isVisible = false
                dohProvider.isVisible = false
                dohCustomUrl.isVisible = false
                dohAiSplit.isVisible = false
                dohAiCustomDns.isVisible = false
                ipv6.isVisible = false
                applistType.isVisible = false
                selectedApps.isVisible = false
                bypassRuApps.isVisible = false
            }
        }

        if (PermissionUtils.isBatteryOptimizationDisabled(requireContext())) {
            batteryOptimization.summary = getString(R.string.battery_optimization_disabled_summary)
        } else {
            batteryOptimization.summary = getString(R.string.battery_optimization_summary)
        }

        if (PermissionUtils.hasStorageAccess(requireContext())) {
            storageAccess.summary = getString(R.string.storage_access_allowed_summary)
        } else {
            storageAccess.summary = getString(R.string.storage_access_summary)
        }

        view?.post {
            if (isAdded && view != null) {
                listView?.invalidateItemDecorations()
            }
        }
    }

    private val dnsPresets: List<Pair<String, String>>
        get() = listOf(
            "" to getString(R.string.dns_system),
            "8.8.8.8" to getString(R.string.dns_google),
            "1.1.1.1" to getString(R.string.dns_cloudflare),
            "9.9.9.9" to getString(R.string.dns_quad9),
            "77.88.8.8" to getString(R.string.dns_yandex),
        )

    private fun dnsSummary(): String {
        val ip = sharedPreferences?.getStringNotNull("dns_ip", "1.1.1.1") ?: "1.1.1.1"
        val preset = dnsPresets.firstOrNull { it.first == ip } ?: return ip
        return if (preset.first.isBlank()) preset.second else "${preset.second} ($ip)"
    }

    private fun showDnsDialog() {
        val context = requireContext()
        val presets = dnsPresets

        val items = (presets.map { it.second } + getString(R.string.dns_custom)).toTypedArray()
        val dnsPref = findPreferenceNotNull<EditTextPreference>("dns_ip")

        AlertDialog.Builder(context)
            .setTitle(getString(R.string.dbs_ip_setting))
            .setItems(items) { _, which ->
                if (which < presets.size) {
                    sharedPreferences?.edit { putString("dns_ip", presets[which].first) }
                } else {
                    onDisplayPreferenceDialog(dnsPref)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDonateDialog(cloudTipsUrl: String) {
        val context = requireContext()
        AlertDialog.Builder(context)
            .setTitle(R.string.donate)
            .setMessage("${getString(R.string.donate_message)}\n\n${getString(R.string.donate_thanks)}")
            .setPositiveButton(R.string.donate_cloudtips) { _, _ ->
                openUrl(cloudTipsUrl)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLicensesDialog() {
        val context = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val textView = TextView(context).apply {
            text = getString(R.string.open_source_licenses_text)
            setPadding(pad, pad / 2, pad, pad / 2)
            textSize = 13f
            setTextIsSelectable(true)
        }
        val scrollView = ScrollView(context).apply {
            addView(textView)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.open_source_licenses)
            .setView(scrollView)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openUrl(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
            startActivity(intent)
        }
    }

    private fun startFlowsealUpdate() {
        if (flowsealUpdateJob?.isActive == true) return
        val context = requireContext()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val statusText = TextView(context).apply {
            text = getString(R.string.update_flowseal_summary)
            setPadding(0, pad / 2, 0, 0)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            addView(progressBar)
            addView(statusText)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.update_flowseal_title)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                flowsealUpdateJob?.cancel()
            }
            .show()
        flowsealProgressDialog = dialog

        val appCtx = context.applicationContext
        val (runningStatus, _) = appStatus
        val (proxyIp, proxyPortStr) = appCtx.getProxyIpAndPort()
        val useProxy = runningStatus == AppStatus.Running
        val normalizedProxyIp = when (proxyIp) {
            "0.0.0.0" -> "127.0.0.1"
            "::", "[::]" -> "::1"
            else -> proxyIp.removeSurrounding("[", "]")
        }

        flowsealUpdateJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = FlowsealUpdater.update(
                    context = appCtx,
                    proxyHost = if (useProxy) normalizedProxyIp else null,
                    proxyPort = if (useProxy) proxyPortStr.toIntOrNull() else null,
                    preferDirect = !useProxy,
                    onProgress = { completed, total, label ->
                        mainHandler.post {
                            if (!isAdded || view == null) return@post
                            progressBar.max = total.coerceAtLeast(1)
                            progressBar.progress = completed.coerceIn(0, progressBar.max)
                            statusText.text = getString(R.string.update_flowseal_progress, completed, total, label)
                        }
                    },
                )
                withContext(Dispatchers.Main) {
                    try {
                        if (dialog.isShowing) dialog.dismiss()
                    } catch (_: Exception) {
                    }
                    if (flowsealProgressDialog === dialog) flowsealProgressDialog = null
                    if (!isAdded || view == null) return@withContext
                    val message = if (result.success) {
                        getString(
                            R.string.update_flowseal_success,
                            result.googleDomains,
                            result.generalDomains,
                            result.blobsUpdated,
                        )
                    } else {
                        getString(R.string.update_flowseal_failed, result.error ?: "Unknown error")
                    }
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.update_flowseal_title)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } catch (_: CancellationException) {
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (_: Exception) {
                }
                if (flowsealProgressDialog === dialog) flowsealProgressDialog = null
            } catch (e: Exception) {
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (_: Exception) {
                }
                if (flowsealProgressDialog === dialog) flowsealProgressDialog = null
                if (isAdded && view != null) {
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.update_flowseal_title)
                        .setMessage(getString(R.string.update_flowseal_failed, e.message ?: "Error"))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } finally {
                flowsealUpdateJob = null
            }
        }
    }

    /**
     * Renders each PreferenceCategory's children inside a clean rounded Material 3 card
     * with subtle 1dp outline and inset row dividers, using only public RecyclerView APIs.
     */
    private class GroupedPreferenceCardDecoration(
        private val fragment: PreferenceFragmentCompat,
    ) : RecyclerView.ItemDecoration() {

        private val density = fragment.resources.displayMetrics.density
        private val sideMargin = (16 * density).toInt()
        private val cardRadius = 16f * density
        private val strokeWidth = 1f * density
        private val dividerInset = 16f * density
        private val categoryTopGap = (10 * density).toInt()
        private val groupBottomGap = (6 * density).toInt()

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = this@GroupedPreferenceCardDecoration.strokeWidth
        }
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = this@GroupedPreferenceCardDecoration.strokeWidth
        }
        private val rect = RectF()

        private data class LayoutSnapshot(
            val isCategory: BooleanArray,
            val groupStart: IntArray,
            val groupEnd: IntArray,
        )

        private fun buildSnapshot(): LayoutSnapshot {
            val screen = fragment.preferenceScreen ?: return LayoutSnapshot(
                BooleanArray(0), IntArray(0), IntArray(0)
            )
            val flat = ArrayList<Preference>(40)
            fun collect(group: PreferenceGroup) {
                for (i in 0 until group.preferenceCount) {
                    val pref = group.getPreference(i)
                    if (!pref.isVisible) continue
                    flat.add(pref)
                    if (pref is PreferenceCategory) {
                        collect(pref)
                    }
                }
            }
            collect(screen)

            val n = flat.size
            val isCategory = BooleanArray(n) { flat[it] is PreferenceCategory }
            val groupStart = IntArray(n) { -1 }
            val groupEnd = IntArray(n) { -1 }

            var i = 0
            while (i < n) {
                if (isCategory[i]) {
                    i++
                    continue
                }
                val start = i
                while (i < n && !isCategory[i]) i++
                val end = i - 1
                for (k in start..end) {
                    groupStart[k] = start
                    groupEnd[k] = end
                }
            }
            return LayoutSnapshot(isCategory, groupStart, groupEnd)
        }

        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION) return
            val snap = buildSnapshot()
            if (pos >= snap.isCategory.size) return

            if (snap.isCategory[pos]) {
                outRect.set(
                    sideMargin,
                    if (pos == 0) 0 else categoryTopGap,
                    sideMargin,
                    0,
                )
            } else {
                val isLast = pos == snap.groupEnd[pos]
                outRect.set(
                    sideMargin,
                    0,
                    sideMargin,
                    if (isLast) groupBottomGap else 0,
                )
            }
        }

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val snap = buildSnapshot()
            if (snap.isCategory.isEmpty()) return

            val cardStyle = AppearanceUtils.read(parent.context.getPreferences()).cardStyle
            val cardColor = MaterialColors.getColor(
                parent,
                if (cardStyle == CardStyle.TONAL) R.attr.appCardTonalBg else R.attr.appCardBg,
                ContextCompat.getColor(
                    parent.context,
                    if (cardStyle == CardStyle.TONAL) R.color.m3_dark_card_tonal else R.color.m3_dark_card,
                ),
            )
            val strokeColor = MaterialColors.getColor(
                parent,
                R.attr.appCardStroke,
                ContextCompat.getColor(parent.context, R.color.m3_dark_stroke),
            )
            fillPaint.color = cardColor
            strokePaint.color = strokeColor
            dividerPaint.color = strokeColor
            val drawOutline = cardStyle == CardStyle.OUTLINED

            val left = sideMargin.toFloat()
            val right = (parent.width - sideMargin).toFloat()
            if (right <= left) return

            // Collect visible child ranges per card group (identified by groupStart)
            var currentGroupStart = -1
            var currentGroupEnd = -1
            var firstVisiblePos = -1
            var lastVisiblePos = -1
            var firstChildTop = 0f
            var lastChildBottom = 0f
            val dividerYs = ArrayList<Float>(12)

            fun flushGroup() {
                if (currentGroupStart < 0) return
                val top = if (firstVisiblePos == currentGroupStart) {
                    firstChildTop
                } else {
                    -cardRadius * 2f
                }
                val bottom = if (lastVisiblePos == currentGroupEnd) {
                    lastChildBottom
                } else {
                    parent.height + cardRadius * 2f
                }
                val halfStroke = strokeWidth / 2f
                rect.set(left + halfStroke, top + halfStroke, right - halfStroke, bottom - halfStroke)
                c.drawRoundRect(rect, cardRadius, cardRadius, fillPaint)
                if (drawOutline) {
                    c.drawRoundRect(rect, cardRadius, cardRadius, strokePaint)
                }

                for (y in dividerYs) {
                    c.drawLine(left + dividerInset, y, right - dividerInset, y, dividerPaint)
                }

                currentGroupStart = -1
                currentGroupEnd = -1
                firstVisiblePos = -1
                lastVisiblePos = -1
                dividerYs.clear()
            }

            for (idx in 0 until parent.childCount) {
                val child = parent.getChildAt(idx)
                val pos = parent.getChildAdapterPosition(child)
                if (pos == RecyclerView.NO_POSITION || pos >= snap.isCategory.size) {
                    flushGroup()
                    continue
                }
                if (snap.isCategory[pos]) {
                    flushGroup()
                    continue
                }
                val gStart = snap.groupStart[pos]
                val gEnd = snap.groupEnd[pos]
                if (gStart != currentGroupStart) {
                    flushGroup()
                    currentGroupStart = gStart
                    currentGroupEnd = gEnd
                    firstVisiblePos = pos
                    firstChildTop = child.top.toFloat() + child.translationY
                }
                if (pos > gStart) {
                    dividerYs.add(child.top.toFloat() + child.translationY)
                }
                lastVisiblePos = pos
                lastChildBottom = child.bottom.toFloat() + child.translationY
            }
            flushGroup()
        }
    }
}
