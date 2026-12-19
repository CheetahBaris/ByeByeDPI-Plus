package io.github.romanvht.byedpi.lab

import io.github.romanvht.byedpi.utility.ProbeFailureKind

/**
 * Каталог семейств стратегий (шаг 2 автопилота, по образцу GetPhase1Presets
 * из b4 src/discovery/preset.go).
 *
 * Порт 1:1 + Part F: добавлены семейства форковых флагов (HRR, RET_TRIGGER,
 * TAMPER_WINDOW, SEG_DELAY, FIX_SEG, QUIC, TLS_PAD, AUTO_TTL). Шаблоны новых
 * семейств — без файлов (ruling 5: каталог не имеет Context, {blob:}/{listfile:}
 * сюда не подставляем; blob-стратегии входят через baseStrategies + LLM).
 *
 * Ограничения среды (Android без root, движок ciadpi):
 *  - нет техник b4, которых нет у ciadpi;
 *  - -S (md5sig) без root не работает — в каталоге отсутствует;
 *  - -d 1 никогда (cfg.forbidD1).
 *
 * Грамматика форка (ruling: engine main.c wins): -A = элементы через запятую
 * [trscn] + ret=N + p=X (источниковый "-A trsnc" невалиден → "-A t,r,s,n,c");
 * -Q использует m=<int> (источниковый "msize=" в форке нет → "m=-1");
 * --autottl требует значение в StrategyArgs → "--autottl 3".
 */
enum class StrategyFamily(val id: String, val rationale: String) {
    /** Пустая стратегия: блокирует ли DPI вообще (щупается раннером отдельно). */
    BASELINE("baseline", "ничего не делать — диагностика"),

    /** Фрагментация TLS по позиции (аналог b4 tcp_frag). */
    SPLIT("split", "разрезание ClientHello по позиции"),

    /** Перестановка сегментов (аналог b4 disorder). */
    DISORDER("disorder", "перестановка TCP-сегментов"),

    /** Фрагментация по границам TLS-записей (аналог b4 tls_record). */
    TLSREC("tlsrec", "разрезание по границам TLS-записей"),

    /** Внеочередные данные (аналог b4 oob). */
    OOB("oob", "OOB-данные в потоке"),

    /** Fake-пакет с малым TTL (аналог b4 fake_sni: TTL sweep). */
    FAKE_TTL("fake_ttl", "fake-пакет с малым TTL"),

    /** Встроенный авто-режим ciadpi — дешёвый кандидат. */
    AUTO("auto", "авто-режим самого движка"),

    /** Fake-пакет со своим SNI. */
    FAKE_SNI("fake_sni", "fake-пакет с подменённым SNI"),

    /** UDP fake-фон (QUIC/STUN), как у всех пресетов b4. */
    UDP_FAKE("udp_fake", "UDP fake-трафик"),

    /** QUIC: дроп/рандомизация/аппгрейд (Part F). */
    QUIC("quic", "управление QUIC-потоком"),

    /** TLS-паддинг ClientHello (Part F). */
    TLS_PAD("tls_pad", "выравнивание TLS-паддингом"),

    /** Re-desync на Server Hello Retry Request (Part F, M11). */
    HRR("hrr", "re-desync на HRR-запрос"),

    /** Автоматический TTL fake-пакета (Part F). */
    AUTO_TTL("auto_ttl", "авто-подбор TTL"),

    /** Авто-режим с триггером ретрансмита (Part F, M4). */
    RET_TRIGGER("ret_trigger", "авто-режим + ret-триггер"),

    /** Дроп SACK (против агрессивного DPI). */
    DROPSACK("dropsack", "отбрасывание SACK"),

    /** Модуляция fake-пакета: m/offset. */
    FAKE_MOD("fake_mod", "модификация fake-пакета"),

    /** Модификация HTTP-потока. */
    MOD_HTTP("mod_http", "модификация HTTP"),

    /** Окно порчи потока после детекта (Part F, M7). */
    TAMPER_WINDOW("tamper_window", "окно порчи потока"),

