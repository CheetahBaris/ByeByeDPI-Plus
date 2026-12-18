# Исследование: ciadpi `17.3-max` (ByeByeDPI+, FershAni)

**Дата:** 2026-12-18 (сессия 6)
**Вопрос пользователя:** нашёл «ciadpi v17.3-max» — сравнить с нашим планом (M1–M11),
посмотреть реализацию фич и отличия от оригинального ciadpi v17.3, и решить:
**миграция**, **заимствование с доработкой именно его**, или **оставить всё как есть**.

---

## 1. Что такое 17.3-max

- **Источник:** Android-приложение **ByeByeDPI+** — `https://github.com/FershAni/ByeByeDPI-Plus`
  (fork `ByeDPIAndroid`/romanvht, GPL-3.0, 137★, создан 2026-12-05, последний push 2026-12-18,
  релиз v0.1.0). Это **не апстрим hufrea** и не отдельный движок: модифицированный C-движок
  vendored в `app/src/main/cpp/byedpi/` того же приложения.
- **Версия:** `#define CIADPI_VERSION "17.3-max"` (params.h).
- **База:** проверено диффом против нашего тега `baseline-engine-17.3` (d541b3b = upstream
  17.3 + 13 фиксов апстрима): **их движок = ровно наш baseline + ~3400 строк их кода**
  (5838 строк диффа по всем файлам; 3430 вставок / 1244 удаления). То есть те же 13 апстрим-фиксов
  (`--rst`, `ssl_err`, CONNECT-target, bind-per-group, TLS/TCP timeout и др.) у них есть.
- **Легальная база:** движок — производная MIT (hufrea ciadpi); приложение GPL-3.0;
  `THIRD_PARTY_NOTICES.md` (zapret MIT атрибуция есть).对我们的 движка (MIT-форк) заимствование
  совместимо при сохранении атрибуции.
- **История:** в клоне 9 коммитов, всё сплющено в «Release v0.1.0» — инкрементального ревью
  истории нет, только файловый дифф.

## 2. Состав их доработок (по диффу, с привязкой к файлам)

### 2.1 Racer — параллельная гонка стратегий (conev.c/h, extend.c, proxy.c, desync.c)
- Новый тип таймера `TV_RACE`; поля `eval`: `racer`, `is_racer`, `race_tried`, `used_fake`.
- `tcp_send_hook` (отправка CH, round 1, нет ответа, dp не из кэша) → таймер `RACE_STAGGER_MS=280`
  на client → `on_tunnel` (POLLTIMEOUT+TV_RACE) → `on_race_start`:
  выбирает **следующую нетронутую detect-группу** (без out_type/rst, с учётом proto/hosts) и
  создаёт параллельное соединение `create_racer_conn` (**TCP_SYNCNT=1** — fail fast, если нет
  SYN-ACK; TCP_NODELAY; rcvbuf; TFO).
- `on_race_connect` → `pre_desync` + копия буферизованного CH → `on_race_tunnel`: racer шлёт
  desync-вариант CH и ждёт **ServerHello с совпадением SID** (`neq_tls_sid` — отбрасывает
  чужие/устаревшие SH). Первый валидный SH = **победа**: промоушен racer'а в активную пару
  (подмена `client->pair`, dp/dp_mask/detect), старый remote удаляется, результат пишется в
  IP-кэш **и** host-cache, если primary ответил первым — racer удаляется.
- `desync()` работает через `owner = val->is_racer ? val : val->pair` (параллельные desync-
  состояния не конфликтуют); `swop_groups` под `params_lock()`; пул ×3 (`max_open*3+1`);
  атомарные счётчики (`calls`, `pri`, `fail_count`, mpool `count`).
- **Суть:** engine-level «Happy Eyeballs для DPI-стратегий» — сам выбирает рабочую стратегию
  на соединение, без внешнего подбора. Это то, что наш AI Lab/4B-гайд пытается эмулировать
  снаружи, но там нет рантайм-гарантии.

### 2.2 Host-cache autolearn (extend.c ~430 строк, params.h, main.c)
- Set-associative кэш: 256 сетов × 8 way = 2048 записей, FNV-1a хэш по нормализованному host
  (lowercase, без хвостовых точек, валидация, IPv4-литералы отбрасываются).
