package io.github.romanvht.byedpi.lab

/**
 * Разбор и валидация аргументов ciadpi.
 * Порт логики из byedpi_agent.py: те же диапазоны, те же запреты.
 * Словарь сверен с getopt-таблицей форка (byedpi/main.c options[] + тела case):
 * -K принимает [t,h,u,i,q,d]; -Q — [r,o,d,h] и m=<int>; -A — [t,r,s,c,n],
 * ret=<int> и p=<float>; плюс длинные опции форка (Part F): hrr, tamper-window,
 * seg-delay, fix-seg, autottl, tls-pad, drop-quic, quic-*, rst, udp-*, fake-data2,
 * disorder-ttl, host-cache*. Имена и диапазоны движка приоритетнее источника.
 */
object StrategyArgs {

    data class Parsed(
        val ok: Boolean,
        val argv: List<String>,
        val normalized: String,
        val error: String?
    )

    private val POS = Regex("""^-?\d+(?::\d+(?::\d+)?)?(?:\+[shn][a-z]*)?$""")
    private val TIMEOUT = Regex("""^\d+(?:\.\d+)?(?::\d+(?:\.\d+)?){0,3}$""")

    internal val WITH_ARG = setOf(
        'i', 'p', 'I', 'b', 'c', 'x', 'y', 'u', 'T', 'B', 'K', 'H', 'j', 'V',
        'R', 's', 'd', 'o', 'q', 'f', 't', 'O', 'l', 'Q', 'e', 'M', 'r', 'm',
        'a', 'g', 'W', 'C', 'A', 'n', 'L'
    )
    internal val FLAGS = setOf('N', 'X', 'U', 'E', 'F', 'S', 'Y', 'Z', 'D', 'J')
    private val FORBIDDEN = setOf('i', 'p', 'D', 'w', 'E', 'B', 'C')

    private val LONG = mapOf(
        "split" to 's', "disorder" to 'd', "oob" to 'o', "disoob" to 'q',
        "fake" to 'f', "tlsrec" to 'r', "ttl" to 't', "fake-sni" to 'n',
        "auto" to 'A', "auto-mode" to 'L', "hosts" to 'H', "ipset" to 'j',
        "proto" to 'K', "pf" to 'V', "round" to 'R', "tcp-timeout" to 'T',
        "md5sig" to 'S', "drop-sack" to 'Y', "fake-tls-mod" to 'Q',
        "fake-offset" to 'O', "fake-data" to 'l', "oob-data" to 'e',
        "mod-http" to 'M', "tlsminor" to 'm', "udp-fake" to 'a',
        "def-ttl" to 'g', "no-domain" to 'N', "no-ipv6" to 'X',
        "no-udp" to 'U', "tfo" to 'F', "hrr" to 'J'
    )

    /** Длинные опции без короткой формы (OPT_* >= 256 в форке). */
    internal val LONG_FLAGS = setOf(
        "drop-quic", "quic-upgrade", "quic-rand", "host-cache", "rst"
    )

    /** Длинные опции со значением: имя -> валидатор (null = ok). */
    private val LONG_ARGS: Map<String, (String) -> String?> = mapOf(
        "disorder-ttl" to { v -> intRange("--disorder-ttl", v, 1, 255) },
        "udp-ttl" to { v -> intRange("--udp-ttl", v, 0, 255) },
        "udp-fake2" to { v ->
            val n = v.toIntOrNull()
            when {
                n == null -> "--udp-fake2 ждёт число: $v"
                n < 0 -> "--udp-fake2 вне диапазона 0..: $n"
                else -> null
            }
        },
        "tls-pad" to { v -> intRange("--tls-pad", v, 1, 15000) },
        "fix-seg" to { v -> intRange("--fix-seg", v, 1, 2000) },
        "tamper-window" to { v ->
            val n = v.toLongOrNull()
            when {
                n == null -> "--tamper-window ждёт число: $v"
                n < 1 || n > 100000000 -> "--tamper-window вне диапазона 1..100000000: $n"
                else -> null
            }
        },
        "fake-data2" to { v -> if (v.isEmpty()) "пустое значение для --fake-data2" else null },
        "host-cache-file" to { v -> if (v.isEmpty()) "пустое значение для --host-cache-file" else null },
        "udp-pad" to { v -> checkUdpPad(v) },
        "autottl" to { v -> checkAutoTtl(v) },
        "seg-delay" to { v -> checkSegDelay(v) }
    )

