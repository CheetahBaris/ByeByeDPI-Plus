package io.github.romanvht.byedpi.activities

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.widget.doAfterTextChanged
import androidx.preference.PreferenceManager
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.lab.LabConfig
import io.github.romanvht.byedpi.lab.LabJournal
import io.github.romanvht.byedpi.lab.LabNetwork
import io.github.romanvht.byedpi.lab.LabNotifications
import io.github.romanvht.byedpi.lab.LabProgress
import io.github.romanvht.byedpi.lab.LabResult
import io.github.romanvht.byedpi.lab.LabRunner
import io.github.romanvht.byedpi.lab.LabStore
import io.github.romanvht.byedpi.lab.LabVerdicts
import io.github.romanvht.byedpi.lab.LlmClient
import io.github.romanvht.byedpi.lab.LlmDiscovery
import io.github.romanvht.byedpi.lab.LlmParams
import io.github.romanvht.byedpi.lab.NetTarget
import io.github.romanvht.byedpi.lab.PromptBuilder
import io.github.romanvht.byedpi.lab.ScanMode
import io.github.romanvht.byedpi.lab.SeedLoader
import io.github.romanvht.byedpi.lab.Verdict
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.ClipboardUtils
import io.github.romanvht.byedpi.utility.ExportUtils
import io.github.romanvht.byedpi.utility.HistoryUtils
import io.github.romanvht.byedpi.utility.NetworkProfileUtils
import io.github.romanvht.byedpi.utility.PermissionUtils
import io.github.romanvht.byedpi.utility.SmartStrategySynthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * GUI лаборатории AI-подбора.
 *
 * Экран построен на layout-ресурсе [R.layout.activity_lab] и компонентах Material,
 * поэтому выглядит так же, как остальные экраны приложения. Логика подбора
 * осталась в [LabRunner], здесь только настройки, прогресс и отчёты.
 */
