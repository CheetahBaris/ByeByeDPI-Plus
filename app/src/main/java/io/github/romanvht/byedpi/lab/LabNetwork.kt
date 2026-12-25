package io.github.romanvht.byedpi.lab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLConnection
import kotlin.coroutines.resume

/**
 * Сетевая часть лаборатории.
 *
 * Телефон может быть одновременно в Wi-Fi (где живёт LM Studio) и в мобильной
 * сети, которую надо проверить. Part G: probe-side сеть выбирается spinнером
 * «Сеть тестов» — [bindAppProcess] привязывает процесс приложения (и процесс
 * движка через [io.github.romanvht.byedpi.services.NativeEngine.setNetwork])
 * к тестовой сети, [acquire]/[release] умеют поднимать сеть запросом.
 * LLM-сторона выбирается точечно — через [openConnection]/[bindSocket] с
 * [llmNetwork], не трогая остальной трафик.
 *
 * Здесь:
 *  - [connectivity] — какая сеть активна сейчас;
 *  - [llmNetwork] + [openConnection] + [bindSocket] — привязка запросов к
 *    модели к нужной сети, не трогая остальной трафик;
 *  - [bindAppProcess] + [acquire] + [release] — probe-side сеть (Part G);
 *  - [lanPrefixes] / [gateways] — подсказки для поиска LLM-сервера в LAN.
 */
object LabNetwork {

    /** Сеть, через которую ходить к LLM (выбирает пользователь). null = как у системы. */
    @Volatile
    var llmNetwork: Network? = null

    /** Сети, поднятые запросом [acquire] — колбэки снимаем в [release]. */
    private val holds = LinkedHashMap<Network, ConnectivityManager.NetworkCallback>()

    /** Сколько ждать подъёма сети через requestNetwork. */
    private const val REQUEST_TIMEOUT_MS = 6_000L

    /** Что видит система прямо сейчас (без привязки). */
    data class NetworkInfo(
        val type: String,
        val validated: Boolean,
        val ipv4: List<String>,
        val gateway: String?,
    )