    /** Задержка сегмента на позиции (Part F, M3). */
    SEG_DELAY("seg_delay", "пауза перед сегментом"),

    /** Ограничение ожидания drained SNDBUF (Part F, M2.5). */
    FIX_SEG("fix_seg", "фиксация отправки сегмента");
}

object StrategyFamilies {

    /**
     * Сетевая база: -X обязателен на телефоне (есть IPv6-адрес, нет маршрута),
     * -I 0.0.0.0 закрепляет IPv4-соединение. Полевые факты Мегафона.
     */
    const val DEFAULT_BASE = "-X -I 0.0.0.0"

    /** Шаблон одной техники: семейство + аргументы ({sni} подставит StrategyArgs). */
    data class Template(val family: StrategyFamily, val args: String, val note: String)

    /**
     * Приоритетный каталог. Порядок внутри семейства — от самого устойчивого
     * к экзотике; порядок семейств — приоритет каталога. Новые форковые семейства
     * расставлены по риску флага (ruling D): консервативные QUIC/TLS_PAD/HRR/
     * AUTO_TTL/RET_TRIGGER — перед «прочей артиллерией»; pacing-флаги
     * TAMPER_WINDOW/SEG_DELAY/FIX_SEG — в конце (фаза-2 device-тест: режут
     * latency шортсов, только как эксперимент).
     */
    private val CATALOG: List<Template> = listOf(
        // --- фрагментация: самый частый рабочий класс против ТСПУ ---
        Template(StrategyFamily.SPLIT, "-s 1+s", "split по SNI, позиция 1"),
        Template(StrategyFamily.DISORDER, "-d 3+s", "disorder после 3-го сегмента"),
        Template(StrategyFamily.TLSREC, "-r -5+se", "tlsrec от конца пакета"),
        Template(StrategyFamily.OOB, "-o 2", "oob позиция 2"),
        Template(StrategyFamily.SPLIT, "-s 2+s", "split позиция 2"),
        Template(StrategyFamily.DISORDER, "-d 2+s", "disorder позиция 2"),
        Template(StrategyFamily.TLSREC, "-r -6+se", "tlsrec -6"),
        Template(StrategyFamily.OOB, "-o 1", "oob позиция 1"),
        Template(StrategyFamily.SPLIT, "-s 3+s", "split позиция 3"),
        Template(StrategyFamily.DISORDER, "-d 4+s", "disorder позиция 4"),
        Template(StrategyFamily.TLSREC, "-r -7+se", "tlsrec -7"),
        Template(StrategyFamily.OOB, "-o 3", "oob позиция 3"),
        Template(StrategyFamily.SPLIT, "-s 1:3+s", "split с повторами"),
        Template(StrategyFamily.DISORDER, "-d 5+s", "disorder позиция 5"),
        Template(StrategyFamily.TLSREC, "-r -8+se", "tlsrec -8"),
        Template(StrategyFamily.OOB, "-o 4", "oob позиция 4"),
        Template(StrategyFamily.SPLIT, "-s 5+s", "split позиция 5"),
        Template(StrategyFamily.DISORDER, "-d 3", "disorder без флага SNI"),

        // --- fake TTL: обход фильтра по TTL (b4: линейный sweep, первый рабочий) ---
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 3", "fake TTL 3"),
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 5", "fake TTL 5"),
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 4", "fake TTL 4"),
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 6", "fake TTL 6"),
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 7", "fake TTL 7"),
        Template(StrategyFamily.FAKE_TTL, "-f-1 -t 9", "fake TTL 9"),

        // --- авто-режим движка ---
        Template(StrategyFamily.AUTO, "-A t,r,s,n,c", "auto: все техники"),
        Template(StrategyFamily.AUTO, "-A t,r,s", "auto: tlsrec+split"),
        Template(StrategyFamily.AUTO, "-A s", "auto: только split"),
        Template(StrategyFamily.AUTO, "-L son", "auto-mode son"),

        // --- fake SNI ---
        Template(StrategyFamily.FAKE_SNI, "-f-1 -n {sni}", "fake с SNI домена"),
        Template(StrategyFamily.FAKE_SNI, "-f-1 -n {sni} -t 6", "fake SNI + TTL 6"),

        // --- UDP fake фон ---
        Template(StrategyFamily.UDP_FAKE, "-a 1", "udp fake 1"),
        Template(StrategyFamily.UDP_FAKE, "-a 64", "udp fake 64"),
        Template(StrategyFamily.UDP_FAKE, "-a 128", "udp fake 128"),

        // --- QUIC (консервативные, Part F) ---
        Template(StrategyFamily.QUIC, "--drop-quic", "дроп QUIC"),
        Template(StrategyFamily.QUIC, "--quic-rand", "рандомизация QUIC"),
        Template(StrategyFamily.QUIC, "--quic-upgrade", "QUIC-аппгрейд"),

        // --- TLS-паддинг (консервативный, Part F) ---
        Template(StrategyFamily.TLS_PAD, "--tls-pad 1500", "tls-pad 1500"),
        Template(StrategyFamily.TLS_PAD, "--tls-pad 500", "tls-pad 500"),

        // --- HRR re-desync (консервативный, M11) ---
        Template(StrategyFamily.HRR, "-J", "re-desync на HRR"),

        // --- auto-TTL (консервативный, Part F) ---
        Template(StrategyFamily.AUTO_TTL, "--autottl 3", "авто-TTL fake-пакета"),

        // --- RET-триггер (Part F, M4) ---
        Template(StrategyFamily.RET_TRIGGER, "-A s,ret=1", "auto split + ret-триггер"),
        Template(StrategyFamily.RET_TRIGGER, "-A t,r,s,n,c,ret=2", "auto все техники + ret-триггер"),

        // --- прочая артиллерия ---
        Template(StrategyFamily.DROPSACK, "-Y", "drop SACK"),
        Template(StrategyFamily.FAKE_MOD, "-Q ro", "fake-tls-mod ro"),
        Template(StrategyFamily.FAKE_MOD, "-Q ro,m=-1", "fake-tls-mod ro m=-1"),
        Template(StrategyFamily.FAKE_MOD, "-O 5", "fake-offset 5"),
        Template(StrategyFamily.MOD_HTTP, "-M h", "mod-http заголовки"),
        Template(StrategyFamily.MOD_HTTP, "-M r", "mod-http редирект"),
        Template(StrategyFamily.MOD_HTTP, "-M d", "mod-http данные"),

        // --- pacing-флаги (рискованные на мобильном: фаза-2 device-тест) ---
        Template(StrategyFamily.TAMPER_WINDOW, "--tamper-window 10000", "окно порчи 10000"),
        Template(StrategyFamily.SEG_DELAY, "--seg-delay 1:30", "задержка сегмента 1:30"),
        Template(StrategyFamily.FIX_SEG, "--fix-seg 100", "фикс-сегмент 100мс")
    )

