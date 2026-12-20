package io.github.romanvht.byedpi.data

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class GroupStats(
    val id: Int = 0,
    val calls: Int = 0,
    val fails: Int = 0,
    val pri: Int = 0,
    val comment: String = "",
) {
    val successRatePercent: Int
        get() {
            if (calls <= 0) return 100
            val ok = (calls - fails).coerceAtLeast(0)
            return ((ok * 100L) / calls).toInt().coerceIn(0, 100)
        }
}

data class AdviceStats(
    val torst: Int = 0,
    val tlsErr: Int = 0,
    val redirect: Int = 0,
    val connect: Int = 0,
    val ret: Int = 0,
)

data class EngineStats(
    val running: Boolean = false,
    val version: String = "",
    val totalTcp: Long = 0,
    val totalUdp: Long = 0,
    val ipCacheCount: Int = 0,
    val hostCacheCount: Int = 0,
    val hostCacheHits: Long = 0,
    val autoTtlCount: Int = 0,
    val autoTtlHits: Long = 0,
    val groups: List<GroupStats> = emptyList(),
    val advice: AdviceStats = AdviceStats(),
) {
    companion object {
        fun fromJson(json: String): EngineStats? {
            if (json.isBlank()) return null
            return try {
                val parsed = JsonParser.parseString(json)
                if (!parsed.isJsonObject) return null
                val obj = parsed.asJsonObject

                val groupsList = parseGroups(obj.get("groups"))
                val adviceStats = parseAdvice(obj.get("advice"))

                EngineStats(
                    running = obj.optBoolean("running", default = false),
                    version = obj.optString("version", default = ""),
                    totalTcp = obj.optLong("totalTcp", "total_tcp", "tcp", default = 0L),
                    totalUdp = obj.optLong("totalUdp", "total_udp", "udp", default = 0L),
                    ipCacheCount = obj.optInt("ipCacheCount", "ip_cache_count", "ip_cache", default = 0),
                    hostCacheCount = obj.optInt("hostCacheCount", "host_cache_count", "host_cache", default = 0),
                    hostCacheHits = obj.optLong("hostCacheHits", "host_cache_hits", default = 0L),
                    autoTtlCount = obj.optInt("autoTtlCount", "auto_ttl_count", "autottl_count", "auto_ttl", default = 0),
                    autoTtlHits = obj.optLong("autoTtlHits", "auto_ttl_hits", "autottl_hits", default = 0L),
                    groups = groupsList,
                    advice = adviceStats,
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseGroups(element: JsonElement?): List<GroupStats> {
            if (element == null || !element.isJsonArray) return emptyList()
            val result = mutableListOf<GroupStats>()
            for (item in element.asJsonArray) {
                if (!item.isJsonObject) continue
                val g = item.asJsonObject
                result += GroupStats(
                    id = g.optInt("id", default = 0),
                    calls = g.optInt("calls", "call_count", default = 0),
                    fails = g.optInt("fails", "fail_count", default = 0),
                    pri = g.optInt("pri", "priority", default = 0),
                    comment = g.optString("comment", "label", default = ""),
                )
            }
            return result
        }

        private fun parseAdvice(element: JsonElement?): AdviceStats {
            if (element == null || !element.isJsonObject) return AdviceStats()
            val a = element.asJsonObject
            return AdviceStats(
                torst = a.optInt("torst", default = 0),
                tlsErr = a.optInt("tls_err", "tlsErr", default = 0),
                redirect = a.optInt("redirect", default = 0),
                connect = a.optInt("connect", default = 0),
                ret = a.optInt("ret", default = 0),
            )
        }

        private fun JsonObject.firstPresent(vararg keys: String): JsonElement? {
            for (key in keys) {
                val el = get(key)
                if (el != null && !el.isJsonNull) return el
            }
            return null
        }

        private fun JsonObject.optBoolean(vararg keys: String, default: Boolean): Boolean {
            val el = firstPresent(*keys) ?: return default
            return try {
                if (el.isJsonPrimitive) {
                    val p = el.asJsonPrimitive
                    when {
                        p.isBoolean -> p.asBoolean
                        p.isNumber -> p.asInt != 0
                        p.isString -> p.asString.equals("true", ignoreCase = true) || p.asString == "1"
                        else -> default
                    }
                } else {
                    default
                }
            } catch (_: Exception) {
                default
            }
        }

        private fun JsonObject.optInt(vararg keys: String, default: Int): Int {
            val el = firstPresent(*keys) ?: return default
            return try {
                el.asInt
            } catch (_: Exception) {
                default
            }
        }

        private fun JsonObject.optLong(vararg keys: String, default: Long): Long {
            val el = firstPresent(*keys) ?: return default
            return try {
                el.asLong
            } catch (_: Exception) {
                default
            }
        }

        private fun JsonObject.optString(vararg keys: String, default: String): String {
            val el = firstPresent(*keys) ?: return default
            return try {
                el.asString
            } catch (_: Exception) {
                default
            }
        }
    }
}

object EngineStatsBridge {
    @Volatile
    var fetchStats: (suspend () -> EngineStats?)? = null

    @Volatile
    var fetchDohStats: (() -> String)? = null

    /**
     * Последний разобранный снимок статистики (A5.2): не suspend-источник для
     * DiagnosticUtils — сервис заполняет его при каждом fetchLiveStats.
     */
    @Volatile
    var lastStats: EngineStats? = null
}