- **Родительский домен:** `find_sld()` (эвристика: последние два лейбла + список частых 2LD
  `co/com/org/net/gov/edu/ac/pp/spb/msk/mil/ne/or/go` — НЕ полный public-suffix-list) →
  lookup/put с fallback на родителя (`youtube.com` учит для `m.youtube.com` и т.п.).
- Запись: `host_cache_put(host, dp, dp_id, dp_mask, detect)` — вызывается из `on_trigger`
  (когда swop прошёл — кэшируется **сработавшая** группа) и при победе racer'а.
  Удаление: unreachable IP. Чтение: `setup_conn` (до find_dp) — если dp не из IP-кэша и нет
  detect, подставляется выученная группа (проверка через find_dp, откат при несовпадении).
- TTL записи = `dp->cache_ttl` (suществующий флаг `-u`); персистентность `--host-cache-file`
  (атомарная запись tmp+rename, периодическое сохранение каждые 5 c, загрузка при старте,
  сброс в `dump_all_cache`/`clear_params`).
- Статистика: `host_cache_hits` ( JNI jniGetStats отдаёт в приложение — экран Stats).

### 2.3 Auto-TTL (autottl.c/h — 816+24 строки, НОВЫЙ файл)
- Port nfqws `--dpi-desync-autottl=delta:min-max` **с реальным зондированием пути**:
  фоновый pthread-воркер, unprivileged ICMP-сокеты (`SOCK_DGRAM, IPPROTO_ICMP` — ping_group_range;
  при недоступности Graceful disable: «unprivileged ICMP sockets unavailable, disabling»),
  очередь 64, до 16 pending, таймаут зонда 1.5 с, негативный кэш 60 c,positивный 600 c.
- `calc_autottl`: `in_ttl` (TTL пришедшего пакета) → `hops = init_ttl(64/128/255) - in_ttl`;
  fake TTL = `hops - delta`, кламп `[min,max]`. Т.е. fake умирает за `delta` хопа до цели —
  классическая схема zapret/nfqws, но hops измеряются, а не предполагаются.
- Кэш per-IP (128×4, FNV-1a), v4-mapped v6 нормализуются; `IP_RECVTTL`/`IPV6_RECVHOPLIMIT`
  для чтения in_ttl из ответа; `autottl_protect_fd` (SCM_RIGHTS через unix-сокет — та же
  схема `protect_path`, что и upstream, для root-окружений).
- Применение: `resolve_fake_ttl()` в `get_tcp_fake`/`send_fake`/`desync_udp` (TCP+UDP fakes),
  счётчик `auto_ttl_hits`. **Не в hot-path без флага** — opt-in `--autottl d[:mn[-mx]]`.
- **На Android:** ping_group_range на многих прошивках закрыт для apps → фича gracefully
  отключается. На device-парке нужно проверить (наши Redmi: скорее всего отключена).

### 2.4 QUIC-набор (packets.c, desync.c udp, extend.c udp_hook, proxy.c udp)
- `is_quic_initial()` — long-header v1/v2/GREASE-версии.
- `--drop-quic`: QUIC Initial отбрасывается; **плюс** клиенту отправляется подделанный
  **Version Negotiation** пакет (RFC 9000 §17.2.1, GREASE-версия `0a0a0a0a`) через SOCKS-заголовок
  оригинального адреса (`UDP_REJECT_QUIC` → `build_quic_version_neg` → `send` клиенту в
  `on_udp_tunnel`) → клиент **мгновенно** падает на TCP вместо ожидания таймаута.
- `--quic-upgrade`: decoy **QUIC v2 long header** (`0x6b3343cf`, 1200 байт, те же CID) на
  каждый v1 Initial — DPI, который режет только v1, seeing «upgrade» продолжит/проигнорирует.
- `--quic-rand`: рандомизация CID + хвоста (≤32 байт) каждого fake-пакета (`randomize_quic_initial`).
- `--udp-pad <i[:mn:mx]>`:.padding исходящих UDP (до 1450) — zapret udplen.
- `--udp-ttl <n>`: отдельный TTL для UDP fakes (0 = системный); `--fake-data2`/`--udp-fake2`:
  второй fake-шаблон (multi-fake двумя payloads); `--udp-redirect <a=b>`: редирект UDP dst
  (например, DNS → локальный DoH) с подменой адреса в ответном SOCKS-заголовке.
