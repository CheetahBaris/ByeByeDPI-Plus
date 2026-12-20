package io.github.romanvht.byedpi.lab

import android.content.Context
import android.net.Network
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Поиск сервера LLM (LM Studio, PocketPal и другие OpenAI-совместимые серверы).
 *
 * Четыре режима ([ScanMode]):
 *  - [ScanMode.LOCAL] — проверяется ровно тот адрес, который введён в поле
 *    «Адрес API» (локальный сервер на телефоне, нестандартный порт/путь);
 *  - [ScanMode.USB]  — только 127.0.0.1: если сделан `adb reverse tcp:1234 tcp:1234`,
 *    сервер доступен по кабелю и сеть для этого не нужна;
 *  - [ScanMode.WIFI] — только локальная сеть: шлюз, /24-подсети Wi-Fi/Ethernet,
 *    типовые адреса хотспотов и 127.0.0.1 (сервер на самом телефоне);
 *  - [ScanMode.BOTH] — Wi-Fi (включая 127.0.0.1) и USB (по умолчанию).
 *
 * Порт из поля «Адрес API» (если задан) добавляется к сканируемым портам во
 * всех режимах, а его хост — к хостам Wi-Fi/BOTH-ветки: сервер на нестандартном
 * порту или в другой подсети находится сканом, а не только режимом LOCAL.
 *
 * Если передан [network] (Wi-Fi), TCP-пробы и запросы `/v1/models` привязываются
 * к этой сети — иначе при активной мобильной сети сканирование уйдёт не туда.
 * Для [ScanMode.LOCAL] привязка не используется.
 *
 * Отличие от источника (ByeByeDPI-x-tg-ai): [LabNetwork.gateways] и
 * [LabNetwork.lanPrefixes] в этом форке не принимают явную сеть — они берут
 * активную сеть системы. Привязка к [network] сохраняется для TCP-проб и
 * `/v1/models`-запросов через [LabNetwork.bindSocket]/[LabNetwork.openConnection].
 */
object LlmDiscovery {

    data class Found(
        val url: String,
        val host: String,
        val models: List<String>,
        val isGateway: Boolean = false,
        val viaUsb: Boolean = false,
        val onDevice: Boolean = false,
        /** Фактический TCP-порт сервера (для отображения «host:port»). */
        val port: Int = 0
    )

    private const val USB_HOST = "127.0.0.1"

    /** Стандартные порты: 1234 — LM Studio, 8080 — PocketPal. */
    private val DEFAULT_PORTS = listOf(1234, 8080)

    /**
     * Разбирает host:port из адреса поля «Адрес API» (для скана и логов).
     * localhost → 127.0.0.1; порт по умолчанию — 80/443. null — если не парсится.
     */
    fun parseEndpoint(rawUrl: String?): Pair<String, Int>? {
        val normalized = LlmClient.normalizeBaseUrl(rawUrl.orEmpty())
        val url = runCatching { URL(normalized) }.getOrNull() ?: return null
        val host = url.host.trim('[', ']').lowercase()
            .let { if (it == "localhost" || it == "0.0.0.0" || it == "::1") USB_HOST else it }
        if (host.isBlank()) return null
        val port = if (url.port > 0) url.port else if (url.protocol == "https") 443 else 80
        return host to port
    }

    /**
     * Порты сканирования: стандартные + порт из поля «Адрес API»
     * (нестандартный порт PocketPal/LM Studio должен попадать в скан,
     * а не только в режим «Локально»). Зеркалит расчёт scan() — если
     * вызывающий передаёт свои ports, передавай их сюда же для лога.
     */
    fun scanPortsFor(rawUrl: String?, ports: List<Int> = DEFAULT_PORTS): List<Int> =
        (ports.ifEmpty { listOf(1234) } + listOfNotNull(parseEndpoint(rawUrl)?.second)).distinct()

    private val COMMON_HOSTS = listOf(
        "192.168.43.1",   // Android hotspot
        "192.168.42.129", // Linux hotspot
        "192.168.137.1",  // Windows hotspot
        "192.168.1.1",
        "192.168.0.1",
        "172.20.10.1",    // iPhone hotspot
        "10.0.0.1"
    )

