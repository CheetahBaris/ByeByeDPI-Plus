package io.github.romanvht.byedpi.lab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
 * сети, которую надо проверить. В отличие от источника (ByeByeDPI-x-tg-ai)
 * здесь НЕТ привязки трафика всего приложения: в этом форке весь тестовый
 * трафик идёт через VPN-туннель, поэтому сеть для LLM выбирается точечно —
 * через [openConnection]/[bindSocket] с [llmNetwork].
 *
 * Здесь:
 *  - [connectivity] — какая сеть активна сейчас;
 *  - [llmNetwork] + [openConnection] + [bindSocket] — привязка запросов к
 *    модели к нужной сети, не трогая остальной трафик;
 *  - [lanPrefixes] / [gateways] — подсказки для поиска LLM-сервера в LAN.
 */
object LabNetwork {

    /** Сеть, через которую ходить к LLM (выбирает пользователь). null = как у системы. */
    @Volatile
    var llmNetwork: Network? = null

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