- `-K` proto: новые `q` (IS_QUIC) и `d` (IS_DISCORD — STUN-magic `2112a442` + 74-байтный
  Discord-паттерн); `check_proto_udp` для подбора групп по UDP-протоколу.
- `dp->rst` для UDP: полный drop (их `-Ku -V443 --rst` — «убить QUIC 443»).
- **Связь с нашим планом:** это противоположность нашему M6 (--udp-bg QUIC-фон): они QUIC
  **убивают** (force TCP), мы — маскируем фоном. Для ТСПУ, который троттлит QUIC, их подход
  практичнее; оба opt-in, совместимы (разные группы/порты).

### 2.5 TLS-модификации fakes (packets.c, desync.c get_tcp_fake)
- `FM_DUPSID` (`-Q ...,d`): `copy_tls_sid()` — копирование session ID реального CH в fake
  (только если длины совпадают и sid≠0). **Это компонент нашего M1 (dupsid).**
- `FM_HOSTFAKE` (`-Q ...,h`): `build_hostfake_payload()` — fake из случайных DNS-лейблов +
  реальный host (или `-n` SNI), выровненный по длине чанка.
- `--tls-pad <bytes>`: `pad_tls_chello()` — добавление/расширение padding-extension (0x0015)
  в fake CH до целевого размера (обновляет record/handshake/ext длины; reuse существующего
  padding). **Компонент нашего M1 (padencap).**
- `find_sld()` + сплит-позиции `+d` (SLD) / `+l` (midSLD) — сплит по «второму уровню домена»
  (точнее, чем +s/+h/+m); `tamp()` скорректирует host/sld-позиции после вставки tlsrec-байта.
- **Hardening `change_tls_sni`/`randomize_tls`/`resize_sni`/`resize_ech_ext`/`remove_*_ext`/
  `merge_tls_records`/`find_ext_block`**: сквозная проверка границ, переполнений, обновление
  ext_len, merge существующего padding, ECH-resize с капами. **Наш движок это НЕ содержит** —
  у нас остаётся upstream-код `change_tls_sni` с OOB-рисками в resize-путях (наши -Q/-n/-l
  флаги его используют). Это самостоятельная ценность для порта.
- `is_tls_client_alert()`: детект plaintext fatal alert (15 03 0x 00 02 02) и TLS 1.3
  encrypted alert (19 байт после CCS). В `tcp_recv_hook`: если **после fakes** пришёл client
  alert (round 2, recv>0) → `on_trigger(DETECT_TLS_ERR)` — авто-ретрай следующей группой.
  Обнаруживает «наш fake сломал сессию» — самолечение, аналог нашей M10-идеи, но триггер
  встроён в auto-механизм.

### 2.6 Таймауты/скорость YouTube (extend.c, proxy.c, main.c)
- `try_set_tls_timer`: TLS-watchdog **разоружается после хендшейка** (recv > 16 КБ или
  round ≥ 2) — их `-W0.8:2:16384`; иначе паузы DASH-буферизации YouTube убивают живой стрим.
- `on_timeout`: **fail-fast при 0 байт** от сервера (первый тик → on_torst), grace-мульти-
  тик только при частичных ответах.
- `tcp_recv_hook`: **0-байтный EOF до ответа** → `on_torst` (DPI blackhole, самозакрытие) —
  «auto-фоллбек при 0-байтном FIN» из README.
- `--rcvbuf <b[:rest]>`: SO_RCVBUF до connect (userspace wssize) + восстановление после
  2 КБrecv; их README: раньше `--rcvbuf 2048` (wscale=0) давал полный YouTube, но троттлил
  скорость — теперь Synthesizer **не** использует rcvbuf для full-speed кандидатов
  («Verified on Rostelecom (Android 16): full TCP window scaling»).
- TCP_USER_TIMEOUT off по дефолту после 16 КБ (tcp_lim default 16384).
- `.await_int = 2` (было 10) — **изменение дефолта** (наш baseline: 10).
- listen backlog 10 → 128; pool ×3 (racer).

### 2.7 Прочие фиксы/улучшения
- **B1-эквивалент:** `owner->part_sent = curr_part` перенесён **после** проверки `ERR_WAIT`/
  `s < 0` (desync.c) — независимо от нашего B1-фикса (сессия 5). Подтверждение правильности.