    /**
     * Очередь семейств под тип провала (аналог b4 suggestFamiliesForFailure):
     *  - RST сразу → свои пакеты против вброса (fake, авто);
     *  - таймаут/зависание → фрагментация (пакеты «съедает» DPI);
     *  - TLS-ошибка → tlsrec/сплит (DPI ломает handshake);
     *  - block-страница → DPI по SNI (авто, fake SNI, udp-фон);
     *  - HTTP-уровень (too small / http-ошибка) → mod-http, авто;
     *  - остальное → порядок каталога без изменений.
     */
    fun familiesForFailure(failure: ProbeFailureKind?): List<StrategyFamily> = when (failure) {
        ProbeFailureKind.RST_IMMED -> listOf(
            StrategyFamily.FAKE_TTL, StrategyFamily.FAKE_SNI,
            StrategyFamily.AUTO, StrategyFamily.UDP_FAKE
        )
        ProbeFailureKind.STALLED, ProbeFailureKind.CONNECT_TIMEOUT -> listOf(
            StrategyFamily.SPLIT, StrategyFamily.DISORDER,
            StrategyFamily.TLSREC, StrategyFamily.OOB
        )
        ProbeFailureKind.TLS_ERROR -> listOf(
            StrategyFamily.TLSREC, StrategyFamily.SPLIT,
            StrategyFamily.FAKE_TTL, StrategyFamily.AUTO
        )
        ProbeFailureKind.BLOCK_PAGE -> listOf(
            StrategyFamily.AUTO, StrategyFamily.FAKE_SNI,
            StrategyFamily.UDP_FAKE, StrategyFamily.SPLIT
        )
        ProbeFailureKind.TOO_SMALL, ProbeFailureKind.HTTP_ERROR -> listOf(
            StrategyFamily.MOD_HTTP, StrategyFamily.AUTO,
            StrategyFamily.SPLIT
        )
        else -> emptyList()
    }