    suspend fun scan(
        ctx: Context,
        mode: ScanMode = ScanMode.BOTH,
        ports: List<Int> = DEFAULT_PORTS,
        timeoutMs: Int = 400,
        network: Network? = null,
        explicitUrl: String? = null,
        onProgress: (String) -> Unit = {}
    ): List<Found> = withContext(Dispatchers.IO) {
        if (mode == ScanMode.LOCAL) {
            return@withContext scanExplicit(explicitUrl, onProgress)
        }

        val useUsb = mode == ScanMode.BOTH || mode == ScanMode.USB
        val useWifi = mode == ScanMode.BOTH || mode == ScanMode.WIFI
        val endpoint = parseEndpoint(explicitUrl)
        // Порт endpoint'а всегда добавляется к пробам: сервер PocketPal/LM Studio
        // на нестандартном порту (например, 47832) иначе просто не находится —
        // скан смотрел только 1234/8080.
        val scanPorts = (ports.ifEmpty { listOf(1234) } +
            listOfNotNull(endpoint?.second)).distinct()

        val gateways = if (useWifi) LabNetwork.gateways(ctx) else emptyList()
        val prefixes = if (useWifi) LabNetwork.lanPrefixes() else emptyList()

        val lanHosts = LinkedHashSet<String>()
        if (useWifi) {
            lanHosts.addAll(gateways)
            for (prefix in prefixes) {
                for (i in 1..254) lanHosts.add("$prefix.$i")
            }
            lanHosts.addAll(COMMON_HOSTS)
            // Точный endpoint из поля «Адрес API» пробуется гарантированно: он может
            // быть в другой подсети или с *.local-именем — /24-префиксы его не поймут.
            endpoint?.let { lanHosts.add(it.first) }
        }

        val hosts = LinkedHashSet<String>()
        // 127.0.0.1 пробуется в обеих ветках: USB — adb reverse, Wi-Fi — сервер на
        // самом телефоне (PocketPal на телефоне; раньше в Wi-Fi-режиме недостижим).
        if (useUsb || useWifi) hosts.add(USB_HOST)
        hosts.addAll(lanHosts)

        if (hosts.isEmpty()) {
            onProgress("Нет сетей для сканирования: включи Wi-Fi или сделай adb reverse")
            return@withContext emptyList()
        }

        val portsLabel = scanPorts.joinToString("/")
        // Диагностика: через какую сеть идут пробы и что именно сканируется —
        // без этого вердикт «не найден» нельзя разобрать по логу.
        if (network != null) {
            onProgress("Сеть для проб: ${LabNetwork.label(ctx, network)}")
        } else {
            onProgress("Пробы уходят через сеть телефона по умолчанию (сеть не выбрана)")
        }
        if (useWifi) {
            onProgress(
                "Сканирую: префиксы ${prefixes.joinToString { "$it.0/24" }}" +
                    (if (gateways.isEmpty()) "" else ", шлюзы ${gateways.joinToString()}") +
                    ", порты $portsLabel"
            )
        }
        if (endpoint != null && !explicitUrl.isNullOrBlank()) {
            onProgress("Адрес из поля ${endpoint.first}:${endpoint.second} — тоже проверяю")
        }
        val hint = when {
            useUsb && useWifi -> "Проверяю USB и ${lanHosts.size} адресов локальной сети (порты $portsLabel)…"
            useUsb -> "Проверяю USB (127.0.0.1, порты $portsLabel)…"
            else -> "Проверяю ${hosts.size} адресов (локальная сеть + телефон, порты $portsLabel)…"
        }
        onProgress(hint)

        val gatewaySet = gateways.toSet()
        val semaphore = Semaphore(64)
        val bindFails = AtomicInteger()

        val found = coroutineScope {
            hosts.flatMap { host ->
                scanPorts.map { port ->
                    async {
                        semaphore.withPermit {
                            probe(host, port, timeoutMs, host in gatewaySet, network, useUsb, bindFails)
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }

        // Отказ привязки к выбранной сети означал, что пробы тихо уходили через
        // сеть по умолчанию — вердикт «не найден» может быть ложным.
        if (network != null && bindFails.get() > 0) {
            onProgress(
                "⚠ Привязка к выбранной сети не удалась для ${bindFails.get()} проб — " +
                    "они уходили через сеть по умолчанию. Если сервер не найден — " +
                    "проверь, что телефон в той же сети, где сервер LLM."
            )
        }

        found
            .distinctBy { it.url }
            .sortedWith(
                compareByDescending<Found> { it.onDevice }
                    .thenByDescending { it.models.isNotEmpty() }
                    .thenByDescending { it.viaUsb }
                    .thenByDescending { it.isGateway }
                    .thenBy { it.host }
            )
    }

    /**
     * Проверяет ровно тот адрес, который введён в поле подключения
     * (локальный сервер на телефоне, нестандартный порт, свой путь).
     */
    private fun scanExplicit(raw: String?, onProgress: (String) -> Unit): List<Found> {
        val normalized = LlmClient.normalizeBaseUrl(raw.orEmpty())
        val url = runCatching { URL(normalized) }.getOrNull()
        if (url == null || url.host.isNullOrBlank()) {
            onProgress("Некорректный адрес: $normalized")
            return emptyList()
        }
        val socketHost = url.host.trim('[', ']')
        val urlPort = if (url.port > 0) url.port else if (url.protocol == "https") 443 else 80
        onProgress("Проверяю $normalized …")
        val reachable = runCatching {
            Socket().use { it.connect(InetSocketAddress(socketHost, urlPort), 1500) }
        }.isSuccess
        if (!reachable) return emptyList()

        val models = fetchModels("$normalized/models", null) ?: emptyList()
        return listOf(
            Found(
                url = normalized,
                // url.host сохраняет скобки IPv6-литерала — корректный вид «host:port».
                host = url.host,
                port = urlPort,
                models = models,
                onDevice = true
            )
        )
    }

    private fun probe(
        host: String,
        port: Int,
        timeoutMs: Int,
        isGateway: Boolean,
        network: Network?,
        fromUsb: Boolean,
        bindFails: AtomicInteger
    ): Found? {
        val loopback = host == USB_HOST
        val reachable = runCatching {
            val socket = Socket()
            try {
                if (!loopback && network != null && !LabNetwork.bindSocket(socket, network)) {
                    // Проба тихо уйдёт через сеть по умолчанию — считаем отказы,
                    // в конце скана выдадим предупреждение (иначе вердикт
                    // «не найден» невозможно разобрать по логу).
                    bindFails.incrementAndGet()
                }
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            } finally {
                socket.close()
            }
        }.isSuccess
        if (!reachable) return null

        // IPv6-литералы в URL требуют скобок (http://[::1]:1234);
        // InetSocketAddress принимает и «голый» IPv6 — для connect скобки не нужны.
        val hostLiteral = if (host.contains(':')) "[$host]" else host
        val base = "http://$hostLiteral:$port"
        val models = fetchModels("$base/v1/models", network)
            ?: fetchModels("$base/models", network)
            ?: emptyList()

        return Found(
            url = "$base/v1",
            host = hostLiteral,
            port = port,
            models = models,
            isGateway = isGateway,
            viaUsb = loopback && fromUsb,
            onDevice = loopback
        )
    }

    private fun fetchModels(url: String, network: Network?): List<String>? {
        val conn = runCatching {
            LabNetwork.openConnection(network, URL(url)) as? HttpURLConnection
        }.getOrNull() ?: return null
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 1500
            conn.readTimeout = 2500
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code !in 200..299) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JsonParser.parseString(text).asJsonObject
            val arr = root.getAsJsonArray("data") ?: return emptyList()
            arr.mapNotNull { el ->
                el.takeIf { it.isJsonObject }?.asJsonObject?.get("id")
                    ?.takeIf { !it.isJsonNull }?.asString
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}