- **HUP signal-safe:** `on_hup` больше не зовёт `dump_all_cache()` из signal handler (UB в
  upstream) — флаг `hup_pending` + колбэк из event loop (`pool->hup_flag/on_hup_cb`).
- opt-string builder: только short-опции (val<128) — long-only опции не ломают getopt.
- Android API < 24: guard `ifaddrs.h`, fallback scope_id через `strtol`, `inet_pton` fast-path
  в `get_addr` (минуя getaddrinfo).
- `clear_params`: полный сброс (autottl_stop, host_cache_clear, stats, dp_n/mask, ready=0) —
  корректный JNI-рестарт; `params.ready` флаг для JNI; `params_lock/unlock`.
- Диагностика в логах: «slow reply» (dt≥2 с), «flow milestone» (16K/64K/256K/1M),
  «close while waiting reply» (≥2 с), 0-byte EOF, race WIN/reject — но **без машиночитаемых
  ADVICE-сигнатур** (нашего M10 нет).
- Статы: `ciadpi_stats` (total_tcp/udp, host_cache_hits, auto_ttl_hits) → `jniGetStats` →
  экран Stats в приложении.
- `dump_all_cache`: `continue` вместо `return` при fopen error (фикс).

### 2.3-2.7 их дефолты vs наш baseline
Дефолты **изменены** (await_int 10→2, backlog 128, pool ×3) — для нашего репозитория это
нарушило бы правило «дефолты байт-в-байт», но у них own-продукт; при заимствовании решаем
переносом значений в params по умолчанию или opt-in.

## 3. Чего у них НЕТ (наши преимущества)