    fun connectivity(ctx: Context): NetworkInfo? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Мобильная сеть"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Другая сеть"
        }
        val ipv4 = interfacesIPv4().map { it.hostAddress ?: "" }.filter { it.isNotEmpty() }
        val gateway = runCatching {
            cm.getLinkProperties(network)?.routes
                ?.firstOrNull { it.gateway != null }?.gateway?.hostAddress
        }.getOrNull()
        return NetworkInfo(
            type = type,
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            ipv4 = ipv4,
            gateway = gateway,
        )
    }

    /**
     * То же, что [connectivity], но ждёт появления сети до [timeoutMs].
     * null — сети так и не появилось.
     */
    suspend fun connectivityAsync(ctx: Context, timeoutMs: Long): NetworkInfo? =
        withTimeoutOrNull(timeoutMs) {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@withTimeoutOrNull null
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(connectivity(ctx))
                    }

                    override fun onLost(network: Network) {
                        if (cont.isActive) cont.resume(connectivity(ctx))
                    }
                }
                val registered = runCatching { cm.registerNetworkCallback(request, callback) }.isSuccess
                if (!registered) {
                    if (cont.isActive) cont.resume(connectivity(ctx))
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
                // Если сеть уже есть — разбудим колбэк сами.
                cm.activeNetwork?.let { callback.onAvailable(it) }
            }
        }

    /**
     * Соединение, привязанное к [network] (или к сети по умолчанию, если null).
     * Привязка не ломает остальной трафик приложения.
     */
    fun openConnection(network: Network?, url: URL): URLConnection {
        if (network != null) {
            try {
                return network.openConnection(url)
            } catch (_: Exception) {
                // привязка не удалась — падаем на обычное соединение
            }
        }
        return url.openConnection()
    }

    /** Привязать уже открытый сокет (например, для сырого TCP-теста). */
    fun bindSocket(socket: Socket, network: Network?): Boolean {
        if (network == null) return false
        return runCatching { network.bindSocket(socket) }.isSuccess
    }

    /** Префиксы локальных /24-сетей — по ним сканируем LAN в поисках LM Studio. */
    fun lanPrefixes(): List<String> {
        val seen = linkedSetOf<String>()
        for (addr in interfacesIPv4()) {
            val parts = addr.address.joinToString(".") { (it.toInt() and 0xFF).toString() }
            val prefix = parts.substringBeforeLast('.', "")
            if (prefix.isNotEmpty()) seen += prefix
        }
        // Запасные варианты, если адаптеры недоступны (эмулятор и т.п.).
        if (seen.isEmpty()) seen += listOf("10.0.2", "10.0.3", "192.168")
        return seen.toList()
    }

    /** Шлюз активной сети — LM Studio часто висит на машине рядом с роутером. */
    fun gateways(ctx: Context): List<String> {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return emptyList()
        val gw = runCatching {
            cm.activeNetwork?.let { cm.getLinkProperties(it) }
                ?.routes?.firstOrNull { it.gateway != null }?.gateway?.hostAddress
        }.getOrNull()
        return listOfNotNull(gw)
    }

    /** ConnectivityManager (или null, если сервис недоступен). */
    fun manager(ctx: Context): ConnectivityManager? =
        ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /**
     * Привязывает текущий процесс к сети (null — вернуть системную по умолчанию).
     * Лаборатория использует это, чтобы тестовый трафик (DNS и прямые
     * соединения) уходил в выбранную тестовую сеть, а не в Wi-Fi по умолчанию.
     *
     * F3: отказ не глотается молча — при false [log] получает диагностику
     * сети (валидность, доступность, VALIDATED, транспорт). Разрешения для
     * привязки не нужны — старый текст «проверь разрешения» был misleading.
     */
    fun bindAppProcess(
        ctx: Context,
        network: Network?,
        log: ((String) -> Unit)? = null
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val cm = manager(ctx) ?: return false
        val ok = runCatching { cm.bindProcessToNetwork(network) }.getOrElse {
            log?.invoke("bindProcessToNetwork: исключение ${it.message ?: it.javaClass.simpleName}")
            false
        }
        if (!ok && network != null) {
            val caps = cm.getNetworkCapabilities(network)
            log?.invoke(
                "bindProcessToNetwork вернул false: сеть=${label(cm, network)}, " +
                    "VALIDATED=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true}, " +
                    "присутствует в системе=${cm.allNetworks.any { it == network }}"
            )
        }
        return ok
    }

    /**
     * Находит уже активную сеть нужного типа (без попыток её поднять).
     * Используется LLM-стороной ([llmNetwork]) и как первый шаг [acquire].
     */
    fun find(ctx: Context, target: NetTarget): Network? {
        val cm = manager(ctx) ?: return null
        val all = cm.allNetworks.toList()
        return when (target) {
            NetTarget.SYSTEM -> cm.activeNetwork
            NetTarget.AUTO -> cm.activeNetwork ?: all.firstOrNull { usable(cm, it) }
            NetTarget.WIFI -> pick(cm, all, NetworkCapabilities.TRANSPORT_WIFI)
            NetTarget.CELLULAR -> pick(cm, all, NetworkCapabilities.TRANSPORT_CELLULAR)
            NetTarget.ETHERNET -> pick(cm, all, NetworkCapabilities.TRANSPORT_ETHERNET)
            NetTarget.USB -> null
        }
    }

    /**
     * Находит сеть нужного типа; если её нет и [bringUp] включён — пытается
     * поднять запросом (requestNetwork) и ждёт появления до [REQUEST_TIMEOUT_MS].
     * null — сеть не найдена и не поднялась. Поднятые сети снимаем в [release].
     */
    suspend fun acquire(ctx: Context, target: NetTarget, bringUp: Boolean): Network? {
        find(ctx, target)?.let { return it }
        if (!bringUp) return null
        val transport = when (target) {
            NetTarget.WIFI -> NetworkCapabilities.TRANSPORT_WIFI
            NetTarget.CELLULAR -> NetworkCapabilities.TRANSPORT_CELLULAR
            NetTarget.ETHERNET -> NetworkCapabilities.TRANSPORT_ETHERNET
            else -> return null // SYSTEM/AUTO/USB: поднимать нечего
        }
        val cm = manager(ctx) ?: return null
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        // Aудит 4.1: holds пишутся из потока connectivity-колбэков и из потока
                        // корутины (:247), читаются/чилятся в release() — нужна синхронизация.
                        synchronized(holds) { holds[network] = this }
                        if (cont.isActive) cont.resume(network)
                    }

                    override fun onUnavailable() {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                val registered = runCatching { cm.requestNetwork(request, callback) }.isSuccess
                if (!registered) {
                    if (cont.isActive) cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
                // Сеть могла уже подняться к моменту регистрации колбэка.
                find(ctx, target)?.let { callback.onAvailable(it) }
            }
        }
    }

    /** Снимает регистрацию всех сетей, поднятых [acquire]. */
    fun release(ctx: Context) {
        val cm = manager(ctx) ?: return
        // Снимок под блокировкой; unregisterNetworkCallback — binder-вызов, вне блокировки.
        val snapshot = synchronized(holds) { holds.values.toList().also { holds.clear() } }
        snapshot.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
    }

    /**
     * Выбирает сеть нужного транспорта.
     *
     * Для мобильной сети обязателен интернет (у LTE есть IMS-сеть без него),
     * а для Wi-Fi/Ethernet интернет не обязателен: LM Studio может жить в
     * локальной сети без выхода в интернет.
     */
    private fun pick(
        cm: ConnectivityManager,
        networks: List<Network>,
        transport: Int
    ): Network? {
        val candidates = networks.filter { has(cm, it, transport) }
        return candidates.firstOrNull { validated(cm, it) }
            ?: candidates.firstOrNull { !isLocalOnly(cm, it) }
            ?: candidates.firstOrNull()
    }

    private fun isLocalOnly(cm: ConnectivityManager, network: Network): Boolean =
        cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true

    private fun usable(cm: ConnectivityManager, network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun validated(cm: ConnectivityManager, network: Network): Boolean =
        cm.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    private fun has(cm: ConnectivityManager, network: Network, transport: Int): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (!caps.hasTransport(transport)) return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        // Мобильная сеть без интернета бесполезна для тестов: у LTE есть
        // IMS-сеть без NET_CAPABILITY_INTERNET, её брать не надо.
        if (transport == NetworkCapabilities.TRANSPORT_CELLULAR &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) return false
        return true
    }

    /**
     * Адрес ведёт на сам телефон (локальный LLM-сервер или adb reverse).
     * Для таких адресов привязка к Wi-Fi/LTE не нужна.
     */
    fun isLoopbackUrl(raw: String): Boolean {
        val s = raw.trim().let {
            if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it"
        }
        val host = runCatching { URL(s).host }.getOrNull()
            ?.trim('[', ']')
            ?.lowercase()
            ?: return false
        return host == "localhost" || host == "127.0.0.1" ||
            host == "::1" || host == "0.0.0.0"
    }

    fun targetLabel(target: NetTarget): String = when (target) {
        NetTarget.AUTO -> "авто"
        NetTarget.SYSTEM -> "как в системе"
        NetTarget.WIFI -> "Wi-Fi"
        NetTarget.CELLULAR -> "мобильная сеть"
        NetTarget.ETHERNET -> "Ethernet / USB-модем"
        NetTarget.USB -> "USB / локально (127.0.0.1)"
    }

    fun label(ctx: Context, network: Network?): String {
        val cm = manager(ctx) ?: return "?"
        return label(cm, network)
    }

    /** Человекочитаемое описание сетей для лога. */
    fun describe(ctx: Context): List<String> {
        val cm = manager(ctx) ?: return listOf("ConnectivityManager недоступен")
        val out = ArrayList<String>()
        val active = cm.activeNetwork
        out.add("По умолчанию: ${label(cm, active)}")
        for (network in cm.allNetworks) {
            if (network == active) continue
            out.add("Доступна: ${label(cm, network)}")
        }
        return out
    }

    private fun label(cm: ConnectivityManager, network: Network?): String {
        if (network == null) return "нет"
        val caps = cm.getNetworkCapabilities(network)
        val lp = cm.getLinkProperties(network)
        val transports = ArrayList<String>()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports.add("Wi-Fi")
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports.add("мобильная")
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports.add("ethernet")
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) transports.add("VPN")
        val addresses = lp?.linkAddresses
            ?.mapNotNull { it.address.hostAddress }
            ?.filter { !it.contains(':') }
            .orEmpty()
        return buildString {
            append(transports.joinToString("+").ifEmpty { "сеть" })
            if (addresses.isNotEmpty()) append(' ').append(addresses.joinToString(", "))
        }
    }

    /** Короткое описание сети для UI. */
    fun describe(n: NetworkInfo?): String = when {
        n == null -> "нет данных"
        n.ipv4.isEmpty() -> "${n.type}, IP не определён"
        else -> "${n.type}, IP ${n.ipv4.joinToString()}${if (n.validated) "" else " (без интернета)"}"
    }

    private fun interfacesIPv4(): List<Inet4Address> {
        val out = mutableListOf<Inet4Address>()
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                runCatching {
                    ni.inetAddresses?.toList()?.forEach { a ->
                        if (a is Inet4Address && !a.isLoopbackAddress) out += a
                    }
                }
            }
        }
        return out
    }
}