    /** Каталог с подставленной сетевой базой, в приоритетном порядке. */
    fun catalog(base: String = DEFAULT_BASE): List<Template> =
        CATALOG.map { it.copy(args = "$base ${it.args}".trim()) }

    /**
     * Каталог с очередью, переставленной под тип провала: приоритетные
     * семейства вперёд, остальные сохраняют исходный порядок (стабильно).
     */
    fun templates(failure: ProbeFailureKind?, base: String = DEFAULT_BASE): List<Template> {
        val all = catalog(base)
        val priority = familiesForFailure(failure)
        if (priority.isEmpty()) return all
        val rank = priority.withIndex().associate { (i, f) -> f to i }
        return all.sortedBy { rank[it.family] ?: Int.MAX_VALUE }
    }

    /**
     * Валидированные кандидаты для прогона: parse через StrategyArgs, без
     * -d 1, без уже проверенных, round-robin по семействам, детерминированно.
     */
    fun candidates(
        cfg: LabConfig,
        tried: Set<String>,
        limit: Int,
        failure: ProbeFailureKind? = null,
        base: String = DEFAULT_BASE
    ): List<String> {
        val byFamily = LinkedHashMap<StrategyFamily, MutableList<Template>>()
        for (t in templates(failure, base)) {
            byFamily.getOrPut(t.family) { mutableListOf() }.add(t)
        }

        val out = ArrayList<String>()
        val seen = HashSet<String>()

        fun add(args: String): Boolean {
            val p = StrategyArgs.parse(args, cfg.sni)
            if (!p.ok || p.normalized.isBlank()) return false
            if (p.normalized in seen || p.normalized in tried) return false
            if (cfg.forbidD1 && isD1(p.argv)) return false
            seen.add(p.normalized)
            out.add(p.normalized)
            return true
        }

        var depth = 0
        while (out.size < limit) {
            var progressed = false
            for ((_, list) in byFamily) {
                if (depth < list.size) {
                    if (add(list[depth].args)) progressed = true
                    if (out.size >= limit) break
                }
            }
            if (!progressed) break
            depth++
        }
        return out
    }

    private fun isD1(argv: List<String>): Boolean =
        argv.indices.any { i -> argv[i] == "-d" && i + 1 < argv.size && argv[i + 1] == "1" }