| Наша фича | Статус у них |
|---|---|
| **M11 HRR re-desync** (`-J`, is_tls_hrr, hrr_seen) | нет (grep: hrr/HelloRetry — 0) |
| **M4 ret-триггер** (`-A e=N`, tcpi_retransmits) | нет (только upstream sock_has_notsent) |
| **M3 seg-delay** (`-k`), **M2.5 fix-seg** | нет |
| **M7 tamper-window** | нет |
| **M10 ADVICE-сигнатуры** (машиночитаемая диагностика) | нет (только LOG-строки + stats) |
| **M1 fake-mirror** (`-G`, клон реального CH одним механизмом) | частично: FM_ORIG+rand+dupsid+sni+tls-pad ≈ то же самое, но через DESYNC_FAKE-механизм и флаги |
| **M2 fake per segment** (ghost перед каждой частью, лимит) | нет (есть upstream -f repeats) |
| **W1 wake-pipe** (JNI stop, PR #431 backport) | нет (их JNI-стоп — другой механизм; hup_flag ≠ wake-pipe) |
| CI-пайплайн (NDK binary + .so + релизы) | нет (APK-сборка в их CI — другое) |
| B1 resume-fix | **есть эквивалент** (см. 2.7) — convergent evolution |

## 4. Их полевые стратегии (из PresetUtils/SmartStrategySynthesizer)

- QUIC: `-Kq --udp-ttl 0 --quic-rand -l {blob:quic_google2} -a4 --quic-upgrade --udp-pad 32:1200:1300 -An`
- TCP Google: `-Kt -n www.google.com -Qr,d -l {blob:tls_google} -f-1 --autottl 2:3-12 -t6 -r1+sl -s0+sl -At,r,s,c -Ls`
- Hostfake: `-Kt -n www.google.com -Qr,h -s0+s -f0+se --autottl 2:3-12 -t6 -At,r,s,c -Ls`
- tls-pad: `-Kt -n google.com -Qr,d -l {blob:tls_google} --tls-pad 1500 -r1+sl -s0+sl -f-1 --autottl 2:3-12 -t6`
- Sferum: `-Kt -n www.google.com -Qr,d -l {blob:tls_sferum} -d1 -d0+sl -f-1 --autottl 2:3-12`
- SAFE_TIMERS (все synthesized): `-T1.5:16384 -W0.8:2:16384 --host-cache`
- Заметки: «Verified on Rostelecom (Android 16)», 16 КБ-троттлинг YouTube детектится в
  Smart Picker, отдельные профили Wi-Fi/Mobile.
- **Сравнение с нашими winners (Мегафон/LTE):** `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`
  — другие сети/провайдеры, но структура похожа (split+disorder+fake); их добавляет
  autottl/host-cache/racer/QUIC-убийство, которых у нас нет.

## 5. Оценка качества и риски их кода

**Плюсы:** аккуратные границы/переполнения в TLS-парсере (hardening), atomic-счётчики,
graceful-degradation (autottl без ICMP-сокетов, racer без auto_reconnect), cleanup-пути
(munmap/muntrack при ошибках), signal-safe HUP, JNI-рестарт-корректность.

**Минусы/риски:**
1. **Один мейнтейнер**, история сплющена — инкрементального ревью нет; наш深度学习-аудит
   hot-path (racer promotion, buffer lifetimes, udp redirect spoofing) обязателен до продакшена.
2. **Racer — самый сложный блок**: промоушен eval, обмен буферами, del_event рекурсия,
   TV_RACE таймеры в трёх местах. Потенциал subtle-багов (use-after-free eval при гонке
   primary-ответа и racer-победы одновременно). Нужен ASAN/UBSAN soak на устройстве.
3. **Дефолты изменены** (await_int=2, backlog, pool ×3) — поведение «из коробки» ≠ upstream.
4. **Фоновый pthread** (autottl) — на Android скорее всего disabled (ping_group_range),
   но нужно проверить на нашем устройстве.
5. Нет тестов, нет CI движка, нет ADVICE-диагностики.
6. `host_cache_entry` хранит указатель на `dp` — при JNI-рестарте (clear_params) указатели
   сбрасываются через host_cache_clear — ок, но хрупко.

## 6. Варианты и рекомендация

### Вариант A — полная миграция на 17.3-max как базу
Vendor их snapshot в наш репо (новый branch `engine-173max-base`), заново применить наши
M11 (~100 строк) + W1 wake-pipe (~50 строк) + решить судьбу M1/M2 (их FM_ORIG-комбинация
покрывает M1; M2 — оставить наш -G/-Q или выбросить), продолжать Фазу 2 (M4/M3/M2.5/M7/M10)
поверх. **+** Immediately получаем racing/autolearn/autottl/QUIC-наб/hardening/YouTube-фиксы,
минимальный объём порта (~150–600 строк наших патчей). **−** Риск unreviewed-сложности (racer),
смена версионирования (17.5 → 17.3-max+), наш M1/M2/M10-код частично в корзину.

### Вариант B — заимствование cherry-pick в наш 17.5+
Переносим к нам по одной фиче (autottl.c/h — самодостаточны; host-cache; QUIC-набор;
tls-pad/dupsid/hostfake; hardening change_tls_sni; timeout-фиксы; SLD-офсеты), каждая —
opt-in, NDK-верификация + device-тест. **+** Сохраняем свой верифицированный core + M11 +
CI + доки; **+** hardening change_tls_sni ценен сам по себе (наши -Q/-n/-l используют
уязвимый upstream-код). **−** ~2000 строк ручного порта, каждый перенос — риск регрессии,
racing (самая ценная фича) — последний и самый тяжёлый перенос.

### Вариант C — оставить как есть
Игнорировать. **−** Теряем полевые решения реальных ТСПУ-проблем (racing, autolearn,
autottl, QUIC-убийство, YouTube-stall фиксы), которые наш M-план не закрывает; наш M1/M2/M11
остаются неверифицированными в полях. **Не рекомендую.**

### Рекомендация: **A с гейтами верификации, fallback B**
Их движок — это ~3400 строк полевых решений именно наших задач (ТСПУ, LTE, YouTube 16 КБ,
QUIC), обкатанных на живом приложении (137★, активная разработка, стратегии верифицированы
на Rostelecom/Android 16). Наши M11/M4/M3/M7/M10 — ценны, но это ~5 фич из их ~12, и все
наши текущие фичи (M1/M2) пока не прошли полевой гейт, тогда как их racing+autolearn решают
проблему выбора стратегий в рантайме. Объём повторного переноса наших патчей (M11+W1) мал.

**План миграции (вариант A) с гейтами:**
1. **Гейт 0 — аудит:** детальный ревью racer/udp-redirect/hardening hot-path (этот док —
   скелет; нужен построчный проход extend.c racer-блоков + proxy.c udp + desync.c desync()).
2. **Гейт 1 — сборка:** vendor snapshot → NDK r27 clang (бинарь + .so, `-Wall -Wextra
   -pedantic`, ноль новых предупреждений; их код должен проходить те же флаги).
3. **Гейт 2 — санитайзеры:** ASAN+UBSAN сборка CLI, smoke-прогон (localhost-прокси, curl
   через прокси, обрывы) — ловим use-after-free racer-пути.
4. **Гейт 3 — повторный.apply наших патчей:** M11 (is_tls_hrr/hrr_seen/-J), W1 (wake-pipe
   для JNI-стопа), решение по M1/M2 (см. ниже).
5. **Гейт 4 — device A/B:** 17.5 (наш) vs 17.3-max на Redmi/LTE Мегафон: baseline-стратегия,
   winners, их Synthesizer-пресеты; success rate + KB/s (AI Lab, confirm 3/3).
   **Провал гейта 4 → fallback вариант B** (cherry-pick в наш движок).
6. M1/M2: их `-Qr,d -l blob -f-1` + `--tls-pad` + `--host-cache` покрывают сценарии M1;
   M2 (per-segment ghost) — оставить наш `-G` как отдельный opt-in флаг ИЛИ проверить
   эквивалентность `-f pos:repeats`. Решение по results гейта 4.
7. Версионирование: `17.3-max` → после наших патчей `17.6-max` (или `17.6` с записью в
   CHANGELOG/README о происхождении от FershAni 17.3-max + hufrea 17.3). Атрибуция MIT/GPL.
8. Фаза 2 (M4/M3/M2.5/M7/M10) продолжается на новой базе поเดิม.

**Что синхронизировать в app-репо (отдельная сессия):** gitlink на новый snapshot,
StrategyArgs.kt (long-only флаги: --host-cache, --autottl, --tls-pad, --drop-quic,
--quic-upgrade, --udp-pad, --disorder-ttl, --rcvbuf, --udp-redirect + -Q dupsid/hostfake +
-s +d/+l), JNI (wake_fd переписать под новый engine; jniGetStats уже совместим по сигнатуре),
STRATEGY_GUIDE_COMPACT.md (новые флаги + их пресеты как кандидаты), ENGINE_INTEGRATION_PLAN.md.

## 7. Итоговая таблица покрытия

| capability | baseline 17.3 | наш 17.5 (+M11) | их 17.3-max |
|---|---|---|---|
| split/disorder/oob/fake/tlsrec | ✓ | ✓ | ✓ |
| fake-mirror (клон реального CH) | ✗ | ✓ (-G) | ≈ (-Q orig+rand+dupsid+sni+pad) |
| dupsid / hostfake / tls-pad | ✗ | ✓ (M1 состав) | ✓ |
| per-segment ghost fake | ✗ | ✓ (M2) | ✗ |
| HRR re-desync (M11) | ✗ | ✓ | ✗ |
| ret-триггер (M4) | ✗ | план | ✗ |
| seg-delay / fix-seg (M3/M2.5) | ✗ | план | ✗ |
| tamper-window (M7) | ✗ | план | ✗ |
| ADVICE-диагностика (M10) | ✗ | план | ✗ (LOG+stats) |
| strategy racing | ✗ | ✗ | ✓ |
| host autolearn (per-domain) | ✗ (только IP-кэш) | ✗ | ✓ |
| auto-TTL (nfqws-style + probe) | ✗ | ✗ | ✓ |
| QUIC kill (drop+VN+upgrade+rand) | ✗ | ✗ (M6 фон — план) | ✓ |
| udp-redirect (DoH) | ✗ | ✗ | ✓ |
| YouTube stall fixes (handshake timers, 0-byte EOF) | ✗ | ✗ | ✓ |
| TLS-parser hardening (OOB) | ✗ | ✗ | ✓ |
| B1 resume-fix | ✗ | ✓ | ✓ (независимо) |
| W1 wake-pipe (JNI stop) | ✗ | ✓ | ✗ |
| signal-safe HUP | ✗ | ✗ | ✓ |
| CI + релизы | ✗ | ✓ | ✗ |

**Вывод:** их движок закрывает больше полевых пробелов, чем наш текущий 17.5, и меньше —
наших M11/M4/M3/M7/M10. Оптимально: **мигрировать базу на 17.3-max (гейты 0–4), вернуть M11+W1,
продолжить Фазу 2 поверх**; при провале device-гейта — fallback на cherry-pick в наш движок.