class LabActivity : BaseActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    private val prefs by lazy { getSharedPreferences("lab", MODE_PRIVATE) }

    // Подключение
    private lateinit var baseUrl: EditText
    private lateinit var apiKey: EditText
    private lateinit var modelSpinner: Spinner
    private lateinit var connStatus: TextView
    private lateinit var routeHint: TextView

    // Параметры
    private lateinit var rounds: EditText
    private lateinit var repeats: EditText
    private lateinit var timeout: EditText
    private lateinit var candidates: EditText
    private lateinit var patience: EditText
    private lateinit var concurrency: EditText
    private lateinit var maxTokens: EditText
    private lateinit var contextTokens: EditText
    private lateinit var llmTimeout: EditText
    private lateinit var autoApply: CheckBox
    private lateinit var reuseBaseline: CheckBox
    private lateinit var useKnowledge: CheckBox
    private lateinit var knowledgeBase: EditText
    private lateinit var useSystemPrompt: CheckBox
    private lateinit var systemPromptInput: EditText
    private lateinit var systemPromptExpandBtn: Button
    private lateinit var systemPromptResetBtn: Button
    private lateinit var useSession: CheckBox
    private lateinit var detailedAnalysis: CheckBox
    private lateinit var useMemory: CheckBox
    private lateinit var memoryView: EditText
    private lateinit var memoryExpandBtn: Button
    private lateinit var promptBudget: TextView
    private lateinit var sitesExpandBtn: Button
    private lateinit var strategiesExpandBtn: Button
    private lateinit var kbExpandBtn: Button
    private lateinit var kbResetBtn: Button

    // Необязательные параметры OpenAI API
    private lateinit var paramTemperatureCb: CheckBox
    private lateinit var paramTemperature: EditText
    private lateinit var paramTopPCb: CheckBox
    private lateinit var paramTopP: EditText
    private lateinit var paramPresenceCb: CheckBox
    private lateinit var paramPresence: EditText
    private lateinit var paramFrequencyCb: CheckBox
    private lateinit var paramFrequency: EditText
    private lateinit var paramSeedCb: CheckBox
    private lateinit var paramSeed: EditText
    private lateinit var paramReasoningCb: CheckBox
    private lateinit var paramReasoning: Spinner
    private lateinit var paramServiceTierCb: CheckBox
    private lateinit var paramServiceTier: Spinner
    private lateinit var paramStopCb: CheckBox
    private lateinit var paramStop: EditText
    private lateinit var paramUserCb: CheckBox
    private lateinit var paramUser: EditText
    private lateinit var paramResponseJson: CheckBox
    private lateinit var paramStream: CheckBox

    // Сеть
    private lateinit var scanModeSpinner: Spinner
    private lateinit var llmNetSpinner: Spinner
    private lateinit var testNetSpinner: Spinner
    private lateinit var bringUpBox: CheckBox
    private lateinit var netSummary: TextView

    // Сайты и стратегии
    private lateinit var pickSitesBtn: Button
    private lateinit var sitesSummary: TextView
    private lateinit var useOwnSites: CheckBox
    private lateinit var useBaseStrategies: CheckBox
    private lateinit var useOwnStrategies: CheckBox
    private lateinit var sites: EditText
    private lateinit var strategies: EditText

    // Прогресс/лог
    private lateinit var status: TextView
    private lateinit var bestView: TextView
    private lateinit var progressBar: ProgressBar

    // Навигация/журнал/итоги
    private lateinit var tabs: TabLayout
    private lateinit var pageHome: LinearLayout
    private lateinit var pageResults: ScrollView
    private lateinit var settingsScroll: ScrollView
    private lateinit var journal: LabJournal
    private lateinit var resultBest: TextView
    private lateinit var resultMeta: TextView
    private var currentPage = 0

    // Кнопки
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var scanBtn: Button
    private lateinit var checkBtn: Button

    private val modelIds = ArrayList<String>()
    private val modelAdapter by lazy {
        ArrayAdapter<String>(this, R.layout.lab_spinner_item).apply {
            setDropDownViewResource(R.layout.lab_spinner_dropdown_item)
            add("auto — модель по умолчанию")
        }
    }

    private var presets: List<Pair<String, String>> = emptyList()
    private val selectedPresets = LinkedHashSet<String>()
    private val runLog = StringBuilder()
    private var savedSitesSnapshot: String? = null

    // Состояние для уведомления и бюджет промпта
    private var startedAt = 0L
    private var lastCfg: LabConfig? = null

    /** Прогресс-строка (A4.4): тикер обновляет время каждую секунду. */
    private var runActive = false
    private var progressBase: String? = null
    private var tickerJob: Job? = null

    /** A6.3: runner текущего прогона — для сброса circuit-breaker'а LLM. */
    private var runner: LabRunner? = null

    /** A6.3: баннер «модель отключена после ошибок» (A6.3). */
    private lateinit var llmBanner: View
    private lateinit var llmBannerText: TextView
    private lateinit var llmBannerReset: Button
    private var lastBestStrategy = ""
    private var lastBestScore = 0.0
    private var budgetColor = 0

    /** A10-1: число токенов схемы ответа — зависит от режима анализа
     *  (компактная/полная), поэтому считаем на лету, а не кэшируем. */
    private val formatTokens: Int
        get() = PromptBuilder.estimateTokens(
            PromptBuilder.responseFormat(::detailedAnalysis.isInitialized && detailedAnalysis.isChecked)
        )

    companion object {
        private const val REQUEST_NOTIFICATIONS = 1201
    }

    private val scanOptions = listOf(
        ScanMode.LOCAL to "Локально (адрес из поля)",
        ScanMode.BOTH to "Wi-Fi + USB-кабель",
        ScanMode.WIFI to "Только Wi-Fi",
        ScanMode.USB to "Только USB-кабель"
    )
    private val llmOptions = listOf(
        NetTarget.AUTO to "Авто (системная сеть)",
        NetTarget.USB to "USB / локально (127.0.0.1)",
        NetTarget.WIFI to "Wi-Fi (локальная сеть)",
        NetTarget.CELLULAR to "Мобильная сеть",
        NetTarget.ETHERNET to "Ethernet / USB-модем",
        NetTarget.SYSTEM to "Системная"
    )
    private val testOptions = listOf(
        NetTarget.SYSTEM to "Системная (как обычно)",
        NetTarget.WIFI to "Wi-Fi",
        NetTarget.CELLULAR to "Мобильная сеть",
        NetTarget.ETHERNET to "Ethernet / USB-модем"
    )
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(R.layout.activity_lab)
        bindViews()
        setupToolbar()
        supportActionBar?.title = getString(R.string.ai_lab)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        findViewById<MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        presets = loadPresetList()
        modelSpinner.adapter = modelAdapter
        loadPrefs()
        refreshBest()
        wireActions()
        updatePromptBudget()
        updateSitesSummary()
        updateStartEnabled()
        updateParamEnabled()
        LabNotifications.ensureChannel(applicationContext)
        // Зависшее ongoing-уведомление («подбор идёт…») после убийства
        // процесса при ANR: подбора нет — убираем, чтобы не пугать.
        if (job?.isActive != true) {
            LabNotifications.cancel(applicationContext)
        }

        if (intent?.action == LabNotifications.ACTION_STOP && job?.isActive == true) {
            stop()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == LabNotifications.ACTION_STOP && job?.isActive == true) {
            stop()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** Вкладки: Подбор / Настройки / Итоги, с плавной сменой страниц. */
    private fun setupTabs() {
        tabs = findViewById(R.id.labTabs)
        tabs.addTab(tabs.newTab().setText("Подбор"))
        tabs.addTab(tabs.newTab().setText("Настройки"))
        tabs.addTab(tabs.newTab().setText("Итоги"))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showPage(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    private fun showPage(page: Int) {
        currentPage = page
        val pages = listOf(pageHome, settingsScroll, pageResults)
        pages.forEachIndexed { i, v ->
            if (i == page) {
                if (v.visibility != View.VISIBLE) {
                    v.visibility = View.VISIBLE
                    v.alpha = 0f
                    v.translationY = dp(8).toFloat()
                    v.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(180)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
            } else {
                v.animate().cancel()
                v.alpha = 1f
                v.translationY = 0f
                v.visibility = View.GONE
            }
        }
    }

    // ------------------------------------------------------------------- UI

    private fun bindViews() {
        status = findViewById(R.id.labStatus)
        bestView = findViewById(R.id.labBest)
        progressBar = findViewById(R.id.labProgress)
        llmBanner = findViewById(R.id.llmBanner)
        llmBannerText = findViewById(R.id.llmBannerText)
        llmBannerReset = findViewById(R.id.llmBannerReset)
        llmBannerReset.setOnClickListener { resetLlmBanner() }
        settingsScroll = findViewById(R.id.labScroll)
        pageHome = findViewById(R.id.labPageHome)
        pageResults = findViewById(R.id.labPageResults)
        resultBest = findViewById(R.id.labResultBest)
        resultMeta = findViewById(R.id.labResultMeta)
        journal = LabJournal(this, findViewById(R.id.labJournal))
        setupTabs()

        baseUrl = findViewById(R.id.labBaseUrl)
        apiKey = findViewById(R.id.labApiKey)
        modelSpinner = findViewById(R.id.labModel)
        connStatus = findViewById(R.id.labConnStatus)
        routeHint = findViewById(R.id.labRouteHint)
        scanModeSpinner = findViewById(R.id.labScanMode)
        scanBtn = findViewById(R.id.labScanBtn)
        checkBtn = findViewById(R.id.labCheckBtn)

        llmNetSpinner = findViewById(R.id.labLlmNet)
        testNetSpinner = findViewById(R.id.labTestNet)
        bringUpBox = findViewById(R.id.labBringUp)
        netSummary = findViewById(R.id.labNetSummary)

        rounds = findViewById(R.id.labRounds)
        repeats = findViewById(R.id.labRepeats)
        timeout = findViewById(R.id.labTimeout)
        candidates = findViewById(R.id.labCandidates)
        patience = findViewById(R.id.labPatience)
        concurrency = findViewById(R.id.labConcurrency)
        maxTokens = findViewById(R.id.labMaxTokens)
        contextTokens = findViewById(R.id.labContextTokens)
        llmTimeout = findViewById(R.id.labLlmTimeout)
        autoApply = findViewById(R.id.labAutoApply)
        reuseBaseline = findViewById(R.id.labReuseBaseline)

        useKnowledge = findViewById(R.id.labUseKb)
        knowledgeBase = findViewById(R.id.labKb)
        useSystemPrompt = findViewById(R.id.labUseSystemPrompt)
        systemPromptInput = findViewById(R.id.labSystemPrompt)
        systemPromptExpandBtn = findViewById(R.id.labSystemPromptExpandBtn)
        systemPromptResetBtn = findViewById(R.id.labSystemPromptResetBtn)
        useSession = findViewById(R.id.labUseSession)
        detailedAnalysis = findViewById(R.id.labDetailedAnalysis)
        useMemory = findViewById(R.id.labUseMemory)
        memoryView = findViewById(R.id.labMemory)
        memoryExpandBtn = findViewById(R.id.labMemoryExpandBtn)
        promptBudget = findViewById(R.id.labPromptBudget)
        kbExpandBtn = findViewById(R.id.labKbExpandBtn)
        kbResetBtn = findViewById(R.id.labKbResetBtn)

        pickSitesBtn = findViewById(R.id.labPickSitesBtn)
        sitesSummary = findViewById(R.id.labSitesSummary)
        useOwnSites = findViewById(R.id.labUseOwnSites)
        useBaseStrategies = findViewById(R.id.labUseBaseStrategies)
        useOwnStrategies = findViewById(R.id.labUseOwnStrategies)
        sites = findViewById(R.id.labSites)
        strategies = findViewById(R.id.labStrategies)
        sitesExpandBtn = findViewById(R.id.labSitesExpandBtn)
        strategiesExpandBtn = findViewById(R.id.labStrategiesExpandBtn)

        bindLlmParamViews()

        startBtn = findViewById(R.id.labStartBtn)
        stopBtn = findViewById(R.id.labStopBtn)

        setupSpinner(scanModeSpinner, scanOptions)
        setupSpinner(llmNetSpinner, llmOptions)
        setupSpinner(testNetSpinner, testOptions)
    }

    private fun wireActions() {
        startBtn.setOnClickListener { start() }
        stopBtn.setOnClickListener { stop() }
        scanBtn.setOnClickListener { scanWifi() }
        checkBtn.setOnClickListener { checkLlm() }
        findViewById<Button>(R.id.labShowNetBtn).setOnClickListener { showNetworks() }
        findViewById<Button>(R.id.labApplyBtn).setOnClickListener { applyLastBest() }
        findViewById<Button>(R.id.labTopBtn).setOnClickListener { showTop() }
        findViewById<Button>(R.id.labReportBtn).setOnClickListener { showLogs() }
        findViewById<Button>(R.id.labClearBtn).setOnClickListener {
            // Чистим журнал подбора и показываем результат: переключаемся на вкладку.
            journal.clear()
            toast("Журнал подбора очищен")
            tabs.getTabAt(0)?.select()
        }
        pickSitesBtn.setOnClickListener { pickSitePresets() }

        sitesExpandBtn.setOnClickListener {
            showFullscreenEditor(getString(R.string.lab_sites_title), sites)
        }
        strategiesExpandBtn.setOnClickListener {
            showFullscreenEditor(getString(R.string.lab_strategies_title), strategies)
        }
        memoryExpandBtn.setOnClickListener {
            showFullscreenEditor(getString(R.string.lab_memory_title), memoryView)
        }
        kbExpandBtn.setOnClickListener {
            showFullscreenEditor(getString(R.string.lab_kb_title), knowledgeBase)
        }
        kbResetBtn.setOnClickListener {
            knowledgeBase.setText(PromptBuilder.defaultKnowledge())
            updatePromptBudget()
        }
        systemPromptExpandBtn.setOnClickListener {
            showFullscreenEditor(getString(R.string.lab_system_prompt_title), systemPromptInput)
        }
        systemPromptResetBtn.setOnClickListener {
            systemPromptInput.setText(PromptBuilder.defaultSystemPrompt())
            updatePromptBudget()
        }
        useKnowledge.setOnCheckedChangeListener { _, _ -> updatePromptBudget() }
        detailedAnalysis.setOnCheckedChangeListener { _, _ -> updatePromptBudget() }
        knowledgeBase.doAfterTextChanged { updatePromptBudget() }
        useSystemPrompt.setOnCheckedChangeListener { _, _ -> updateSystemPromptEnabled() }
        systemPromptInput.doAfterTextChanged { updatePromptBudget() }
        maxTokens.doAfterTextChanged { updatePromptBudget() }
        contextTokens.doAfterTextChanged { updatePromptBudget() }

        useOwnSites.setOnCheckedChangeListener { _, _ -> updateSitesSummary() }
        sites.doAfterTextChanged { updateSitesSummary() }
        baseUrl.doAfterTextChanged { updateRouteHint() }
        useBaseStrategies.setOnCheckedChangeListener { _, _ -> updateStartEnabled() }
        useOwnStrategies.setOnCheckedChangeListener { _, _ -> updateStartEnabled() }

        wireParamListeners()

        updateNetSummary()
    }

    private fun bindLlmParamViews() {
        paramTemperatureCb = findViewById(R.id.labParamTemperatureCb)
        paramTemperature = findViewById(R.id.labParamTemperature)
        paramTopPCb = findViewById(R.id.labParamTopPCb)
        paramTopP = findViewById(R.id.labParamTopP)
        paramPresenceCb = findViewById(R.id.labParamPresenceCb)
        paramPresence = findViewById(R.id.labParamPresence)
        paramFrequencyCb = findViewById(R.id.labParamFrequencyCb)
        paramFrequency = findViewById(R.id.labParamFrequency)
        paramSeedCb = findViewById(R.id.labParamSeedCb)
        paramSeed = findViewById(R.id.labParamSeed)
        paramReasoningCb = findViewById(R.id.labParamReasoningCb)
        paramReasoning = findViewById(R.id.labParamReasoning)
        paramServiceTierCb = findViewById(R.id.labParamServiceTierCb)
        paramServiceTier = findViewById(R.id.labParamServiceTier)
        paramStopCb = findViewById(R.id.labParamStopCb)
        paramStop = findViewById(R.id.labParamStop)
        paramUserCb = findViewById(R.id.labParamUserCb)
        paramUser = findViewById(R.id.labParamUser)
        paramResponseJson = findViewById(R.id.labParamResponseJson)
        paramStream = findViewById(R.id.labParamStream)

        setupSpinner(paramReasoning, LlmParams.REASONING_LEVELS.map { it to it })
        setupSpinner(paramServiceTier, LlmParams.SERVICE_TIERS.map { it to it })
    }

    private fun wireParamListeners() {
        listOf(
            paramTemperatureCb, paramTopPCb, paramPresenceCb, paramFrequencyCb,
            paramSeedCb, paramReasoningCb, paramServiceTierCb, paramStopCb, paramUserCb
        ).forEach { cb ->
            cb.setOnCheckedChangeListener { _, _ -> updateParamEnabled() }
        }
    }

    private fun updateParamEnabled() {
        if (!::paramTemperatureCb.isInitialized) return
        paramTemperature.isEnabled = paramTemperatureCb.isChecked
        paramTopP.isEnabled = paramTopPCb.isChecked
        paramPresence.isEnabled = paramPresenceCb.isChecked
        paramFrequency.isEnabled = paramFrequencyCb.isChecked
        paramSeed.isEnabled = paramSeedCb.isChecked
        paramReasoning.isEnabled = paramReasoningCb.isChecked
        paramServiceTier.isEnabled = paramServiceTierCb.isChecked
        paramStop.isEnabled = paramStopCb.isChecked
        paramUser.isEnabled = paramUserCb.isChecked
    }

    private fun collectLlmParams(): LlmParams = LlmParams(
        temperature = if (paramTemperatureCb.isChecked) {
            decimal(paramTemperature, 0.2).coerceIn(0.0, 2.0)
        } else {
            null
        },
        topP = if (paramTopPCb.isChecked) {
            decimal(paramTopP, 1.0).coerceIn(0.0, 1.0)
        } else {
            null
        },
        presencePenalty = if (paramPresenceCb.isChecked) {
            decimal(paramPresence, 0.0).coerceIn(-2.0, 2.0)
        } else {
            null
        },
        frequencyPenalty = if (paramFrequencyCb.isChecked) {
            decimal(paramFrequency, 0.0).coerceIn(-2.0, 2.0)
        } else {
            null
        },
        seed = if (paramSeedCb.isChecked) {
            paramSeed.text.toString().toIntOrNull()?.coerceAtLeast(0)
        } else {
            null
        },
        stream = paramStream.isChecked,
        reasoningEffort = if (paramReasoningCb.isChecked) {
            LlmParams.REASONING_LEVELS.getOrElse(paramReasoning.selectedItemPosition) { "none" }
        } else {
            null
        },
        responseFormatJson = paramResponseJson.isChecked,
        stop = if (paramStopCb.isChecked) {
            paramStop.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.take(4)
        } else {
            emptyList()
        },
        serviceTier = if (paramServiceTierCb.isChecked) {
            LlmParams.SERVICE_TIERS.getOrElse(paramServiceTier.selectedItemPosition) { "auto" }
        } else {
            null
        },
        user = if (paramUserCb.isChecked) {
            paramUser.text.toString().trim().ifBlank { null }
        } else {
            null
        }
    )

    private fun updateNetSummary() {
        if (!::netSummary.isInitialized) return
        val llmTarget = selected(llmNetSpinner, llmOptions, NetTarget.AUTO)
        val llm = LabNetwork.find(this, llmTarget)
        val localLlm = LabNetwork.isLoopbackUrl(baseUrl.text.toString())
        netSummary.text = buildString {
            append("Модель: ").append(LabNetwork.targetLabel(llmTarget))
            append(" → ").append(
                when {
                    localLlm -> "локально на телефоне (127.0.0.1)"
                    llm != null -> LabNetwork.label(this@LabActivity, llm)
                    else -> "нет сети"
                }
            )
        }
    }

    private fun showNetworks() {
        val lines = LabNetwork.describe(this)
        updateNetSummary()
        appendLog("Сети:")
        lines.forEach { appendLog("  $it") }
        AlertDialog.Builder(this)
            .setTitle("Доступные сети")
            .setMessage(
                lines.joinToString("\n\n") + "\n\n" +
                    "Выбрано:\n" + netSummary.text
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ------------------------------------------------------------- сайты

    private fun pickSitePresets() {
        if (presets.isEmpty()) {
            toast("Нет доступных наборов сайтов")
            return
        }
        val draft = LinkedHashSet(selectedPresets)
        val names = presets.map { (label, file) ->
            val count = siteLines(readAsset(file)).size
            "$label ($count)"
        }.toTypedArray()
        val checked = presets.map { draft.contains(it.second) }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.lab_presets_title)
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                val file = presets.getOrNull(which)?.second ?: return@setMultiChoiceItems
                if (isChecked) draft.add(file) else draft.remove(file)
            }
            .setPositiveButton(R.string.lab_done_btn) { _, _ ->
                selectedPresets.clear()
                selectedPresets.addAll(draft)
                updateSitesSummary()
            }
            .setNeutralButton(R.string.lab_presets_clear) { _, _ ->
                selectedPresets.clear()
                updateSitesSummary()
            }
            .setNegativeButton(R.string.lab_cancel_btn, null)
            .show()
    }

    private fun selectedPresetSites(): List<String> {
        if (selectedPresets.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        presets.forEach { (_, file) ->
            if (selectedPresets.contains(file)) out.addAll(siteLines(readAsset(file)))
        }
        return out.toList()
    }

    private fun ownSites(): List<String> {
        if (!::useOwnSites.isInitialized || !useOwnSites.isChecked) return emptyList()
        return siteLines(sites.text.toString())
    }

    private fun effectiveSites(): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(selectedPresetSites())
        out.addAll(ownSites())
        return out.toList()
    }

    private fun siteLines(text: String): List<String> = text.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun updateSitesSummary() {
        if (!::sitesSummary.isInitialized) return
        val presetCount = selectedPresets.size
        val presetSites = selectedPresetSites().size
        val ownCount = ownSites().size
        sitesSummary.text = if (presetCount == 0 && ownCount == 0) {
            getString(R.string.lab_sites_summary_empty)
        } else {
            getString(R.string.lab_sites_summary, presetCount, presetSites, ownCount)
        }
        pickSitesBtn.text = if (presetCount == 0) {
            getString(R.string.lab_pick_sites_btn)
        } else {
            getString(R.string.lab_pick_sites_btn) + " ($presetCount)"
        }
        updateStartEnabled()
    }

    private fun updateStartEnabled() {
        if (!::startBtn.isInitialized) return
        val running = job?.isActive == true
        startBtn.isEnabled = !running && effectiveSites().isNotEmpty()
        pickSitesBtn.isEnabled = !running
    }

    // ------------------------------------------------------------- управление

    private fun start() {
        if (job?.isActive == true) return
        // Лаборатория поднимает свой движок на порту 1081; основной тест и
        // синтезатор стратегий работают с тем же движком — не даём им
        // пересечься (LabRunner.duplicate-страховка есть, но тут дешевле).
        if (TestService.isRunning || SmartStrategySynthesizer.isRunning) {
            toast("Сейчас работает тест или синтез стратегий — дождитесь окончания")
            return
        }

        val siteList = effectiveSites()
        if (siteList.isEmpty()) {
            toast(getString(R.string.lab_sites_summary_empty))
            updateStartEnabled()
            return
        }

        val url = LlmClient.normalizeBaseUrl(baseUrl.text.toString())
        baseUrl.setText(url)

        if (modelIds.size <= 1) {
            modelAdapter.clear()
            modelAdapter.add("auto — модель по умолчанию")
            modelAdapter.notifyDataSetChanged()
        }

        val ownStrategies = if (useOwnStrategies.isChecked) {
            strategies.text.toString().lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
        } else {
            emptyList()
        }
        val baseStrategies = if (useBaseStrategies.isChecked) loadBaseStrategies() else emptyList()

        val cfg = LabConfig(
            baseUrl = url,
            model = currentModel().ifBlank { modelIds.getOrNull(1).orEmpty() },
            apiKey = apiKey.text.toString().trim(),
            rounds = number(rounds, 3, 1, 50),
            repeats = number(repeats, 2, 1, 6),
            sites = siteList,
            strategies = ownStrategies,
            baseStrategies = baseStrategies,
            useBaseStrategies = useBaseStrategies.isChecked,
            useOwnStrategies = useOwnStrategies.isChecked,
            maxMinutes = 240,
            target = 1.0,
            patience = number(patience, 2, 0, 20),
            minImprovement = 0.02,
            forbidD1 = true,
            sni = "google.com",
            port = 1081,
            timeoutSec = number(timeout, 6, 2, 30).toLong(),
            maxCandidates = number(candidates, 10, 2, 30),
            maxTokens = number(maxTokens, 1200, 200, 16384),
            contextTokens = number(contextTokens, 8192, 0, 131072),
            llmTimeoutSec = number(llmTimeout, 300, 10, 1800),
            knowledgeBase = if (useKnowledge.isChecked) knowledgeBase.text.toString() else "",
            useKnowledge = useKnowledge.isChecked,
            systemPrompt = if (useSystemPrompt.isChecked) {
                systemPromptInput.text.toString().trim()
            } else {
                ""
            },
            useSystemPrompt = useSystemPrompt.isChecked,
            useSession = useSession.isChecked,
            detailedAnalysis = detailedAnalysis.isChecked,
            useMemory = useMemory.isChecked,
            memory = memoryView.text.toString(),
            llmParams = collectLlmParams(),
            reuseBaseline = reuseBaseline.isChecked,
            autoApply = autoApply.isChecked,
            concurrency = number(concurrency, 8, 1, 32),
            llmNetwork = selected(llmNetSpinner, llmOptions, NetTarget.AUTO),
            testNetwork = selected(testNetSpinner, testOptions, NetTarget.SYSTEM),
            bringUpNetwork = bringUpBox.isChecked,
            scanMode = selected(scanModeSpinner, scanOptions, ScanMode.BOTH)
        )

        savePrefs()
        journal.clear()
        startRunLog(cfg)
        lastCfg = cfg
        startedAt = System.currentTimeMillis()
        lastBestStrategy = ""
        lastBestScore = 0.0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionUtils.hasNotificationPermission(this)
        ) {
            PermissionUtils.requestNotificationPermission(this, REQUEST_NOTIFICATIONS)
        }
        setRunning(true)
        runActive = true
        progressBase = "Запуск…"
        llmBanner.visibility = View.GONE
        tickerJob?.cancel()
        tickerJob = scope.launch {
            // Тикер времени (A4.4): «Раунд X/Y • кандидат N/M • м:сс».
            while (runActive) {
                delay(1000)
                renderProgress()
            }
        }
        notifyLab("Запуск подбора…", null, true)
        job = scope.launch {
            try {
                val r = LabRunner(
                    ctx = applicationContext,
                    cfg = cfg,
                    store = LabStore(applicationContext),
                    log = { appendLog(it) },
                    progress = { onProgress(it) }
                )
                runner = r
                val result = r.run()
                onFinished(result)
            } catch (e: CancellationException) {
                runActive = false
                appendLog("— остановлено пользователем —")
                status.text = "Остановлено"
                notifyLab("Остановлено пользователем", null, false, ongoing = false)
            } catch (e: Exception) {
                runActive = false
                appendLog("ОШИБКА: ${e.message}")
                status.text = "Ошибка: ${e.message?.take(70)}"
                notifyLab("Ошибка: ${e.message?.take(80)}", null, false, ongoing = false)
            } finally {
                runActive = false
                tickerJob?.cancel()
                runner = null
                setRunning(false)
                refreshBest()
                saveRunLog()
            }
        }
    }

    private fun stop() {
        job?.cancel()
        job = null
        runActive = false
        tickerJob?.cancel()
        stopBtn.isEnabled = false
        status.text = "Останавливаю…"
        appendLog("— запрошена остановка —")
        notifyLab("Останавливаю…", null, true)
    }

    /**
     * Прогресс-строка (A4.4): базовый текст фазы + время прогона.
     * Base-текст ставит [onProgress], время обновляет тикер в [start].
     */
    private fun renderProgress() {
        if (!runActive) return
        val base = progressBase ?: return
        status.text = "$base • ${elapsedText()}"
    }

    private fun elapsedText(): String {
        if (startedAt <= 0) return "0:00"
        val s = ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun onFinished(result: LabResult) {
        progressBar.progress = 100
        lastBestStrategy = result.bestStrategy
        lastBestScore = result.bestScore
        status.text = "Готово: ${pct(result.bestScore)} • ${result.rounds} раунд(ов)"
        notifyLab("Готово: ${pct(result.bestScore)}", 100, false, ongoing = false)

        // Вердикт прогона показываем всегда (в т.ч. «обход не нужен» и «не DPI»).
        val verdictEnum = result.verdict.takeIf { it.isNotBlank() }
            ?.let { runCatching { Verdict.valueOf(it) }.getOrNull() }
        val verdict = verdictEnum?.let { LabVerdicts.text(it) }
        if (verdict != null) {
            appendLog("Вердикт: $verdict")
        }

        if (result.bestStrategy.isNotBlank()) {
            bestView.text = "Лучшая: ${pct(result.bestScore)} • ${result.bestStrategy}"
            appendLog(
                "ИТОГ: лучшая ${pct(result.bestScore)} — ${result.bestStrategy}; " +
                    "раундов ${result.rounds}; причина: ${result.stopReason}; " +
                    "время ${result.seconds} с"
            )
            // F2: топ прогона — в поле «Свои стратегии» (prefs "strategies").
            // Галочки базы/«Свои стратегии» не трогаем: с топ-стратегиями
            // пользователь «ходит» сам, когда решит.
            if (verdictEnum == Verdict.FOUND || result.bestScore > 0) {
                recordTopStrategy(result.bestStrategy)
            }
        }

        // A10-2: обновить поле «Память прошлых прогонов» памятью этого прогона.
        refreshMemoryField()

        // Применять можно только подтверждённую стратегию (вердикт FOUND);
        // не подтверждённые результаты — шум одного прогона.
        val applyAllowed = verdictEnum == Verdict.FOUND && result.bestStrategy.isNotBlank()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Подбор завершён")
            .setMessage(
                buildString {
                    if (result.bestStrategy.isNotBlank()) {
                        append("Лучшая стратегия (${pct(result.bestScore)}):\n\n")
                        append(result.bestStrategy)
                        append("\n\n")
                    }
                    if (verdict != null) append(verdict)
                    append("\n\nПричина остановки: ")
                    append(result.stopReason)
                    append("\n\nОтчёт с топом стратегий доступен по кнопке «Отчёт».")
                }
            )
        if (applyAllowed) {
            dialog.setPositiveButton("Применить") { _, _ -> confirmApply(result.bestStrategy) }
        }
        dialog
            .setNeutralButton(R.string.lab_report_btn) { _, _ -> showLogs() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /**
     * F2: дописать топ прогона в конец поля «Свои стратегии» (prefs "strategies").
     * Дедупликация — по точному совпадению строк (поле + сохранённое значение).
     * Галочки не трогаем (в отличие от удалённого автоповедения, снимавшего
     * галку базы): пользователь сам решает, когда «ходить» с топ-стратегиями.
     */
    private fun recordTopStrategy(strategy: String) {
        val top = strategy.trim()
        if (top.isEmpty()) return
        val existing = (strategies.text.toString().lines() + prefs.getString("strategies", "").orEmpty().lines())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (top in existing) return
        val updated = (strategies.text.toString().trimEnd('\n') + "\n" + top).trim('\n')
        strategies.setText(updated)
        strategies.setSelection(updated.length)
        prefs.edit { putString("strategies", updated) }
        appendLog("Топ записан в поле «Свои стратегии»: $top")
    }

    /**
     * A10-2: показать в поле памяти текст, сохранённый прогоном (LabStore
     * memory.txt). Пустая память (прогон без модели) поле не трогает.
     */
    private fun refreshMemoryField() {
        val mem = runCatching { LabStore(applicationContext).loadMemoryText() }.getOrDefault("")
        if (mem.isBlank()) return
        memoryView.setText(mem)
        // Синхронизируем prefs: иначе при пересоздании экрана (назад/вперёд,
        // убийство процесса MIUI) loadPrefs вернёт пустое memory_text,
        // записанное на старте прогона, и поле снова опустеет.
        prefs.edit { putString("memory_text", mem) }
        appendLog("Память прогона обновлена — будет учтена в следующем запуске (${mem.length} символов)")
    }

    private fun setRunning(running: Boolean) {
        startBtn.isEnabled = !running && effectiveSites().isNotEmpty()
        stopBtn.isEnabled = running
        scanBtn.isEnabled = !running
        checkBtn.isEnabled = !running
        pickSitesBtn.isEnabled = !running
        if (running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            progressBar.progress = 0
            if (currentPage != 0) tabs.getTabAt(0)?.select()
            status.text = "Запуск…"
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // updateStartEnabled() здесь НЕ вызываем: setRunning(false) приходит из
            // finally самого job-корутина подбора — job ещё active, и
            // updateStartEnabled() пересчитал бы running=true и снова выключил
            // «Старт» до пересоздания экрана (баг: после прогона следующий запуск
            // только через закрытие/открытие вкладки). Строки выше уже включают
            // все кнопки по параметру running.
        }
    }

    // --------------------------------------------------------------- LM Studio

    /**
     * Живая подсказка маршрута для введённого адреса (план A2.1): пользователь
     * сразу видит, пойдёт ли запрос локально, через локальную сеть (Wi-Fi) или
     * во внешнюю сеть. Показ/скрытие — на каждое изменение поля baseUrl.
     */
    private fun updateRouteHint() {
        val label = routeLabelFor(baseUrl.text.toString())
        if (label == null) {
            routeHint.visibility = View.GONE
        } else {
            routeHint.text = label
            routeHint.visibility = View.VISIBLE
        }
    }

    private fun routeLabelFor(raw: String): String? {
        if (raw.isBlank()) return null
        val url = LlmClient.normalizeBaseUrl(raw)
        val host = runCatching { java.net.URL(url).host }.getOrNull()
        if (host.isNullOrBlank()) return null
        return when {
            LabNetwork.isLoopbackUrl(url) -> getString(R.string.lab_route_loopback)
            isPrivateHost(host) -> getString(R.string.lab_route_lan)
            else -> getString(R.string.lab_route_wan)
        }
    }

    /** Частные диапазоны IPv4 (10/8, 172.16/12, 192.168/16) + *.local. */
    private fun isPrivateHost(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return host.endsWith(".local")
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    private fun scanWifi() {
        if (job?.isActive == true) return
        val scanMode = selected(scanModeSpinner, scanOptions, ScanMode.BOTH)
        val llmTarget = selected(llmNetSpinner, llmOptions, NetTarget.AUTO)
        val local = scanMode == ScanMode.LOCAL
        val enteredUrl = LlmClient.normalizeBaseUrl(baseUrl.text.toString())
        scope.launch {
            scanBtn.isEnabled = false
            connStatus.text = if (local) "Проверяю локальный сервер…" else "Сканирую сеть…"
            if (local) {
                appendLog("Проверяю адрес из поля «Адрес API»: $enteredUrl …")
            } else {
                val portsLabel =
                    LlmDiscovery.scanPortsFor(baseUrl.text.toString()).joinToString("/")
                appendLog(
                    "Ищу сервер LLM (${LabNetwork.targetLabel(llmTarget)}, порты $portsLabel), " +
                        "режим: ${scanOptions.first { it.first == scanMode }.second.lowercase()}…"
                )
            }
            val network = if (local) null else withContext(Dispatchers.IO) {
                runCatching { prepareNetwork(llmTarget) }.getOrNull()
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    LlmDiscovery.scan(
                        this@LabActivity,
                        mode = scanMode,
                        network = network,
                        explicitUrl = baseUrl.text.toString(),
                        onProgress = { msg -> appendLog(msg) }
                    )
                }
            }
            scanBtn.isEnabled = true

            result.onFailure {
                connStatus.text = "Сканирование не удалось"
                appendLog("Сканирование: ${it.message}")
                return@launch
            }

            val found = result.getOrThrow()
            if (found.isEmpty()) {
                connStatus.text = "Сервер LLM не найден"
                // Адрес из поля в Wi-Fi/BOTH-режимах пробуется всегда — если и он
                // не ответил, это отдельная улика: порт закрыт/фаервол/не та сеть
                // (ping хоста не доказывает открытый TCP-порт).
                val endpoint = LlmDiscovery.parseEndpoint(baseUrl.text.toString())
                val endpointNote = if (
                    !local && scanMode != ScanMode.USB &&
                    endpoint != null && baseUrl.text.isNotBlank()
                ) {
                    "\nАдрес из поля ${endpoint.first}:${endpoint.second} тоже пробовался — " +
                        "сервер не ответил по TCP. Сверь порт на экране сервера " +
                        "PocketPal/LM Studio, проверь брандмауэр и изоляцию клиентов " +
                        "роутера (AP isolation), что телефон в той же подсети."
                } else ""
                val scanAdvice = when (scanMode) {
                    ScanMode.USB ->
                        "Сервер не найден на 127.0.0.1 (порты — см. журнал выше). " +
                            "Для кабеля: сделай adb reverse tcp:<порт> tcp:<порт> и проверь, " +
                            "что сервер слушает именно этот порт."
                    else ->
                        "Сервер не найден среди просканированных адресов и портов " +
                            "(см. журнал выше). Проверь: сервер запущен и слушает " +
                            "тот порт, что в поле «Адрес API» (стандартные: 1234 — " +
                            "LM Studio, 8080 — PocketPal); «Serve on Local Network» " +
                            "включён; телефон и сервер в одной Wi-Fi-сети; брандмауэр " +
                            "не блокирует порт. Для кабеля: adb reverse tcp:<порт> " +
                            "tcp:<порт>. Режим «Только Wi-Fi» проверяет и 127.0.0.1 " +
                            "(сервер на самом телефоне)."
                }
                appendLog(
                    if (local) {
                        "Сервер не отвечает по адресу $enteredUrl. Проверь, что он " +
                            "запущен на телефоне, слушает нужный порт и открывает " +
                            "OpenAI API (/v1/models)."
                    } else {
                        scanAdvice + endpointNote
                    }
                )
                return@launch
            }

            appendLog("Найдено серверов: ${found.size}")
            found.forEach { f ->
                appendLog(
                    "  ${f.url}  моделей: ${f.models.size}" +
                        (if (f.onDevice) "  (локальный адрес)" else "") +
                        (if (f.viaUsb) "  (USB)" else "") +
                        (if (f.isGateway) "  (шлюз)" else "")
                )
            }

            if (found.size == 1) {
                applyFound(found.first())
            } else {
                val labels = found.map { f ->
                    "${f.host}:${f.port}" +
                        (if (f.onDevice) "  (локальный адрес)" else "") +
                        (if (f.models.isEmpty()) "  (нет /v1/models)" else "  • ${f.models.size} моделей")
                }.toTypedArray()
                AlertDialog.Builder(this@LabActivity)
                    .setTitle("Выбери LM Studio")
                    .setItems(labels) { _, which -> applyFound(found[which]) }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
    }

    /**
     * Находит уже активную сеть для выбранной цели. Part G: probe-side в форке
     * идёт через обычную сеть телефона, привязки тестовой сети нет — сеть нужна
     * только LLM-стороне (scan/check).
     */
    private suspend fun prepareNetwork(target: NetTarget): android.net.Network? =
        LabNetwork.find(applicationContext, target)

    private fun applyFound(found: LlmDiscovery.Found) {
        baseUrl.setText(found.url)
        setModels(found.models)
        connStatus.text = "Найден: ${found.host}:${found.port} • моделей: ${found.models.size}" +
            (if (found.onDevice) "  (локальный адрес)" else "")
        appendLog("Выбран сервер: ${found.url}")
        updateNetSummary()
        savePrefs()
    }

    private fun checkLlm() {
        val url = LlmClient.normalizeBaseUrl(baseUrl.text.toString())
        baseUrl.setText(url)
        val llmTarget = selected(llmNetSpinner, llmOptions, NetTarget.AUTO)
        val localUrl = LabNetwork.isLoopbackUrl(url)
        scope.launch {
            checkBtn.isEnabled = false
            connStatus.text = "Проверяю $url …"
            appendLog(
                "Проверяю LLM: $url (" +
                    (if (localUrl) "локально, без привязки к сети" else "сеть: ${LabNetwork.targetLabel(llmTarget)}") +
                    ")"
            )
            val network = if (localUrl) null else withContext(Dispatchers.IO) {
                runCatching { prepareNetwork(llmTarget) }.getOrNull()
            }
            val t0 = System.currentTimeMillis()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    LlmClient(
                        baseUrl = url,
                        model = currentModel(),
                        apiKey = apiKey.text.toString().trim(),
                        network = network,
                        readTimeoutMs = number(llmTimeout, 300, 10, 1800) * 1000
                    ).listModels()
                }
            }
            val elapsed = System.currentTimeMillis() - t0
            checkBtn.isEnabled = true

            // A4.2: бейдж состояния LLM — живость + задержка ответа + модель.
            result.onSuccess { models ->
                setModels(models)
                val model = currentModel()
                if (models.isEmpty()) {
                    connStatus.text = "Сервер отвечает ($elapsed мс), моделей нет"
                    appendLog("LM Studio ответил, но список моделей пуст (загрузи модель).")
                } else {
                    connStatus.text = buildString {
                        append("✓ живой сервер • ").append(elapsed).append(" мс")
                        append(" • моделей: ").append(models.size)
                        if (model.isNotBlank()) append(" • модель: ").append(model)
                    }
                    appendLog("OK. Модели: ${models.joinToString(", ")}")
                }
            }.onFailure {
                connStatus.text = "✗ сервер не отвечает"
                appendLog("Не удалось подключиться: ${it.message}")
            }
        }
    }

    // ---------------------------------------------------------- применение/отчёты

    private fun applyLastBest() {
        val best = runCatching { LabStore(this).lastBest() }.getOrNull()
        if (best == null || best.strategy.isBlank()) {
            toast("Пока нет найденных стратегий")
            return
        }
        confirmApply(best.strategy)
    }

    private fun confirmApply(strategy: String) {
        val confirmed = runCatching { LabStore(this).isConfirmed(strategy) }.getOrDefault(false)
        val warning = if (confirmed) {
            "\n\n✓ Стратегия подтверждена прогоном 3/3."
        } else {
            "\n\n⚠ Стратегия НЕ подтверждена повторным прогоном (3/3) — " +
                "она может работать не на всех сайтах списка (частичный обход)."
        }
        AlertDialog.Builder(this)
            .setTitle("Применить стратегию?")
            .setMessage(
                "$strategy\n\n" +
                    "Будет записана в настройки приложения. " +
                    "Если VPN/Proxy запущен, он будет перезапущен." +
                    warning
            )
            .setPositiveButton("Применить") { _, _ -> applyStrategy(strategy) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun applyStrategy(strategy: String) {
        if (strategy.isBlank()) return
        // Profile-aware запись (как TestActivity/ToggleActivity): при включённых
        // Wi-Fi/mobile профилях движок читает профильный ключ, а не byedpi_cmd_args.
        NetworkProfileUtils.saveActiveCmdArgs(this, strategy, commit = true)
        val appPrefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!appPrefs.getBoolean("byedpi_enable_cmd_settings", true)) {
            appPrefs.edit(commit = true) {
                putBoolean("byedpi_enable_cmd_settings", true)
            }
        }
        runCatching { HistoryUtils(this).addCommand(strategy) }

        val (state, mode) = appStatus
        if (state == AppStatus.Running) {
            runCatching { ServiceManager.restart(applicationContext, mode) }
            toast("Стратегия применена, прокси перезапускается")
        } else {
            toast("Стратегия сохранена в настройки")
        }
        appendLog("Применена стратегия: $strategy")
        refreshBest()
    }

    private fun showLogs() {
        val live = synchronized(runLog) { runLog.toString() }
        val text = when {
            live.isNotBlank() -> live
            else -> {
                val f = runCatching { LabStore(this).latestLog() }.getOrNull()
                when {
                    f != null -> runCatching { f.readText() }.getOrDefault("")
                    else -> {
                        val report = runCatching { LabStore(this).latestReport() }.getOrNull()
                        report?.let { runCatching { it.readText() }.getOrDefault("") }.orEmpty()
                    }
                }
            }
        }
        if (text.isBlank()) {
            toast(getString(R.string.lab_logs_empty))
            return
        }
        showFullscreenText(
            getString(R.string.lab_logs_title),
            text,
            copyable = true,
            shareable = true
        )
    }

    private fun showTop() {
        val store = runCatching { LabStore(this) }.getOrNull()
        val list = store?.let { s ->
            runCatching { s.bestStrategies() }.getOrDefault(emptyList())
        } ?: emptyList()
        if (list.isEmpty()) {
            toast("Топ пока пуст — запусти подбор")
            return
        }
        val confirmedSet = store?.let { s ->
            runCatching { s.loadConfirmed() }.getOrDefault(emptyList())
        }?.map { it.strategy.trim() }?.toSet() ?: emptySet()
        val text = list.take(12).joinToString("\n\n") { b ->
            val mark = if (b.strategy.trim() in confirmedSet) "  ✓ подтверждена" else ""
            "${pct(b.score)}  ${b.ok}/${b.total}$mark\n${b.strategy}"
        }
        AlertDialog.Builder(this)
            .setTitle("Топ стратегий")
            .setMessage(text)
            .setPositiveButton("Применить лучшую") { _, _ ->
                list.firstOrNull()?.let { confirmApply(it.strategy) }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun refreshBest() {
        val best = runCatching { LabStore(this).lastBest() }.getOrNull()
        bestView.text = if (best == null || best.strategy.isBlank()) {
            "Лучшая: —"
        } else {
            "Лучшая: ${pct(best.score)} • ${best.strategy}"
        }
        // Страница «Итоги»: карточка последнего прогона.
        if (::resultBest.isInitialized) {
            val result = runCatching { LabStore(this).lastResult() }.getOrNull()
            if (result != null && (result.bestStrategy.isNotBlank() || result.verdict.isNotBlank())) {
                resultBest.text = if (result.bestStrategy.isBlank()) {
                    "Стратегия не найдена"
                } else {
                    "${pct(result.bestScore)} • ${result.bestStrategy}"
                }
                resultMeta.text = buildString {
                    val verdict = result.verdict.takeIf { it.isNotBlank() }
                        ?.let { runCatching { Verdict.valueOf(it) }.getOrNull() }
                        ?.let { LabVerdicts.text(it) }
                    if (verdict != null) append(verdict).append('\n')
                    append("Раундов: ").append(result.rounds)
                    append(" · время: ").append(result.seconds / 60).append(" мин ")
                        .append(result.seconds % 60).append(" с")
                    if (result.stopReason.isNotBlank()) {
                        append("\nОстанов: ").append(result.stopReason)
                    }
                }
            } else {
                resultBest.text = "—"
                resultMeta.text = "Прогонов ещё не было"
            }
        }
    }

    // ----------------------------------------------------------------- прогресс

    private fun onProgress(p: LabProgress) {
        runOnUiThread {
            // A6.3: circuit-breaker виден — баннер с причиной отключения
            // модели. Скрывается при успешном сбросе (resetLlmBanner()).
            if (p.llmError.isNotBlank()) {
                llmBannerText.text = "${getString(R.string.lab_llm_banner)}: ${p.llmError}"
                llmBanner.visibility = View.VISIBLE
            }
            if (p.bestStrategy.isNotBlank()) {
                lastBestStrategy = p.bestStrategy
                lastBestScore = p.bestScore
            }
            // A4.4: «Раунд X/Y • кандидат N/M • время» — базовый текст фазы
            // ставит onProgress, время добавляет тикер (renderProgress).
            val rounds = lastCfg?.rounds?.takeIf { it > 0 }?.let { "/$it" } ?: ""
            when (p.phase) {
                "baseline" -> {
                    progressBar.progress = 0
                    progressBase = "Раунд ${p.round}$rounds • измеряю baseline…"
                    notifyLab("Раунд ${p.round}: baseline…", null, true)
                }
                "probe" -> {
                    val value = if (p.total > 0) p.index * 100 / p.total else 0
                    progressBar.progress = value
                    progressBase =
                        "Раунд ${p.round}$rounds • кандидат ${p.index}/${p.total} • ${pct(p.bestScore)}"
                    notifyLab(
                        "Раунд ${p.round} • ${p.index}/${p.total} • ${pct(p.bestScore)}",
                        value,
                        false
                    )
                }
                "analyze" -> {
                    progressBase = "Раунд ${p.round}$rounds • анализ LLM…"
                    notifyLab("Раунд ${p.round}: анализ LLM…", null, true)
                }
                "validate" -> {
                    progressBase = "Финальная проверка лучшей стратегии…"
                    notifyLab("Финальная проверка лучшей стратегии…", null, true)
                }
                "done" -> {
                    progressBar.progress = 100
                    progressBase = "Готово: ${pct(p.bestScore)}"
                    notifyLab("Готово: ${pct(p.bestScore)}", 100, false)
                }
            }
            renderProgress()
            if (p.bestStrategy.isNotBlank()) {
                bestView.text = "Лучшая: ${pct(p.bestScore)} • ${p.bestStrategy}"
            }
        }
    }

    /** A6.3: кнопка «Сбросить» в баннере LLM — повторная проверка живости. */
    private fun resetLlmBanner() {
        val r = runner
        if (r == null) {
            llmBanner.visibility = View.GONE
            return
        }
        llmBannerReset.isEnabled = false
        scope.launch {
            val reason = r.resetLlm()
            llmBannerReset.isEnabled = true
            if (reason == null) {
                // Модель снова жива: runner уже снял баннер через progress.
                llmBanner.visibility = View.GONE
            } else {
                llmBannerText.text = "${getString(R.string.lab_llm_banner)}: $reason"
            }
        }
    }

    private fun notifyLab(
        state: String,
        percent: Int?,
        indeterminate: Boolean,
        ongoing: Boolean = true
    ) {
        runCatching {
            val cfg = lastCfg
            val elapsedSec = if (startedAt > 0) {
                ((System.currentTimeMillis() - startedAt) / 1000).coerceAtLeast(0)
            } else {
                0
            }
            val best = if (lastBestStrategy.isBlank()) {
                "—"
            } else {
                "${pct(lastBestScore)} · $lastBestStrategy"
            }
            val big = buildString {
                append(state)
                if (cfg != null) {
                    append("\nСайтов: ").append(cfg.sites.size)
                    append(" · повторов: ").append(cfg.repeats)
                    append(" · раундов: ").append(cfg.rounds)
                }
                append("\nЛучшая: ").append(best)
                append("\nПрошло: ").append(elapsedSec / 60).append(" мин ")
                    .append(elapsedSec % 60).append(" с")
                if (!ongoing) append("\nНажми, чтобы открыть лабораторию.")
            }
            LabNotifications.update(
                context = applicationContext,
                title = getString(
                    if (ongoing) R.string.lab_notif_title else R.string.lab_notif_done_title
                ),
                text = state,
                bigText = big,
                percent = percent,
                indeterminate = indeterminate,
                ongoing = ongoing
            )
        }
    }

    private fun updateSystemPromptEnabled() {
        if (!::systemPromptInput.isInitialized) return
        val on = useSystemPrompt.isChecked
        systemPromptInput.isEnabled = on
        if (::systemPromptExpandBtn.isInitialized) systemPromptExpandBtn.isEnabled = on
        if (::systemPromptResetBtn.isInitialized) systemPromptResetBtn.isEnabled = on
        updatePromptBudget()
    }

    private fun updatePromptBudget() {
        if (!::promptBudget.isInitialized) return
        if (budgetColor == 0) budgetColor = promptBudget.currentTextColor
        val systemText = if (useSystemPrompt.isChecked) {
            systemPromptInput.text.toString().trim()
                .ifEmpty { PromptBuilder.defaultSystemPrompt() }
        } else {
            ""
        }
        val systemTokens = if (systemText.isEmpty()) 0 else PromptBuilder.estimateTokens(systemText)
        val useKb = useKnowledge.isChecked
        val kb = if (useKb) knowledgeBase.text.toString().trim() else ""
        val kbTokens = if (kb.isEmpty()) 0 else PromptBuilder.estimateTokens(kb)
        val promptTokens = formatTokens + systemTokens + kbTokens
        val answer = number(maxTokens, 1200, 200, 16384)
        val context = number(contextTokens, 8192, 0, 131072)
        promptBudget.text = getString(
            R.string.lab_prompt_budget,
            promptTokens,
            systemTokens,
            kbTokens,
            answer,
            context
        )
        promptBudget.setTextColor(
            if (context > 0 && promptTokens + answer > context) {
                0xFFD32F2F.toInt()
            } else {
                budgetColor
            }
        )
    }

    /** Полноэкранный редактор для длинных полей: удобно на маленьком экране. */
    /**
     * Редактор длинного текста. Вместо полноэкранного AlertDialog — нижний
     * лист (выезжает снизу, как у современных редакторов), кнопки «Готово»
     * и «Отмена» в шапке. Для однострочных полей (сайты/стратегии) —
     * горизонтальная прокрутка длинных строк; для многострочных (промпт,
     * база знаний) — перенос по словам.
     */
    private fun showFullscreenEditor(
        title: String,
        source: EditText,
        singleLine: Boolean = false
    ) {
        val input = EditText(this).apply {
            setText(source.text)
            gravity = Gravity.TOP or Gravity.START
            inputType = if (singleLine) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (singleLine) {
                // Длинные строки не обрезаем, а прокручиваем по горизонтали.
                setHorizontallyScrolling(true)
                maxLines = 1
            }
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackground(null)
            // Не включаем scrollbars вручную: на HyperOS/MIUI это приводит
            // к NPE в View.onDrawScrollBars (null ScrollBarDrawable).
        }
        val titleView = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(resolveColor(android.R.attr.textColorPrimary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancelBtn = TextView(this).apply {
            text = "Отмена"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(resolveColor(android.R.attr.textColorSecondary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
        }
        val doneBtn = TextView(this).apply {
            text = "Готово"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(resolveColor(android.R.attr.colorPrimary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(8), dp(4))
            addView(titleView)
            addView(cancelBtn)
            addView(doneBtn)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }
        val sheet = BottomSheetDialog(this)
        sheet.setContentView(root)
        // Лист занимает почти весь экран, но прижат книзу: клавиатура не
        // выталкивает поле наверх, а нажимает на него снизу.
        val metrics = resources.displayMetrics
        root.layoutParams = root.layoutParams.apply {
            height = (metrics.heightPixels * 0.82).toInt()
        }
        val finish: () -> Unit = {
            source.setText(input.text)
            updatePromptBudget()
            updateSitesSummary()
            sheet.dismiss()
        }
        doneBtn.setOnClickListener { finish() }
        cancelBtn.setOnClickListener { sheet.dismiss() }
        sheet.show()
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        input.requestFocus()
    }

    private fun resolveColor(attr: Int): Int {
        val tv = TypedValue()
        if (!theme.resolveAttribute(attr, tv, true)) return 0x212121
        // Тема может отдать не literal-цвет, а ресурс ColorStateList:
        // тогда data содержит ID ресурса, а не цвет — грузимresource.
        if (tv.resourceId != 0) {
            return runCatching { ContextCompat.getColor(this, tv.resourceId) }
                .getOrDefault(tv.data)
        }
        return tv.data
    }

    /** Полноэкранный просмотр длинного текста (журнал/логи). */
    private fun showFullscreenText(
        title: String,
        text: String,
        copyable: Boolean = false,
        shareable: Boolean = false
    ) {
        val body = TextView(this).apply {
            this.text = text.ifBlank { "—" }
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                body,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(R.string.lab_close_btn, null)
            .apply {
                if (copyable) {
                    setNeutralButton(R.string.lab_copy_btn) { _, _ ->
                        ClipboardUtils.copy(this@LabActivity, text, title)
                    }
                }
                if (shareable) {
                    setNegativeButton(R.string.lab_share_btn) { _, _ ->
                        shareText(title, text)
                    }
                }
            }
            .create()
        dialog.setOnShowListener {
            dialog.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
        }
        dialog.show()
    }

    /**
     * «Поделиться» журналом подбора: пишем файл в cache/logs и отдаём его
     * через FileProvider (см. [ExportUtils] и res/xml/file_paths.xml). Полный
     * лог не режется лимитом Binder EXTRA_TEXT и читается с телефона как
     * обычный .txt — без uiautomator-дампов.
     */
    private fun shareText(title: String, text: String) {
        try {
            val file = ExportUtils.writeLog(this, "lab", text)
            ExportUtils.shareFile(this, title, file)
            appendLog("Лог экспортирован: ${file.absolutePath}")
        } catch (e: Exception) {
            Toast.makeText(this, "Экспорт не удался: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startRunLog(cfg: LabConfig) {
        synchronized(runLog) {
            runLog.setLength(0)
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            runLog.append("════════════ AI LAB ════════════\n")
            runLog.append("Время: $now\n")
            runLog.append("Версия: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            runLog.append("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
            runLog.append("LLM: ${cfg.baseUrl}  model=${cfg.model.ifBlank { "auto" }}\n")
            runLog.append("Параметры API: ${cfg.llmParams.describe()}\n")
            runLog.append(
                "Подбор: раундов=${cfg.rounds}, повторов=${cfg.repeats}, " +
                    "кандидатов=${cfg.maxCandidates}, параллельно=${cfg.concurrency}, " +
                    "таймаут=${cfg.timeoutSec} с, ответ LLM=${cfg.llmTimeoutSec} с, " +
                    "контекст=${cfg.contextTokens}, max_tokens=${cfg.maxTokens}\n"
            )
            runLog.append("LLM: ${LabNetwork.targetLabel(cfg.llmNetwork)}\n")
            runLog.append("Сайты (${cfg.sites.size}): ${cfg.sites.joinToString(", ")}\n")
            runLog.append(
                "Стратегии: база=" + (if (cfg.useBaseStrategies) cfg.baseStrategies.size else "выкл") +
                    ", свои=" + (if (cfg.useOwnStrategies) cfg.strategies.size else "выкл") + "\n"
            )
            runLog.append("════════════════════════════════\n")
        }
    }

    private fun saveRunLog() {
        val snapshot = synchronized(runLog) { runLog.toString() }
        if (snapshot.isBlank()) return
        runCatching {
            LabStore(applicationContext).saveLog(snapshot)
        }
    }

    /**
     * Технический лог пишется в буфер прогона (файл сохраняется в конце и
     * доступен по кнопке «Отчёт»). В UI строки уходят только в журнал
     * подбора: отдельный TextView с полным логом на каждом прогоне — лишняя
     * нагрузка на main-thread (перераскладка 100k+ символов на каждую строку).
     */
    private fun appendLog(line: String) {
        // Вызывается и из main, и из Dispatchers.IO (LlmClient.onLog) — буфер общий.
        synchronized(runLog) { runLog.append(line).append('\n') }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            journal.addLine(line)
        }
    }

    // -------------------------------------------------------------- настройки

    private fun loadPrefs() {
        baseUrl.setText(prefs.getString("base_url", "http://127.0.0.1:1234/v1"))
        apiKey.setText(prefs.getString("api_key", ""))
        setModels(emptyList())

        rounds.setText(prefs.getString("rounds", "3"))
        repeats.setText(prefs.getString("repeats", "2"))
        timeout.setText(prefs.getString("timeout", "6"))
        candidates.setText(prefs.getString("candidates", "10"))
        patience.setText(prefs.getString("patience", "2"))
        concurrency.setText(prefs.getString("concurrency", "8"))
        maxTokens.setText(prefs.getString("max_tokens", "1200"))
        contextTokens.setText(prefs.getString("context_tokens", "8192"))
        llmTimeout.setText(prefs.getString("llm_timeout", "300"))
        autoApply.isChecked = prefs.getBoolean("auto_apply", true)
        reuseBaseline.isChecked = prefs.getBoolean("reuse_baseline", true)
        useKnowledge.isChecked = prefs.getBoolean("use_knowledge", true)
        knowledgeBase.setText(
            prefs.getString("knowledge_base", null) ?: PromptBuilder.defaultKnowledge()
        )
        useSystemPrompt.isChecked = prefs.getBoolean("use_system_prompt", true)
        systemPromptInput.setText(
            prefs.getString("system_prompt", null) ?: PromptBuilder.defaultSystemPrompt()
        )
        useSession.isChecked = prefs.getBoolean("use_session", true)
        detailedAnalysis.isChecked = prefs.getBoolean("detailed_analysis", false)
        // A10-2: память — если «memory_text» уже сохранён (даже пустой: пользователь
        // очистил поле — это должно пережить перезапуск), берём его; иначе память
        // последнего прогона из LabStore (memory.txt).
        useMemory.isChecked = prefs.getBoolean("use_memory", true)
        val savedMemory = if (prefs.contains("memory_text")) {
            prefs.getString("memory_text", "").orEmpty()
        } else {
            runCatching { LabStore(this).loadMemoryText() }.getOrDefault("")
        }
        memoryView.setText(savedMemory)
        updateSystemPromptEnabled()

        select(
            scanModeSpinner, scanOptions,
            runCatching { ScanMode.valueOf(prefs.getString("scan_mode", "")!!) }
                .getOrDefault(ScanMode.BOTH)
        )
        select(
            llmNetSpinner, llmOptions,
            runCatching { NetTarget.valueOf(prefs.getString("llm_net", "")!!) }
                .getOrDefault(NetTarget.AUTO)
        )
        select(
            testNetSpinner, testOptions,
            runCatching { NetTarget.valueOf(prefs.getString("test_net", "")!!) }
                .getOrDefault(NetTarget.SYSTEM)
        )
        bringUpBox.isChecked = prefs.getBoolean("bring_up", true)
        updateNetSummary()

        // Один раз чистим поле «Сайты» после перехода на выбор наборов:
        // по умолчанию оно должно быть пустым.
        if (!prefs.getBoolean("sites_v2", false)) {
            sites.setText("")
            prefs.edit { putBoolean("sites_v2", true) }
        } else {
            sites.setText(prefs.getString("sites", ""))
        }
        // Раньше после базового прогона приложение само записывало топ в свои
        // стратегии и снимало галочку базы. Из-за этого следующий запуск шёл
        // не по всем 24 строкам proxytest_strategies.list. Возвращаем базу.
        if (!prefs.getBoolean("base_strategies_autoswitch_fixed", false)) {
            prefs.edit {
                putBoolean("use_base_strategies", true)
                putBoolean("use_own_strategies", false)
                putBoolean("base_strategies_autoswitch_fixed", true)
            }
        }
        strategies.setText(prefs.getString("strategies", ""))

        selectedPresets.clear()
        selectedPresets.addAll(prefs.getStringSet("site_presets", emptySet()).orEmpty())
        useOwnSites.isChecked = prefs.getBoolean("use_own_sites", false)
        // Первый запуск без выбора: предвыбираем первый пресет, иначе «Старт»
        // остаётся задизейбленным без объяснения (гейт effectiveSites) и
        // пользователь должен догадаться нажать «Выбрать наборы сайтов».
        if (selectedPresets.isEmpty() && !useOwnSites.isChecked && sites.text.isNullOrBlank()) {
            presets.firstOrNull()?.let { selectedPresets.add(it.second) }
        }
        useBaseStrategies.isChecked = prefs.getBoolean("use_base_strategies", true)
        useOwnStrategies.isChecked = prefs.getBoolean("use_own_strategies", false)

        paramTemperatureCb.isChecked = prefs.getBoolean("p_temperature_on", true)
        paramTemperature.setText(prefs.getString("p_temperature", "0.2"))
        paramTopPCb.isChecked = prefs.getBoolean("p_top_p_on", false)
        paramTopP.setText(prefs.getString("p_top_p", "1.0"))
        paramPresenceCb.isChecked = prefs.getBoolean("p_presence_on", false)
        paramPresence.setText(prefs.getString("p_presence", "0"))
        paramFrequencyCb.isChecked = prefs.getBoolean("p_frequency_on", false)
        paramFrequency.setText(prefs.getString("p_frequency", "0"))
        paramSeedCb.isChecked = prefs.getBoolean("p_seed_on", false)
        paramSeed.setText(prefs.getString("p_seed", "42"))
        paramReasoningCb.isChecked = prefs.getBoolean("p_reasoning_on", false)
        paramReasoning.setSelection(
            LlmParams.REASONING_LEVELS.indexOf(prefs.getString("p_reasoning", "none")).coerceAtLeast(0)
        )
        paramServiceTierCb.isChecked = prefs.getBoolean("p_service_tier_on", false)
        paramServiceTier.setSelection(
            LlmParams.SERVICE_TIERS.indexOf(prefs.getString("p_service_tier", "auto")).coerceAtLeast(0)
        )
        paramStopCb.isChecked = prefs.getBoolean("p_stop_on", false)
        paramStop.setText(prefs.getString("p_stop", ""))
        paramUserCb.isChecked = prefs.getBoolean("p_user_on", false)
        paramUser.setText(prefs.getString("p_user", ""))
        paramResponseJson.isChecked = prefs.getBoolean("p_response_json", true)
        paramStream.isChecked = prefs.getBoolean("p_stream", false)

        updateParamEnabled()
        updateSitesSummary()
    }

    private fun savePrefs() {
        prefs.edit {
            putString("base_url", baseUrl.text.toString().trim())
            putString("model", currentModel())
            putString("api_key", apiKey.text.toString().trim())
            putString("rounds", rounds.text.toString().trim())
            putString("repeats", repeats.text.toString().trim())
            putString("timeout", timeout.text.toString().trim())
            putString("candidates", candidates.text.toString().trim())
            putString("patience", patience.text.toString().trim())
            putString("concurrency", concurrency.text.toString().trim())
            putString("max_tokens", maxTokens.text.toString().trim())
            putString("context_tokens", contextTokens.text.toString().trim())
            putString("llm_timeout", llmTimeout.text.toString().trim())
            putBoolean("auto_apply", autoApply.isChecked)
            putBoolean("reuse_baseline", reuseBaseline.isChecked)
            putBoolean("use_knowledge", useKnowledge.isChecked)
            putString("knowledge_base", knowledgeBase.text.toString())
            putBoolean("use_system_prompt", useSystemPrompt.isChecked)
            putString("system_prompt", systemPromptInput.text.toString())
            putBoolean("use_session", useSession.isChecked)
            putBoolean("detailed_analysis", detailedAnalysis.isChecked)
            putBoolean("use_memory", useMemory.isChecked)
            putString("memory_text", memoryView.text.toString())
            putString("scan_mode", selected(scanModeSpinner, scanOptions, ScanMode.BOTH).name)
            putString("llm_net", selected(llmNetSpinner, llmOptions, NetTarget.AUTO).name)
            putString("test_net", selected(testNetSpinner, testOptions, NetTarget.SYSTEM).name)
            putBoolean("bring_up", bringUpBox.isChecked)
            putString("sites", sites.text.toString())
            putString("strategies", strategies.text.toString())
            putStringSet("site_presets", selectedPresets.toSet())
            putBoolean("use_own_sites", useOwnSites.isChecked)
            putBoolean("use_base_strategies", useBaseStrategies.isChecked)
            putBoolean("use_own_strategies", useOwnStrategies.isChecked)

            putBoolean("p_temperature_on", paramTemperatureCb.isChecked)
            putString("p_temperature", paramTemperature.text.toString().trim())
            putBoolean("p_top_p_on", paramTopPCb.isChecked)
            putString("p_top_p", paramTopP.text.toString().trim())
            putBoolean("p_presence_on", paramPresenceCb.isChecked)
            putString("p_presence", paramPresence.text.toString().trim())
            putBoolean("p_frequency_on", paramFrequencyCb.isChecked)
            putString("p_frequency", paramFrequency.text.toString().trim())
            putBoolean("p_seed_on", paramSeedCb.isChecked)
            putString("p_seed", paramSeed.text.toString().trim())
            putBoolean("p_reasoning_on", paramReasoningCb.isChecked)
            putString("p_reasoning", LlmParams.REASONING_LEVELS.getOrElse(paramReasoning.selectedItemPosition) { "none" })
            putBoolean("p_service_tier_on", paramServiceTierCb.isChecked)
            putString("p_service_tier", LlmParams.SERVICE_TIERS.getOrElse(paramServiceTier.selectedItemPosition) { "auto" })
            putBoolean("p_stop_on", paramStopCb.isChecked)
            putString("p_stop", paramStop.text.toString())
            putBoolean("p_user_on", paramUserCb.isChecked)
            putString("p_user", paramUser.text.toString())
            putBoolean("p_response_json", paramResponseJson.isChecked)
            putBoolean("p_stream", paramStream.isChecked)
        }
    }

    private fun setModels(ids: List<String>) {
        modelIds.clear()
        modelIds.add("")
        modelIds.addAll(ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct())

        val labels = ArrayList<String>()
        labels.add(if (modelIds.size > 1) "auto — доступно ${modelIds.size - 1}" else "auto — модель по умолчанию")
        for (i in 1 until modelIds.size) labels.add(modelIds[i])

        modelAdapter.clear()
        modelAdapter.addAll(labels)
        modelAdapter.notifyDataSetChanged()

        val saved = prefs.getString("model", "").orEmpty()
        val index = modelIds.indexOf(saved)
        if (index > 0) modelSpinner.setSelection(index) else modelSpinner.setSelection(0)
    }

    private fun currentModel(): String {
        val pos = modelSpinner.selectedItemPosition
        return if (pos in 1 until modelIds.size) modelIds[pos] else ""
    }

    private fun loadPresetList(): List<Pair<String, String>> {
        val files = runCatching { assets.list("")?.toList() }.getOrNull().orEmpty()
            .filter { it == "lab_sites.txt" || it.endsWith(".sites") }
        val order = listOf(
            "lab_sites.txt",
            "proxytest_youtube.sites",
            "proxytest_youtube_zapret.sites",
            "proxytest_social.sites",
            "proxytest_googlevideo.sites",
            "proxytest_general.sites",
            "proxytest_cloudflare.sites",
            "proxytest_telegram.sites",
            "proxytest_telegram_soundcloud.sites",
            "proxytest_discord.sites",
            "proxytest_turkiye.sites"
        )
        return files.sortedBy { file -> order.indexOf(file).let { if (it < 0) 99 else it } }
            .map { file -> prettyPreset(file) to file }
    }

    private fun prettyPreset(file: String): String = when (file) {
        "lab_sites.txt" -> "Мобильный (YouTube + Instagram + TG + SC)"
        "proxytest_youtube.sites" -> "YouTube"
        "proxytest_youtube_zapret.sites" -> "YouTube (zapret)"
        "proxytest_social.sites" -> "Соцсети"
        "proxytest_googlevideo.sites" -> "Google Video"
        "proxytest_general.sites" -> "Общие"
        "proxytest_cloudflare.sites" -> "Cloudflare"
        "proxytest_telegram.sites" -> "Telegram"
        "proxytest_telegram_soundcloud.sites" -> "Telegram + SoundCloud"
        "proxytest_discord.sites" -> "Discord"
        "proxytest_turkiye.sites" -> "Турция"
        else -> file.removeSuffix(".sites").removePrefix("proxytest_")
    }

    // Базовые сиды: asset-список с раскрытием {blob:}/{listfile:}-макросов и
    // дедупом по нормализованной строке — ровно тот набор, что видит движок.
    private fun loadBaseStrategies(): List<String> = SeedLoader.bundled(this)

    // ------------------------------------------------------------------ утилиты

    private fun readAsset(name: String): String = runCatching {
        assets.open(name).bufferedReader().use { it.readText() }
    }.getOrDefault("")

    private fun <T> setupSpinner(spinner: Spinner, options: List<Pair<T, String>>) {
        spinner.adapter = ArrayAdapter(
            this,
            R.layout.lab_spinner_item,
            options.map { it.second }
        ).apply { setDropDownViewResource(R.layout.lab_spinner_dropdown_item) }
    }

    private fun <T> selected(spinner: Spinner, options: List<Pair<T, String>>, def: T): T =
        options.getOrNull(spinner.selectedItemPosition)?.first ?: def

    private fun <T> select(spinner: Spinner, options: List<Pair<T, String>>, value: T) {
        val index = options.indexOfFirst { it.first == value }
        if (index >= 0) spinner.setSelection(index)
    }

    private fun number(field: EditText, def: Int, min: Int, max: Int): Int =
        field.text.toString().toIntOrNull()?.coerceIn(min, max) ?: def

    private fun decimal(field: EditText, def: Double): Double =
        field.text.toString().replace(',', '.').toDoubleOrNull() ?: def

    private fun pct(v: Double): String = "${(v * 100).toInt()}%"

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (job?.isActive == true) {
            AlertDialog.Builder(this)
                .setTitle("Остановить подбор?")
                .setPositiveButton("Остановить и выйти") { _, _ ->
                    stop()
                    finish()
                }
                .setNegativeButton("Продолжить", null)
                .show()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        LabNotifications.cancel(this)
        super.onDestroy()
    }
}