    /**
     * Доминирующий тип провала по сайтам (для перестановки очереди).
     * Пустые/неизвестные значения игнорируются; при равенстве — первый.
     */
    fun dominantFailure(perSiteFailures: List<String?>): ProbeFailureKind? {
        val counts = LinkedHashMap<ProbeFailureKind, Int>()
        for (f in perSiteFailures) {
            val kind = f?.let { name -> ProbeFailureKind.entries.firstOrNull { it.name == name } }
                ?: continue
            counts[kind] = (counts[kind] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key
    }

    /**
     * Семейство стратегии по её аргументам (для памяти победителей).
     * Порядок проверок важен: fake_sni тоже использует -f, но с -n.
     * Part F: длинные опции проверяются после коротких (основная техника
     * важнее модификатора); -A с ret= → RET_TRIGGER, иначе AUTO.
     */
    fun familyOf(args: String): StrategyFamily? {
        val p = StrategyArgs.parse(args)
        if (!p.ok) return null
        val argv = p.argv
        return when {
            "-n" in argv -> StrategyFamily.FAKE_SNI
            "-f" in argv && "-t" in argv -> StrategyFamily.FAKE_TTL
            "-s" in argv -> StrategyFamily.SPLIT
            "-d" in argv -> StrategyFamily.DISORDER
            "-r" in argv -> StrategyFamily.TLSREC
            "-o" in argv || "-q" in argv -> StrategyFamily.OOB
            "-A" in argv -> {
                val v = argv.getOrNull(argv.indexOf("-A") + 1)
                if (v != null && v.contains("ret=")) StrategyFamily.RET_TRIGGER else StrategyFamily.AUTO
            }
            "-L" in argv -> StrategyFamily.AUTO
            "-a" in argv -> StrategyFamily.UDP_FAKE
            "-Y" in argv -> StrategyFamily.DROPSACK
            "-Q" in argv || "-O" in argv -> StrategyFamily.FAKE_MOD
            "-M" in argv -> StrategyFamily.MOD_HTTP
            "-J" in argv -> StrategyFamily.HRR
            "--drop-quic" in argv || "--quic-rand" in argv || "--quic-upgrade" in argv -> StrategyFamily.QUIC
            "--tls-pad" in argv -> StrategyFamily.TLS_PAD
            "--seg-delay" in argv -> StrategyFamily.SEG_DELAY
            "--fix-seg" in argv -> StrategyFamily.FIX_SEG
            "--tamper-window" in argv -> StrategyFamily.TAMPER_WINDOW
            "--autottl" in argv -> StrategyFamily.AUTO_TTL
            else -> null
        }
    }

    /**
     * Ключ сходства для дедупа кэша: семейство + существенный параметр.
     */
    fun keyOf(args: String): String? {
        val family = familyOf(args) ?: return null
        val p = StrategyArgs.parse(args)
        val argv = p.argv

        fun value(opt: String): String? {
            val i = argv.indexOf(opt)
            return if (i in argv.indices && i + 1 < argv.size) argv[i + 1] else null
        }

        // Значение длинной опции: null, если она стоит как флаг (следующий токен — опция).
        fun longValue(opt: String): String? {
            val i = argv.indexOf(opt)
            if (i < 0 || i + 1 >= argv.size) return null
            val next = argv[i + 1]
            return if (next.startsWith("-")) null else next
        }

        val param = when (family) {
            StrategyFamily.SPLIT -> value("-s")
            StrategyFamily.DISORDER -> value("-d")
            StrategyFamily.TLSREC -> value("-r")
            StrategyFamily.OOB -> value("-o") ?: value("-q")
            StrategyFamily.FAKE_TTL -> value("-t")
            StrategyFamily.FAKE_SNI -> value("-n")
            StrategyFamily.AUTO -> value("-A") ?: value("-L")
            StrategyFamily.UDP_FAKE -> value("-a")
            StrategyFamily.DROPSACK -> ""
            StrategyFamily.FAKE_MOD -> value("-Q") ?: value("-O")
            StrategyFamily.MOD_HTTP -> value("-M")
            StrategyFamily.BASELINE -> null
            // --- Part F ---
            StrategyFamily.HRR -> ""
            StrategyFamily.RET_TRIGGER -> value("-A") ?: ""
            StrategyFamily.TAMPER_WINDOW -> longValue("--tamper-window") ?: ""
            StrategyFamily.SEG_DELAY -> longValue("--seg-delay") ?: ""
            StrategyFamily.FIX_SEG -> longValue("--fix-seg") ?: ""
            StrategyFamily.QUIC -> when {
                "--drop-quic" in argv -> "drop-quic"
                "--quic-rand" in argv -> "quic-rand"
                "--quic-upgrade" in argv -> "quic-upgrade"
                else -> ""
            }
            StrategyFamily.TLS_PAD -> longValue("--tls-pad") ?: ""
            StrategyFamily.AUTO_TTL -> longValue("--autottl") ?: ""
        } ?: return null

        return "${family.id}:$param"
    }
}