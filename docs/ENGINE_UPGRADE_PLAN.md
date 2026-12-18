# План апгрейда движка ciadpi — рабочий документ

Плавающий файл для переноса решений и этапов между сессиями.
Анализ «ciadpi vs b4»: `docs/CIADPI_ENGINE_UPGRADE.md` (commit 8067272).
Ресёрч zapret — ниже, §2.

## 0. Текущее состояние (на 2026-12-18, сессия 5)

- Этот репозиторий (форк `CheetahBaris/byedpi-chtb`): ветка `engine-upgrade`,
  VERSION **17.5** (M1+M2 + фиксы B1/W1), теги `baseline-engine-17.3` и `v17.5`.
  Ветка запушена в origin (форк) по команде пользователя (сессия 5); CI
  `.github/workflows/build.yml` собирает артефакты (Android aarch64 CLI+so,
  Linux x86_64) и на тегах `v*` создаёт GitHub Release.
- **Код движка:** M1 (`-Q mirror,dupsid,padencap`) и M2 (`-G/--fake-per`) — сессия 3;
  B1 (resume-bug в `desync()`) и W1 (wake-pipe, backport PR hufrea/byedpi#431) —
  сессия 5. NDK-верификация пройдена для обеих сессий (clang 18,
  aarch64-linux-android24, `-Wall -Wextra -pedantic`, новых предупреждений нет;
  проверены и бинарь, и shared lib).
- **App-репо** (`ByeByeDPI-x-tg-ai`, ветка `autopilot-b4-style`, v2.0.17/37, устройство
  b02d55cd): движок — сабмодуль на `ba53229` (17.3). Интеграция 17.5 — отдельная
  сессия по плану **`docs/ENGINE_INTEGRATION_PLAN.md`** (копия в docs app-репо):
  gitlink на форк, Kotlin-флаги (`StrategyArgs` не знает `-G`, regex `-Q`
  пропускает только r/o/msize — gap §8.4 `CIADPI_ENGINE_UPGRADE.md`), JNI-запись
  в `wake_fd`, гайд для 4B, гейты верификации, тег `phase1-ok`.
- Ресёрч-раунд (сессия 4): PR/issue-аудит апстрима, TTL/detect/кэш-механики по коду,
  находки (wake-pipe, HRR, resume-bug, CVE→-Y) — §7 сессия 4 и §8
  `CIADPI_ENGINE_UPGRADE.md`; компактный гайд для 4B-модели
  `docs/STRATEGY_GUIDE_COMPACT.md` (на английском — экономия токенов).
- **Решение (2026-12-18):** изменения движка — через **форк на GitHub** (вариант B, §3).

## 1. Ограничения (не обсуждаются)

1. **Не сломать работающее:** все новые флаги — opt-in; при значениях по умолчанию
   поведение байт-в-байт как в 17.3 (никаких новых веток в горячем пути).
2. **Android без рута:** SOCKS5-прокси в userspace, нет NFQUEUE/raw-сокетов.
   «Ядерные» техники b4 (incoming/dup/syn-fake/ipfrag/desync-RST) непереносимы —
   зафиксировано в `StrategyFamilies.kt` и `B4_DISCOVERY_RESEARCH.md` §11.
3. Сборка: JDK 21 (`$env:JAVA_HOME="$env:USERPROFILE\.jdks\corretto-21.0.13"`),
   `:app:assembleRelease` (системный Java 25 ломает Gradle 8.14.3).
4. Не коммитить артефакты: `ui*.xml`, `lab-backup.ab`, `lab-log-extracted.txt`.
5. Вся работа с движком — на ветке `engine-upgrade`; перед стартом — тег baseline.

## 2. Ресёрч zapret для Android (2026-12-18)

Источники: README `bol-van/zapret` (master, вкл. секции Android и tpws),
`bol-van/zapret2` (README, nfqws2). Лицензии: zapret — **MIT** (при заимствовании
кода/шаблонов — атрибуция), ciadpi — MIT (hufrea), приложение — GPLv3. Конфликтов нет.

### 2.1 zapret на Android без рута — что это

- README §Android (дословно): «Без рута забудьте про nfqws и tpws в режиме
  transparent proxy. **tpws будет работать только в режиме `--socks`**.» Ядра Android
  имеют NFQUEUE (nfqws работает под рутом), стоковые ядра без ipset. Рекомендуются
  бинарники под bionic, gid 3003 (AID_INET).
- **Вывод:** userspace-путь zapret на Android = `tpws --socks` — ровно та же
  архитектура, что у ciadpi (локальный SOCKS-прокси без перенаправления трафика).
  Значит переносимое из zapret = набор техник tpws + идеи nfqws, реализуемые в userspace.

### 2.2 Что есть у tpws, чего нет у ciadpi (переносимо)

| Возможности tpws | Суть | У ciadpi | Вердикт |
|---|---|---|---|
| `--split-pos=N\|-N\|marker+N` | **несколько** сплит-позиций + маркеры (относительные: `midsld`, `method+2`) | `-s` одна числовая позиция | **M9** |
| `--fix-seg=<ms>` | ждать освобождения буфера отсылки перед следующей частью: Linux **склеивает** части, если SNDBUF не пуст; при >2 сплитах бывает «segmentation failed»; fix-seg ждёт до N мс (Linux ≥4.6) | гарантии нет | **в M2/M3**: надёжность сплитов |
| `--tamper-start/--tamper-cutoff` | ограничить «дурение» байтовым диапазоном / номером блока потока | **нет** (grep по движку: ни cutoff/tamper/window) | **M7** |
| `--mss=<int>` | TCP_MAXSEG. Оговорки из README: осмысленно против DPI, парсящего сертификат TLS1.2; **для TLS1.3-сайтов хуже**; «существенно снижает скорость»; только Linux; MSS идёт в SYN → выставлять ДО connect | нет | **M5**, понижен в «последнее средство» |
| `--hostlist-auto` + `--hostlist-auto-fail-threshold/time` | автообучение: 3 похожих на блокировку провала за 60 с → хост в лист дурения | `-H` статичный лист; обучение живёт во внешнем Lab (winners-cache) | синергия: вердикты Lab → host-оверрайды `-H`; сейчас не в движок |
| HTTP-мутации: `--hostcase/--hostspell/--hostdot/--hosttab/--hostnospace/--hostpad/--domcase/--methodspace/--methodeol/--unixeol` | ~10 мутаций HTTP-заголовка; `--hostpad` — паддинг-хедеры перед `Host:` против реассемблинга DPI с буфером 4K/8K | `-M mod-http`: только `hcsmix, dcsmix, rmspace` (3) | **M8** |
| `--skip-nodelay` | скрытие факта VPN через MTU (анти-детект, не обход) | нет | заметка на будущее |
| `--ipcache-hostname` | кэш IP→host для «нулевой фазы» в socks-режиме | не нужен: SOCKS5 передаёт домен (ATYP=domain) — host движку известен до connect | — |
| `--tlsrec` (оговорки) | ломает сайты через мидлбоксы (CDN/DDoS-щиты); в РФ работает только с TLS1.3 (сертификат в ServerHello открыт); мин. смещение 6 | `-r` есть | guardrail для Lab: tlsrec — высокорисковый параметр, мерить success rate |
| `--disorder` | тот же трюк TTL=1 через пакет: порядок `2 4 6 1 3 5`; первая ретрансмиссия Linux ~200 мс; oob+disorder только на Linux | `-d`, `-o/-q` есть | эквивалентность подтверждена |

Техническая заметка tpws про сегментацию (важна для M2/M3/M9): на прикладном уровне
нет гарантированного способа заставить ядро отправить блок ровно порезанным —
раздельные `send()` при пустом SNDBUF и TCP_NODELAY работают надёжно, но Linux может
склеить мелкие соседние части. Практика: 1 сплит стабилен, проблемы начиная с 2
(на каких-то системах до 8). Отсюда требование к M2: части не делать слишком мелкими
и соседними, ограничивать число.

### 2.3 nfqws / nfqws2 (root) — берём концепции, не код

- nfqws `--dpi-desync-repeats=N` (каждый генерируемый пакет N раз) — валидация M2.
- nfqws `--dpi-desync-fake-tls-mod=rnd,rndsni,sni=<sni>,dupsid,padencap` — дешёвые
  модификаторы фейкового CH: `dupsid` = скопировать SessionID из реального CH,
  `padencap` = добить фейк расширением (другой размер). В M1/M2 — как опции.
- nfqws `--dpi-desync-autottl=delta:min-max` — auto-TTL; у ciadpi `-t` фиксированный
  → вариант для Lab-сетки, не в движок сейчас.
- nfqws per-protocol фейки (quic, wireguard, stun, dht, discord) → M6 (UDP-фон).
- `--dpi-desync-split-seqovl` — b4-семейство seq-overlap; переносимо только как
  userspace-аналог (перекрытие seq в сплите) — отложено, потенциально M10.
- **zapret2 (nfqws2, только root):** стратегии = Lua-программы; типы payload
  (`tls_client_hello`, `quic_initial`, …); ranges `--in-range/--out-range` со
  счётчиками n/d/b/s; автосегментация по MSS; блобы — произвольные фейки.
  Философски близко к нашему AI Lab (стратегия-как-программа). Для ciadpi — только
  источник идей: payload-типы (M7), ranges (M7), сегментация по MSS (M5).
- zapret2 `fake_default_tls`: SNI рандомизируется один раз при старте + поле
  `random` — подтверждает направление M1/M2: шаблонный фейк обязан хотя бы
  рандомизировать SNI/Random (у ciadpi `-n` это делает, но сам шаблон —
  статичный wikipedia-CH и остаётся глобальным отпечатком).
- Находка `tcp_ts_up` (порядок TCP-опций: timestamp первым → Linux отбрасывает
  пакеты с валидным seq и невалидным ack) — ядерный факт, в userspace неприменим,
  записать в заметки.

### 2.4 Итог ресёрча

Архитектурный потолок подтверждён ещё раз: весь «переносимый» zapret — это tpws,
т.е. userspace-техники, которые ciadpi уже во многом имеет (split/disorder/oob/
tlsrec/TTL/fake). Реально новые для нас вещи: **надёжность сплитов (fix-seg),
окно дурения (tamper cutoff), маркерные позиции, расширенные HTTP-мутации,
модификаторы фейка (dupsid/padencap), повторы фейка (repeats)** — всё это вошло
в план как M2.5/M7/M8/M9 и усиление M1/M2.

## 3. Хранение изменений движка: форк или вендоринг — РЕШЕНИЕ НА ПОДХОДЕ

Факты: `app/src/main/cpp/byedpi` — сабмодуль (gitlink `160000`) на апстрим
`hufrea/byedpi`, дерево чистое. `gh` CLI не установлен. Сабмодуль hev-socks5-tunnel
не трогаем.

| Вариант | Плюсы | Минусы |
|---|---|---|
| **A. Вендоринг (рекомендуется)** | одна история/репозиторий, лёгкий revert, нет зависимости от GitHub, CMakeLists не меняется (те же пути), работает офлайн | нет авто-синка с апстримом (мы всё равно сильно отклоняемся) |
| **B. Форк на GitHub** | чистое разделение, возможен sync с апстримом, можно contribute back | нужен аккаунт GitHub (gh нет → web UI или установка gh+auth); 2 коммита на каждое изменение (сабмодуль + gitlink); возня с сабмодулями на Windows |
| C. Оставить как есть (грязный сабмодуль) | — | изменения теряются при `submodule update`, невоспроизводимо — **неприемлемо** |

**Шаги варианта A** (отдельный подготовительный коммит, обратим через `git revert`):
1. Скопировать `app/src/main/cpp/byedpi` (без вложенного `.git`) во временную директорию.
2. `git submodule deinit -f app/src/main/cpp/byedpi`.
3. `git rm -f app/src/main/cpp/byedpi` (убирает gitlink).
4. Удалить секцию `submodule.byedpi` из `.gitmodules` (файл удалить, если опустеет).
5. Вернуть файлы на место, `git add app/src/main/cpp/byedpi`.
6. Коммит «chore(engine): vendor byedpi sources (de-submodule)».
7. Верификация: `assembleRelease` (JDK 21) → установка на устройство → smoke
   (приложение запускается, baseline-стратегия работает, журнал пишется).
8. Откат: `git revert` коммита + `git submodule update --init`.

**Решение пользователя (2026-12-18): вариант B — форк на GitHub.**

**Шаги варианта B (выбран):**
1. Создать форк `hufrea/byedpi` в аккаунте пользователя:
   - через web UI: https://github.com/hufrea/byedpi → Fork; **или**
   - установить `gh` CLI (сейчас не установлен): `winget install --id GitHub.cli`,
     затем `gh auth login`, `gh repo fork hufrea/byedpi --clone=false`.
2. В основном репозитории: `git config -f .gitmodules submodule.byedpi.url
   https://github.com/<USER>/byedpi.git`, затем `git submodule sync
   app/src/main/cpp/byedpi`, закоммитить `.gitmodules`.
3. Внутри сабмодуля: `git remote rename origin upstream` (hufrea станет `upstream`),
   `git remote add origin https://github.com/<USER>/byedpi.git`.
4. Цикл изменений движка дальше: ветка в сабмодуле → коммит → `git push origin` (в форк)
   → обновить gitlink в основном репозитории (`git add app/src/main/cpp/byedpi`) → коммит.
5. Синк с апстримом при необходимости: `git fetch upstream`, merge/rebase в сабмодуле.

**Форк создан (2026-12-18):** `https://github.com/CheetahBaris/byedpi-chtb.git`,
локально: `C:\Users\CheetahBaris\source\repos\byedpi-chtb` (ветка `main`, HEAD `97bdf6b`).
Шаг B.1 выполнен; остаются B.2–B.5 (URL в `.gitmodules`, remotes внутри сабмодуля).
В форке создан и закоммичен (без push) `AGENTS.md` — бриф для сессий, работающих
в каталоге форка (цели, ограничения, план, первые шаги). Установлена Visual Studio
2026 (18.13.2) — для нативной отладки логики движка (`Makefile`, цель `windows`).

**Новый открытый вопрос Фазы 0 — базовый коммит:** `main` форка (`97bdf6b`) опережает
закреплённый в приложении baseline `ba53229` на 13 коммитов апстрима hufrea
(`--rst`, `ssl_err: handle only bad message`, `Fix Windows build`,
`Take CONNECT target from the request line`, `bind addr for each group`,
`Separate TCP and TLS timeout` и др.; diff: 9 файлов, +296/−127). Решить, от какого
коммита ветвить `engine-upgrade`: от `main` (рекомендуется — подхватить фиксы
апстрима; затем обновить gitlink в приложении и заново верифицировать baseline)
или от `ba53229` (точное соответствие v2.0.17).
Вариант A (вендоринг) остаётся запасным, если форк по какой-то причине невозможен.

## 4. Обновлённый список предложений M1–M9

| # | Что | Источник идеи | Приоритет | Фаза |
|---|---|---|---|---|
| M1 | Fake-mirror: клон реального CH (randomize + смена SNI + dupsid/padencap) вместо шаблона wikipedia | b4 fake-mirror + zapret2 tls_mod | высокий | 1 |
| M2 | Fake per segment (ghost перед каждой частью, repeats-лимит) | b4 multidisorder-combo + nfqws repeats | высокий | 1 |
| M7 | Tamper-window: ограничение дурения диапазоном байт/пакетов | zapret tamper-start/cutoff, zapret2 ranges | средний | 2 |
| M3 | Seg-delay: паузы между частями (round 1) | b4 Seg2Delay | средний | 2 |
| M4 | Auto-триггер `ret` по ретрансмиссиям (TCP_INFO) | b4 analyzeFailure | средний | 2 |
| M2.5 | fix-seg: ожидание освобождения SNDBUF между частями | zapret --fix-seg | средний | 2 |
| M5 | `--mss` (TCP_MAXSEG до connect) — только Lab-эксперимент, порт 443 | zapret --mss (с оговорками) | низкий | 3 |
| M6 | `--udp-bg`: QUIC Initial-подобный пакет с SNI соединения по таймеру | zapret fake-quic (шаблон из files/fake, MIT) | низкий | 3 |
| M8 | Расширение mod_http (hostdot/hosttab/pad/domcase/method-варианты) | zapret tpws HTTP-мутации | низкий | 3 |
| M9 | Маркерные и множественные split-позиции | zapret split-pos markers | низкий | 3 |
| M10 | Самодиагностика/советчик: машиночитаемые сигнатуры провалов в логах (`ADVICE:`) + сводка триггеров auto; подсказки аргументов во внешнем Lab | b4 analyzeFailure + PR #385 (validate) | средний | 2–3 |
| M11 | Повторный desync после HelloRetryRequest: 2-й ClientHello TLS1.3 (HRR) сейчас уходит чистым → RST на SNI-DPI | PR hufrea/byedpi#428 (open) | средний | 2 |

### 4.1 Находки ресёрч-раунда (сессия 4) — фиксы и гардрейлы

- **W1. Wake-pipe (PR #431) — ЗАБАКПОРЧЕН В СЕССИИ 5 (VERSION 17.5).**
  `epoll_wait` воркера не просыпался при stop/force-close, если interest-лист пуст
  → поток (и «running»-флаг на стороне встраивающей стороны) жил вечно, каждый
  следующий `nativeStart` падал с «proxy already running». Перенесён патч PR
  (read-end wake-pipe + глобальный `wake_fd` + корректное владение fd: read-end
  закрывает pool через del_event/destroy_pool, write-end — start_event_loop) +
  собственные дополнения: `on_cancel` (SIGINT/SIGTERM) тоже будит воркер записью
  в wake-pipe. **Сторона записи для JNI приложения** (`extern int wake_fd;
  write(wake_fd, "w", 1)`) — в app-репо, см. `ENGINE_INTEGRATION_PLAN.md` §3.
- **B1. Resume-bug в `desync()` — ИСПРАВЛЕН В СЕССИИ 5 (VERSION 17.5).**
  `val->pair->part_sent = curr_part;` присваивался ДО проверки результата `s`
  отправки части (desync.c) → при EAGAIN/частичной отправке/ERR_WAIT часть
  считалась отправленной, и на ретрае её байты молча терялись (соединение
  зависало, TLS ломалось). Фикс: присваивание перенесено после валидации `s`
  (ERR_WAIT/EAGAIN/частичная — часть не запоминается, на ретрае пересылается
  штатной веткой). Семантика resume для «части в SNDBUF» (sock_has_notsent)
  сохранена: offset == pos → ветка part_skip даёт s=0, повторной отправки нет.
  Требует подтверждения на устройстве (A/B + длинная сессия) — см. гейты
  `ENGINE_INTEGRATION_PLAN.md` §5.
- **G1. `-Y` drop-sack без root (issue #408, CVE-2026-53236).** Ubuntu/ряд других
  ядер ограничили `SO_ATTACH_FILTER` (cBPF) для CAP_NET_ADMIN → `-Y` падает с
  «Operation not permitted». На Android без root `-Y` может не работать;
  гардрейл для каталога Lab: `-Y` — только отдельный прогон, не в рабочей формуле.
- **G2. Неглобальный вред (issue #424).** Движок ломает не-HTTP протоколы (SSH, RDP,
  banking-приложения с pinning) через прокси. В приложении маршрутизируются только
  нужные приложения — не расширять список на «весь трафик» с новыми техниками.
- **Уже в нашей базе:** PR #417 (CONNECT-target из request-line, Apple-клиенты; issue #416)
  и PR #427 (группы >32, `1ULL<<id`) — в `97bdf6b` присутствуют (проверено по коду).
- **Не нужно нам:** #430 (SOCKS5-auth outbound — приложение коннектится напрямую),
  #429 (Meson — NDK/CMake), #425 (poll() NOEPOLL-сборки — у нас epoll).

## 5. Этапы: что и в каких файлах меняем

### Фаза 0 — подготовка (нулевой риск для движка)
- 0.1 `git checkout -b engine-upgrade` от `autopilot-b4-style`; тег `baseline-engine-17.3`.
- 0.2 Хранение движка: вариант A (вендоринг) или B (форк) по решению §3. Коммит + верификация (см. шаги A.1–A.7).
- 0.3 Baseline-снимок для A/B: текущие winners (Мегафон/LTE: `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1`), результаты Lab записать в §7 этого файла.

### Фаза 1 — M1 + M2 (основная польза)
Файлы движка:
- `params.h`: поля `fake_mode` (FM_MIRROR), `fake_per`, `fake_repeats`, опции dupsid/padencap в `fake_mod`.
- `desync.c`: `get_tcp_fake` — ветка FM_MIRROR (копия реального CH → `randomize_tls` → `change_tls_sni` → dupsid/padencap); в `desync()` пути DESYNC_FAKE — `send_fake()` перед каждой частью с лимитом числа повторов; fallback на шаблон при нераспознанном CH.
- `main.c`: разбор `-Q mirror`, новых флагов fake-per/repeats, help-текст, VERSION `17.3` → `17.4`.
Файлы Kotlin:
- `StrategyArgs.kt` — парсинг/валидация новых флагов (аддитивно, старые стратегии парсятся идентично);
- `StrategyFamilies.kt` — шаблоны FAKE_MIRROR / FAKE_PER_SEG, учёт новых полей в `keyOf`/`configsAreSimilar`;
- `PromptBuilder.kt` — секция синтаксиса: новые флаги + rationale для LLM;
- `assets/lab_strategies.txt` — стартовые пресеты с новыми техниками.
Верификация: юнит-тесты парсинга (регрессия WinnersCache/LabVerdicts) → `assembleRelease` → установка → A/B на устройстве (baseline vs +M1 vs +M1+M2): success rate, KB/s, confirm 3/3; длинная сессия (видео) — throughput после round 1 не проседает; тег `phase1-ok`.

### Фаза 2 — M7 + M3 + M4 + M2.5 (надёжность и самолечение)
- M7: `--tamper-window <bytes|packets>` — после окна дурение отключается (passthrough); по умолчанию выключено.
- M3: `--seg-delay pos:ms` — пауза перед отправкой части (round 1).
- M2.5: `--fix-seg <ms>` — ожидание освобождения SNDBUF между частями (реализация через краткий wait/poll в desync-цикле, только round 1; выключено по умолчанию).
- M4: триггер `ret` — опрос `TCP_INFO` (`tcpi_retransmits`, `tcpi_rto`) в `on_timeout`/`extend.c`; `-A ...,ret=N` (порог, по умолчанию выключено); смена auto-группы на месте.
Верификация: та же цепочка; отдельная проверка M4 на реальных потерях LTE (ложные срабатывания ≤ порога); тег `phase2-ok`.

### Фаза 3 — M5 + M6 + M8 + M9 (эксперименты через Lab-sweep)
- M5: `--mss <bytes>` в `connect_hook` (`extend.c:597`, вызывается до connect — MSS попадёт в SYN; проверено по коду); по умолчанию выключено; в Lab — профиль только для 443.
- M6: `--udp-bg <sec>` — таймер conev → `desync_udp()`; шаблон QUIC Initial из zapret `files/fake` (MIT — атрибуция в комментарии к файлу) с подстановкой SNI.
- M8: `packets.c::mod_http` — новые режимы (hostdot/hosttab/hostpad/domcase/method-варианты), разбор в `main.c` (`-M` список).
- M9: маркерные позиции в `-s` (`marker+N`: середина SNI, конец хоста и т.п.) + несколько позиций за один флаг.
Верификация: только через Lab-sweep на устройстве; каждая техника включается в стратегию явно; тег `phase3-ok`.

### Релиз
- VERSION движка 17.4 (после фазы 1), app version 2.0.18 (38);
- полный регресс baseline-winners в Lab; старые стратегии работают без изменений;
- релиз-сборка `assembleRelease` + установка на устройство.

## 6. Правила «не сломать работающее» (гейты верификации)

1. Новые флаги по умолчанию выключены; при дефолтах — исполняемый путь идентичен 17.3.
2. Регрессия парсинга: все существующие стратегии из `lab_strategies.txt` и winners-кэш парсятся байт-в-байт как раньше.
3. Сборка движка без новых предупреждений (`-Wall -Wextra -pedantic`).
4. Каждая фаза: `assembleRelease` → установка → smoke → A/B (success rate + KB/s, confirm 3/3) → тег.
5. Откат: `git revert` коммита фазы; baseline-движок всегда восстановим из тега.
6. Ничего не пушим без явной команды пользователя.

## 7. Журнал сессий

### 2026-12-18, сессия 1 (research)
- Сделан анализ ciadpi vs b4 → `docs/CIADPI_ENGINE_UPGRADE.md` (commit `8067272`).
- Проведён ресёрч zapret/zapret2 → §2 этого файла. Ключевое: на Android без рута
  работает только tpws `--socks` (= наша архитектура); переносимы fix-seg, tamper
  cutoff, маркеры, HTTP-мутации, модификаторы фейка, повторы фейка.
- Установлено: движок — чистый сабмодуль на `hufrea/byedpi`; `gh` CLI не установлен;
  licenses: zapret MIT / ciadpi MIT / app GPLv3.
- Составлен план (§3–§6). Код движка не тронут.
- **Решение пользователя (2026-12-18):** хранение изменений движка — **форк на GitHub**
  (вариант B, §3). Старт работ — **отложен** до ручного ревью плана.
- **Следующий шаг (после команды пользователя):** Фаза 0 → шаг B.1 (создание форка;
  предварительно уточнить имя аккаунта/форка GitHub), затем ветка `engine-upgrade` + тег
  `baseline-engine-17.3` + baseline-снимок winners. Код движка до этого не трогать.

### 2026-12-18, сессия 2 (форк готов)
- Пользователь создал форк `CheetahBaris/byedpi-chtb` и склонировал его в
  `C:\Users\CheetahBaris\source\repos\byedpi-chtb`; также установил Visual Studio 2026.
- Обнаружено: `main` форка (`97bdf6b`) на 13 коммитов впереди baseline приложения
  (`ba53229`) — зафиксирован как открытый вопрос Фазы 0 (§3).
- В форке записан `AGENTS.md` (бриф сессии: цели, ограничения, M1–M9, базовый коммит,
  репозитории/сборки, цикл «движок → приложение», первые шаги) — commit `a0170e4`.
  `.vs/` добавлен в `.gitignore`. Доработки будут вестись в отдельной сессии по этому пути.
- Код движка не тронут. Осталось: выбор базового коммита → Фаза 0 (по команде).

### 2026-12-18, сессия 3 (Фаза 0 + Фаза 1: M1+M2 — код движка)
- **Фаза 0 завершена:** базовый коммит — `main`/`97bdf6b` (решение пользователя —
  подхватить 13 фиксов апстрима); ветка `engine-upgrade` создана (от `d541b3b`,
  исходники идентичны `97bdf6b`), тег `baseline-engine-17.3` поставлен.
- **Фаза 1 (M1 fake-mirror + M2 fake-per-segment)** реализована, VERSION 17.3 → 17.4:
  - `params.h`: биты fake_mod — `FM_MIRROR=4`, `FM_DUPSID=8`, `FM_PADENCAP=16`;
    поле `fake_per`. (`fake_repeats` не добавлялся — повторы ограничены бюджетом `fake_per`.)
  - `packets.c/h`: `padencap_tls(buffer, n, room)` — дописывает в клон ClientHello
    расширение Padding (0x0015, 8–40 байт): пересчёт длин записи (offset 3), handshake
    (offset 7) и ext-блока (`skip`); guard'ы: `n == 5 + r_sz`, 16-битный overflow, room.
  - `desync.c::get_tcp_fake`: ветка `FM_MIRROR` — клон настоящего CH → `randomize_tls`
    (всегда для mirror) → `change_tls_sni` (при `-n`; при сбое — fallback на шаблон,
    как у `orig`) → `dupsid` (восстановление SessionID из оригинального CH) → `padencap`;
    аллокация +64 байта под padding. Mirror только для `IS_HTTPS`.
  - `desync.c::desync()`: ghost-префикс — при `--fake-per N` (N>0) перед каждой частью,
    кроме DESYNC_FAKE, отправляется фейк (`get_tcp_fake` + `send_fake` + немедленный
    `restore_state` — возврат TTL и страницы); бюджет N на запрос, счётчик `ghost_sent`
    в `struct eval` (переживает возвраты EAGAIN); только первый запрос
    (`round_count == 1`); сброс вместе с `part_sent` (`reconnect`, новый раунд — `extend.c`).
  - `main.c`: `-G, --fake-per <num>` (0 — выкл.); `-Q` принимает `mirror`, `dupsid`,
    `padencap` (префиксный разбор в cases 'm'/'d'/'p'; `msize=`, `rand`, `orig` — без изменений);
    help-текст обновлён.
  - `README.md`: справка по `-G` и новым модификаторам `-Q`, секция `--fake-per` с примером.
- **Ограничения соблюдены:** все флаги opt-in; дефолты (`fake_per=0`, fake_mod без новых битов) —
  исполняемый путь идентичен 17.3 (в цикле частей одно дополнительное условие, по умолчанию
  не срабатывает); CLI обратно совместим; новых предупреждений нет.
- **Верификация (локально):** NDK r27 (clang 18), `--target=aarch64-linux-android24`,
  `-std=c99 -Wall -Wextra -pedantic` (+ `-Wno-unused -Wno-unused-parameter` как в Makefile):
  полная компиляция+линковка всех 7 `.c` — успех (бинарь ~84 KB); предупреждения только
  pre-existing (`nonstring` в packets.c — есть в baseline; unused-функции/параметры в заголовках).
  Windows-путь не проверялся (нет MinGW/clang-cl на машине; канонический гейт — NDK-сборка).
- **Не сделано / следующий шаг:** Kotlin-интеграция в app-репо (StrategyArgs, StrategyFamilies,
  PromptBuilder, lab_strategies.txt + регрессия WinnersCache/LabVerdicts); `assembleRelease` →
  установка → smoke → A/B (baseline vs +M1 vs +M1+M2, confirm 3/3) → тег `phase1-ok`;
  синхронизация журнала §7 в каноническую копию app-репо. На GitHub ничего не пушилось.

### 2026-12-18, сессия 4 (ресёрч-раунд: PR апстрима, возможности Android, самодиагностика, гайд для 4B)
- Запрос пользователя: возможности движка на Android, что ещё взять из b4/zapret2,
  улучшения, самодиагностика с подсказками аргументов, PR оригинального проекта,
  обновление документации, компактный гайд для локальной слабой модели.
- **Аудит апстрима hufrea/byedpi** (API: все PR + issues): полезны #431 (wake-pipe →
  JNI-перезапуски), #428 (HRR re-desync → TLS1.3), #385 (`-z/--validate` аргументов),
  #426 (fallback на другой proxy при timeout/reset), #424 (ломает не-HTTP протоколы),
  #408 (CVE-2026-53236 → `-Y` без root не работает), #416/#417 (Apple CONNECT — уже в базе),
  #427 (>32 групп — уже в базе), #430/#429/#425 (не нужны). Детали — §4.1 и §8
  `CIADPI_ENGINE_UPGRADE.md`.
- **Механики движка проверены по коду** (для дизайна M10 и гардрейлов):
  - TTL: fake (`-f`, `-G`) и UDP-fake (`-a`) → `-t` или `DEFAULT_TTL=8`
    (desync.c:249, 372, 786); disorder (`-d/-q`) → TTL=1 (desync.c:667);
    после fake/UDP — восстановление на `params.def_ttl`. `-g def-ttl` влияет только
    при `custom_ttl` (extend.c:187). Вывод: auto-TTL — это сетка `-t 3..9` в Lab,
    все хуки в движке уже есть (аналог nfqws autottl не нужен).
  - detect/auto: биты `DETECT_HTTP_LOCAT=1/TLS_ERR=2/TORST=8/CONNECT=16` (params.h:32–35),
    разбор `-A t,r,s,n,c[,p=N]` (main.c:919–928), переключение групп `on_trigger`/
    `on_torst` (extend.c:358–459), per-IP кэш выигравших параметров с detect-битами
    и TTL (`-y`/`-u`, extend.c:335–395, mpool.c dump_cache).
  - Вывод для M10: движок уже знает «какой триггер сработал» — не хватает
    машиночитаемой строки в лог + сводки в конце. Дизайн: движок не думает, а рапортует
    (никакого LLM внутри); приложение парсит и переставляет семейства
    (`StrategyFamilies.familiesForFailure` уже существует).
- **Создан `docs/STRATEGY_GUIDE_COMPACT.md`** — компактный гайд для локальной 4B-модели:
  справочник аргументов (ровно те, что пропускает `StrategyArgs.kt`), формат pos_t,
  сигнатуры провалов (`ProbeFailureKind`) → действия, алгоритм подбора кандидатов,
  фильтрация по эффективности (победа/страйк/confirm 3/3/вердикты), JSON-схема ответа
  (совместима с `PromptBuilder.parseAnalysis`), 2 примера разбора. **На английском**
  — экономия токенов (~0.28 tok/char латиница против ~0.55 кириллица по эвристике
  `PromptBuilder.estimateTokens`; гайд ~3 KB ≈ вдвое дешевле). Явно помечены
  флаги 17.4, которых ещё нет в приложении (`-G`, `-Q mirror/dupsid/padencap`) —
  модель их не предлагает, пока интеграция не сделана.
- **Документация обновлена:** §0 и §4 этого плана, §8 `CIADPI_ENGINE_UPGRADE.md`
  (ресёрч-раунд: PR-аудит, Android-аудит, дизайн M10, integration gaps), `AGENTS.md`
  (состояние, первые шаги).
- **Не сделано / следующий шаг:** (1) Kotlin-интеграция Фазы 1 в app-репо + гейты
  (NDK → assembleRelease → устройство → A/B → `phase1-ok`); (2) решение по backport
  W1 (wake-pipe) и фиксу B1 (resume-bug) — оба малые, но требуют теста на устройстве;
  (3) M11 (HRR) и M10 — в Фазу 2; (4) push в форк — только по команде пользователя.

### 2026-12-18, сессия 5 (баги движка, VERSION 17.5, сборка + CI, план интеграции)
- Команда пользователя: в этой сессии — всё, что касается движка; баги править;
  собрать движок и проверить пайплайн, чтобы его можно было скачать с GitHub;
  интеграцию в app-репо делать там (отдельная сессия) по плану.
- **B1 (resume-bug) исправлен** (`desync.c`): `part_sent = curr_part` перенесено
  после валидации `s` (ERR_WAIT/EAGAIN/частичная отправка больше не «съедают»
  часть при ретрае). Анализ контракта resume сделан по коду: `buff->offset`
  двигается в `on_tunnel` (proxy.c:743–791) между попытками, `part_sent` должен
  указывать на последнюю ПОЛНОСТЬЮ отправленную часть; ветка `curr_part == part_skip`
  при offset == pos даёт s=0 (часть уже в SNDBUF — не дублируется).
- **W1 (wake-pipe) забакпорчен** (`proxy.c`, backport PR hufrea/byedpi#431):
  `wake_fd` + `on_wake` (drain + `pool->brk = 1` + return -1 → del_event закрывает
  read-end), pipe в `start_event_loop` (O_NONBLOCK, fallback при ошибке),
  unpublished-close write-end после `destroy_pool`. Сверх PR: `on_cancel`
  (SIGINT/SIGTERM) будит воркер записью в wake-pipe. Сторона записи для JNI —
  в app-репо (интеграционный план §3).
- **VERSION 17.4 → 17.5** (`main.c`); README: секция «Сборки этого форка».
- **Верификация:** NDK r27 clang 18, aarch64-linux-android24 — и бинарь, и
  `libbyedpi.so` (shared, `-DANDROID_APP -llog` — как production CMakeLists app-репо)
  компилируются+линкуются, новых предупреждений нет (единственное — pre-existing
  `nonstring` packets.c:48).
- **CI:** создан `.github/workflows/build.yml` — jobs: android-aarch64 (NDK-clang
  из preinstalled NDK runner-а: CLI + shared lib с logcat), linux-x86_64 (make +
  smoke `-v`), release (на тегах `v*` — GitHub Release через gh). Артефакты:
  `ciadpi-aarch64`, `libbyedpi-aarch64.so`, `ciadpi` (linux).
- **CI release-джоб отлажен до зелёного** (3 итерации, коммиты 96f9429 →
  d839ac1 → a155c08): (1) без checkout gh не мог определить репозиторий →
  `--repo "$GITHUB_REPOSITORY"`; (2) флага `--clobber` у `gh release create`
  не существует (unknown flag) → убран; (3) checkout притягивал каталог
  `dist/` апстрима (linux/docker/bsd/windows-упаковка) и `find dist` подхватывал
  его файлы, включая дубли README → 422 «ReleaseAsset.name already exists» →
  артефакты теперь в изолированный `release-assets/`, checkout убран, шаг
  идемпотентен (существующий/частичный релиз удаляется и создаётся заново).
  Секреты/переменные не нужны — всё на дефолтном `GITHUB_TOKEN`
  (`permissions: contents: write`). **Релиз `v17.5` опубликован**
  (ciadpi-aarch64, libbyedpi-aarch64.so, ciadpi linux) — движок скачивается
  с GitHub: https://github.com/CheetahBaris/byedpi-chtb/releases/tag/v17.5
- **План интеграции** создан: `docs/ENGINE_INTEGRATION_PLAN.md` (gitlink на форк,
  Kotlin-флаги, JNI wake_fd, гайд 4B, гейты, кандидаты M11/M4/M3/M2.5/M7/M10).
  Скопирован в docs app-репо + создан AGENTS.md app-репо для новой сессии.
- Ветка `engine-upgrade` + теги `baseline-engine-17.3`, `v17.5` запушены в origin
  (форк) — по явной команде пользователя («проверь пайплайн чтоб можно было его
  качать с гитхаба»).
- **Не сделано / следующий шаг:** интеграция 17.5 в ByeByeDPI-x-tg-ai — отдельная
  сессия в app-репо по `ENGINE_INTEGRATION_PLAN.md`; после неё — гейты и тег
  `phase1-ok`. Кандидаты движка (M11 HRR, M4 ret, M3/M2.5, M7, M10) — Фаза 2,
  по мере надобности.