    fun parse(raw: String, sni: String = "google.com"): Parsed {
        val text = raw.replace("{sni}", sni).trim()
        if (text.isEmpty()) return Parsed(true, emptyList(), "", null)
        val tokens = tokenize(text) ?: return Parsed(false, emptyList(), "", "не разобрать кавычки")
        if (tokens.size > 64) return Parsed(false, emptyList(), "", "слишком длинная стратегия")

        val argv = ArrayList<String>()
        var segDelayCount = 0
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.startsWith("--")) {
                var name = tok.substring(2)
                var value: String? = null
                if (name.contains('=')) {
                    value = name.substringAfter('=')
                    name = name.substringBefore('=')
                }
                if (name in LONG_FLAGS) {
                    if (value != null) return Parsed(false, emptyList(), "", "--$name не принимает значение")
                    argv.add("--$name")
                    i++
                    continue
                }
                val short = LONG[name]
                if (short != null) {
                    if (short in FLAGS) {
                        if (value != null) return Parsed(false, emptyList(), "", "--$name не принимает значение")
                        argv.add("--$name")
                        i++
                        continue
                    }
                    if (value == null) {
                        if (i + 1 >= tokens.size) return Parsed(false, emptyList(), "", "у --$name нет значения")
                        value = tokens[++i]
                    }
                    val err = check(short, value)
                    if (err != null) return Parsed(false, emptyList(), "", err)
                    argv.add("--$name")
                    argv.add(value)
                    i++
                    continue
                }
                val checker = LONG_ARGS[name]
                    ?: return Parsed(false, emptyList(), "", "неизвестная опция --$name")
                if (value == null) {
                    if (i + 1 >= tokens.size) return Parsed(false, emptyList(), "", "у --$name нет значения")
                    value = tokens[++i]
                }
                if (name == "seg-delay") {
                    segDelayCount++
                    if (segDelayCount > 8) {
                        return Parsed(false, emptyList(), "", "--seg-delay: не более 8 повторов")
                    }
                }
                val err = checker(value)
                if (err != null) return Parsed(false, emptyList(), "", err)
                argv.add("--$name")
                argv.add(value)
                i++
                continue
            }
            if (tok.startsWith("-") && tok.length > 1) {
                val body = tok.substring(1)
                val c = body[0]
                val rest = body.substring(1)
                if (c !in WITH_ARG && c !in FLAGS) {
                    return Parsed(false, emptyList(), "", "неизвестная опция -$c")
                }
                if (c in FORBIDDEN) return Parsed(false, emptyList(), "", "опция -$c запрещена")
                if (c in FLAGS) {
                    if (rest.isNotEmpty()) {
                        for (ch in body) {
                            if (ch !in FLAGS) return Parsed(false, emptyList(), "", "неизвестная опция -$ch")
                            if (ch in FORBIDDEN) return Parsed(false, emptyList(), "", "опция -$ch запрещена")
                            argv.add("-$ch")
                        }
                    } else {
                        argv.add("-$c")
                    }
                    i++
                    continue
                }
                val value: String
                if (rest.isNotEmpty()) {
                    value = rest
                } else {
                    if (i + 1 >= tokens.size) return Parsed(false, emptyList(), "", "у -$c нет значения")
                    value = tokens[++i]
                }
                val err = check(c, value)
                if (err != null) return Parsed(false, emptyList(), "", err)
                argv.add("-$c")
                argv.add(value)
                i++
                continue
            }
            return Parsed(false, emptyList(), "", "непонятный токен: $tok")
        }
        return Parsed(true, argv, argv.joinToString(" "), null)
    }

    private fun tokenize(s: String): List<String>? {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var has = false
        for (ch in s) {
            when {
                quote != null -> if (ch == quote) quote = null else { cur.append(ch); has = true }
                ch == '"' || ch == '\'' -> { quote = ch; has = true }
                ch.isWhitespace() -> if (has) { out.add(cur.toString()); cur.setLength(0); has = false }
                else -> { cur.append(ch); has = true }
            }
        }
        if (quote != null) return null
        if (has) out.add(cur.toString())
        return out
    }

    private fun check(opt: Char, value: String): String? {
        if (value.isEmpty()) return "пустое значение для -$opt"
        return when (opt) {
            's', 'd', 'o', 'q', 'f', 'O', 'r' ->
                if (POS.matches(value)) null else "плохая позиция для -$opt: $value"
            't', 'g', 'm' -> intRange("-$opt", value, 1, 255)
            'c' -> intRange("-$opt", value, 1, 32000)
            'a' -> intRange("-$opt", value, 0, 10000)
            'x' -> intRange("-$opt", value, 0, 3)
            'T', 'W' -> checkTimeout(opt, value)
            'V' -> if (checkNumList(value, 65535)) null else "плохой диапазон -V: $value"
            'R' -> if (checkNumList(value, Int.MAX_VALUE)) null else "плохой диапазон -R: $value"
            'K' -> if (csvItems(value, Regex("[thuiqd]+"))) null else "плохой -K: $value"
            'M' -> if (csvItems(value, Regex("[hdr]+"))) null else "плохой -M: $value"
            'L' -> if (csvItems(value, Regex("[son]+"))) null else "плохой -L: $value"
            'A' -> if (csvItems(value, Regex("[trscn]|ret=\\d+|p=-?\\d+(\\.\\d+)?"))) null else "плохой -A: $value"
            'Q' -> if (csvItems(value, Regex("[rodh]+|m=-?\\d+"))) null else "плохой -Q: $value"
            'n' -> if (value.length <= 253 && !value.any { it.isWhitespace() }) null else "плохой -n: $value"
            else -> null
        }
    }

    /** Значение = список элементов через запятую; каждый элемент полностью по образцу. */
    private fun csvItems(value: String, item: Regex): Boolean {
        if (value.isEmpty()) return false
        return value.split(",").all { it.isNotEmpty() && it.matches(item) }
    }

    /** -V/-R: список чисел через '-' (max[-min]); движок требует каждое >= 1. */
    private fun checkNumList(value: String, hi: Int): Boolean {
        return value.split("-").all {
            val n = it.toIntOrNull()
            n != null && n >= 1 && n <= hi
        }
    }

    private fun intRange(label: String, value: String, lo: Int, hi: Int): String? {
        val n = value.toIntOrNull() ?: return "$label ждёт число: $value"
        if (n < lo || n > hi) return "$label вне диапазона $lo..$hi: $n"
        return null
    }

    /**
     * Aудит 6.3: -T/-W — формат числа с опциональными :доп-лимитами (байты/счётчик,
     * их не клампим); первая часть — секунды таймаута, кап 0..3600 как в движке (main.c).
     * Раньше -W не валидировался вовсе, а -T принимал любые величины.
     */
    private fun checkTimeout(opt: Char, value: String): String? {
        if (!TIMEOUT.matches(value)) return "плохой таймаут -$opt: $value"
        val first = value.substringBefore(':').toDoubleOrNull()
        if (first == null || first > 3600.0) return "-$opt таймаут вне диапазона 0..3600: $value"
        return null
    }

    private fun checkUdpPad(v: String): String? {
        val parts = v.split(":")
        if (parts.size > 3) return "плохой --udp-pad: $v"
        if (intRange("--udp-pad", parts[0], 0, 1400) != null) return "плохой --udp-pad: $v"
        if (parts.size >= 2 && intRange("--udp-pad", parts[1], 0, 1450) != null) return "плохой --udp-pad: $v"
        if (parts.size == 3 && intRange("--udp-pad", parts[2], 0, 1450) != null) return "плохой --udp-pad: $v"
        return null
    }

    private fun checkAutoTtl(v: String): String? {
        val parts = v.split(":")
        if (parts.size > 2) return "плохой --autottl: $v"
        if (intRange("--autottl", parts[0], 1, 64) != null) return "плохой --autottl: $v"
        if (parts.size == 2) {
            val mm = parts[1].split("-")
            if (mm.size > 2) return "плохой --autottl: $v"
            val mn = mm[0].toIntOrNull()
            if (mn == null || mn < 1 || mn > 255) return "плохой --autottl: $v"
            if (mm.size == 2) {
                val mx = mm[1].toIntOrNull()
                if (mx == null || mx < mn || mx > 255) return "плохой --autottl: $v"
            }
        }
        return null
    }

    private fun checkSegDelay(v: String): String? {
        val parts = v.split(":")
        if (parts.size != 2) return "плохой --seg-delay (нужен формат pos:ms): $v"
        if (intRange("--seg-delay", parts[0], 1, 64) != null) return "плохой --seg-delay: $v"
        if (intRange("--seg-delay", parts[1], 1, 5000) != null) return "плохой --seg-delay: $v"
        return null
    }
}