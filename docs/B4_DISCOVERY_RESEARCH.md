# Ресёрч: автоподбор стратегий в b4 (DanielLavrushin/b4) — по исходникам

Дата: 2026-12-17. Источник: `src/discovery/*.go` (Go, NFQUEUE), commit `309af19`
(ветка main, релиз v1.95.3). Прочитаны: `preset.go`, `types.go`, `discovery.go`,
`phases.go`, `optimize.go`, `ttl.go`, `payloads.go`, `cache.go`, `history.go`,
`confirm.go`, `deadend.go`, `fetch.go`, `groups.go`, `carrierseed.go`.
Дополнительно: docs.b4core.app/docs/discovery и /docs/internals/discovery.

## 0. Главный вывод

В поиске b4 **нет ни обучения, ни ML, ни LLM** (LLM-интеграция — только MCP
для внешнего запуска Discovery). Весь «автопилот» — детерминированный поиск из
пяти механизмов:

1. **Рукописный каталог пресетов** (`GetPhase1Presets`, 19 шт.), каждый размечен
   **семейством техники** (`StrategyFamily`) и приоритетом, отражающим полевой
   опыт против ТСПУ. Пресеты — осмысленные комбинации техник, а не случайные строки.
2. **Классификация провала baseline** (`analyzeFailure` → `suggestFamiliesForFailure`)
   — перестановка приоритета семейств под конкретный тип блокировки.
3. **Tuning параметров только тех семейств, что сработали** (`optimize.go`):
   линейный sweep TTL, **двоичный поиск** позиции фрагментации, ротация fake-стратегий,
   сетка shuffle×delay. Целевая функция: сначала «открылось», затем скорость KB/s.
4. **Постоянная память победителей** (`cache.go`, `history.go`): кэш ≤50 записей с
   дедупликацией по «сходству техник» и правилом **3 фейла подряд — удалить**;
   история ≤100 записей per-domain с топ-12 «запасных» стратегий.
5. **Честные вердикты** (`Outcome`): не всё лечится стратегиями —
   `address_blocked` (адрес не грузится ни с чего → нужен VPN), `gateway_intercepted`
   (перехват на первом хопе), `bad_link` (сам сайт отвечает ошибкой), `unresolved`.

Плюс два усилителя качества проб: **детект block-страниц** и **подтверждение
3/3 запросов подряд** перед «применить».

## 1. Оркестрация: фазы и порядок

Фазы (`DiscoveryPhase`): `dns_detection → baseline → cached → strategy_detection
→ optimization → combination → confirmation → page_hosts`.

Порядок исполнения (по коду):

1. **DNS-фаза**: детект отравления DNS, DoH-серверы, альтернативные IP,
   перехват шлюзом. Если все домены transport-blocked и альтIP нет → вердикт
   `address_blocked`, поиск не начинается.
2. **Baseline** (пресет `no-bypass`): открывается ли что-либо вообще.
   Baseline работает → `works_without_bypass` (ничего не применяем).
3. **Dead-end фикс**: если http-URL на **всех** стратегиях отвечает одинаковым
   4xx (и тело < minSuccessBytes) → автоапгрейд URL на `https://` и ретест
   кэша/сетов/hub-пресетов (иначе сайт «зашивает» результаты).
4. **Payload-детект**: на базе `combo-pastseq` прогоняются варианты fake-payload
   (STUN / Default1 / Default2 + пользовательские дампы). Победитель по скорости
   запоминается (`bestPayload`) и подставляется во **все** последующие пресеты
   через `applyBestPayload` — одна переменная, отсортированная один раз.
5. **Кэш победителей** (`PhaseCached`): сортировка failedRuns↑ → successCount↓ →
   speed↓. Свой вердикт по каждой: открыла → `MarkPassed` (счётчик фейлов в 0),
   проиграла заблокированному сайту, который открыла другая стратегия →
   `MarkFailed`; **3 фейла подряд → запись удалена**.
6. Текущий рабочий сет + **Community Hub** (публикованные сеты).
7. **Strategy detection (Phase 1)**: провал baseline классифицируется, очередь
   пресетов **переставляется** под тип провала; каждый пресет тестируется
   на всех доменах; собираются `workingFamilies`.
8. **Optimize (Phase 2)**: для каждого working family выбирается **представительный
   домен** (макс. скорость этого семейства в Phase 1), параметры крутятся только
   на нём, потом победитель валидируется на всех доменах.
9. **Combining (Phase 3)**: комбинации сработавших семейств (+ «aggressive»
   kitchen-sink, если сработало ≥2 семейств).
10. **Strategy groups**: жадная группировка доменов по победителю (покрытию).
11. **Confirming**: победитель должен пройти **3/3** запросов (пауза 2 с между
    попытками); не прошёл → `demoteWinner` («not reproducible»), пересчёт best,
    до 3 раундов подтверждений.
12. **Page hosts** (опционально): добор доменов из ресурсов открытой страницы.

Весь бюджет проверок пишется в `TotalChecks`/`CompletedChecks` — прогресс честный.

## 2. Каталог Phase 1 (`preset.go`) — структура и приоритеты

Каждый пресет: `{Name, Description, Family, Phase, Priority, Config}`.
Семейств всего 25 (`types.go`); в Phase 1 заняты: none, combo, tcpmd5, desync,
incoming, disorder, fake_sni.

| Priority | Name | Family | Суть |
|---|---|---|---|
| 0 | `no-bypass` | none | baseline: ничего не делать |
| 1 | `combo-pastseq` | combo | combo-фрагментация + fake pastseq + задержка 20–70 мс — «самая частая рабочая конфигурация для ТСПУ» |
| 2 | `combo-timestamp` | combo | то же, fake-стратегия timestamp (−600000) |
| 3 | `combo-random` | combo | то же, randseq |
| 4 | `md5-combo-pastseq` | tcpmd5 | combo + pastseq + опция TCP MD5 |
| 5 | `md5-combo-timestamp` | tcpmd5 | combo + timestamp + MD5 |
| 6 | `postrst-combo-pastseq` | desync | **RST после ClientHello** (TTL 7, count 3) + combo + pastseq |
| 7 | `postrst-combo-timestamp` | desync | то же + timestamp |
| 8 | `md5-postrst-combo` | none | MD5 + PostRST + combo — «full TSPU combo» |
| 9 | `incoming-fake-combo` | incoming | **входящие fake-пакеты** — обход троттлинга ТСПУ на 16KB |
| 10 | `incoming-reset-combo` | incoming | RST по входу на 10–18KB — сброс байтового счётчика DPI |
| 11 | `combo-duplicate` | combo | combo + **дублирование пакетов** ×2 (переживает потери ISP) |
| 12 | `disorder-aggressive` | disorder | disorder(jitter 0.5–2.1 мс) + desync ACK ×15 + drop-sack — «для агрессивного DPI» |
| 13 | `full-bypass` | none | kitchen sink: MD5 + PostRST + incoming + timestamp |
| 14 | `multidisorder-combo` | combo | fake **перед каждым сегментом** + reverse + MD5 |
| 15 | `multidisorder-inverted` | disorder | как 14, но payload инвертирован |
| 17 | `fake-ttl6-md5` | fake_sni | **только fake, без фрагментации** — для DPI, который собирает TCP целиком |
| 18 | `fake-ttl8` | fake_sni | то же без MD5 (пути, где опция вырезается) |
| 19 | `fake-mirror-ts` | fake_sni | полный ClientHello-«зеркало» с подменённым SNI + старый timestamp |
| 20 | `fake-mirror-badsum` | fake_sni | то же с плохой TCP-контрольной суммой |

Ключевые наблюдения:

- Приоритеты — **полевого опыт**: сначала «самое частое», затем тяжёлая артиллерия,
  в конце — «чистые» техники без фрагментации (авторы прямо пишут в комментарии,
  что без них DPI, реассемблирующий TCP, «непробиваем ни на одной фазе»).
- Общий UDP-фон у всех: fake QUIC/STUN-пакеты (FakeLen 64, FilterQUIC=sni).
- Базовые числа, с которых начинают все combo-пресеты: `ConnBytesLimit 19`,
  `Seg2Delay 20–30`, `Seg2DelayMax 50–90`, fake `SeqOffset 10000`, `SNISeqLength 1`.

## 3. Критерий успеха — эталон для нашей пробы (`fetch.go`)

Правила (по порядку), GET на CheckURL, TLS-верификация выключена
(InsecureSkipVerify — fake-пакет всё равно ломает проверку), maxRead = 100KB:

- **HTTP 400 → провал**: «сервер ответил 400, стратегия испортила запрос»
  (наша стратегия повреждает поток — это НЕ успех).
- **HTTP 451 → провал**: «ISP block page».
- **HTTP 5xx → провал**.
- Редирект на известный домен block-страницы → провал `blockPageRedirect`.
- **Первые 4KB тела** → `DetectBlockPageBody`: сигнатуры страниц блокировки
  провалят запрос ещё до дочитывания.
- **Хвост 64 байта содержит `</body></html>`** → успех (страница дочитана).
- Есть Content-Length и получено <90% → провал «truncated: N/M bytes».
- Прочитано < **1024 байт** (minSuccessBytes) → провал «insufficient data».
- Иначе → успех.
- **Stall-таймер: 2 с без новых байт → abort** («stalled after N bytes»).
- **Скорость**: `Speed = bytesRead / duration` — именно она цель tuning'а.
- IP берутся из DNS-фазы (pin), максимум 2 fallback-адреса; свежие DNS-lookup'ы
  не делаются (отравленный резолвер их всё равно убьёт).

Сравнение: наш `SiteCheckUtils` засчитывает успех при любом скачанном теле,
включая HTTP 403/404-заглушку ТСПУ. Это главный источник ложных «побед».

## 4. Классификация провала → перестановка очереди (`phases.go`)

```
analyzeFailure(result):
  "reset"/"rst" в ошибке + длительность < 100 мс → FailureRSTImmediate
  "timeout"/"deadline"/"stalled"                 → FailureTimeout
  "tls"/"certificate"                            → FailureTLSError
  иначе                                          → FailureUnknown

suggestFamiliesForFailure(mode):
  RSTImmediate → [desync, fake_sni, syn_fake]   (RST-вброс → свои RST/fake)
  Timeout      → [tcp_frag, tls_record, oob]    (пакеты «съедает» → фрагментация)
  Unknown      → без перестановки
```

`reorderByFamilies` — стабильная сортировка: приоритетные семейства вперёд,
остальные сохраняют исходный порядок каталога. То есть **тип блокировки
управляет очередью**, а не перебор вслепую.

## 5. Tuning (`optimize.go` + `ttl.go`) — как именно крутятся параметры

Целевая функция везде одна: `Status == Complete`, среди работающих — максимум
`Speed` (KB/s). Все поиски — на **одном** representative-домене (макс. скорость
семейства в Phase 1), затем валидация на всех.

- **TTL fake** (`findOptimalTTL`): линейный sweep `[3,4,5,6,7,8,9,10,12,15]`,
  **первый работающий = минимальный** (двоичный поиск невозможен: рабочее окно
  ограничено с двух сторон — слишком низкий не доходит до DPI, слишком высокий
  ломает соединение на сервере). Результат мемоизируется на весь прогон
  (`optimalTTL`, `ttlProbed`). Ни один не сработал → честный вывод: «путь
  отбрасывает low-TTL сегменты — family идёт без fake, только full-TTL
  tcp_check/timestamp».
- **Fake-стратегия**: ротация `[pastseq, timestamp, ttl, randseq]` при найденном
  TTL; выбирается по скорости.
- **Позиция фрагментации** (`findOptimalPosition`): **двоичный поиск** 1..16 —
  «успех → high = mid» (ищем минимальную работающую позицию). Для TLS-записи
  (`optimizeTLSRec`) — двоичный поиск 1..64.
- **Combo** (`optimizeCombo`): 3-шаговый — TTL sweep → ротация стратегий →
  сетка `shuffle {middle, full, edges} × delay {30, 100, 200} мс` (8 комбинаций).
- **Fallback** (`optimizeWithPresets`): если спецоптимизатора нет — полный
  sweep Phase-2 сетки семейства, победитель по скорости.
- **Payload** (`testPresetWithBestPayload`): если лучший payload уже найден —
  подставляется сразу; иначе цикл по payload'ам с обновлением знания
  (`updatePayloadKnowledge`) — знание копится внутри прогона.

Phase-2 сетки (`GetPhase2Presets`) — это уже «ручные hill-climbing наборы»:

| Семейство | Что крутится |
|---|---|
| incoming | mode {fake,reset,fin,desync} × strategy {badsum,badseq,badack,rand,all} × TTL {4..13} × count {1..10} × пороги reset |
| combo | shuffle {middle,full,edges} × delay {50..200}; fake-per-segment {1,3,5}×{reverse,full}; seq-overlap {64,256,681} |
| tcp_frag | pos {1,2,3,5,10} × reverse; middle-sni |
| disorder | shuffle × delay {0..20}; jitter {0.5–1.5, 1–3, 2–5} мс; seq-overlap; TLS-header-overlap паттерны {16 03 03 00 00 / 16 03 01 00 00} |
| fake_sni | TTL {3..9} ±MD5 ±без-фрагментации; mirror ±split; seqLen {1,2,3,5}; 6 стратегий; 6 типов payload |
| desync | mode {rst,fin,ack,combo,full} × TTL {3..9} × count {2,5,10,15} = 120 вариантов |
| extsplit / firstbyte / tlsrec / oob / ipfrag / sack / synfake / delay / hybrid | позиция/длина/задержка по своей сетке |

## 6. Combining (Phase 3) — `GetCombinationPresets`

Скучно и уместно: если работают и фрагментация (tcp/tls/oob), и fake —
склейка лучших параметров (`combo-frag-fake`); SACK + фрагментация
(`combo-sack-frag`); если сработало ≥2 семейства — «aggressive» kitchen-sink
(ConnBytesLimit 1, Seg2Delay 5, SynFake 256, UDP fake 128, frag pos1 reverse,
fake pastseq TTL7 seqLen3). Ничего экзотического — **комбинация победителей
их же параметров**, а не новый поиск.

## 7. Подтверждение (`confirm.go`)

- `confirmTries = 3`, пауза `confirmDelay = 2с`, до `confirmRounds = 3` раундов.
- Конфиг собирается **как при реальном деплое** (strip targets) — подтверждается
  то, что будет применено.
- Победитель проходит < 3/3 → `demoteWinner`: статус=failed,
  error=`"not reproducible: only N of 3 tries passed"`, пересчёт `determineBest`,
  новый раунд. После 3 раундов — «отчётуется как unconfirmed», но не выдаётся
  за гарантию.
- Baseline-домены и `works_without_bypass` не подтверждаются — им стратегия не нужна.

## 8. Память победителей (`cache.go` + `history.go`)

**discovery_cache.json** — «что срабатывало раньше»:

- Запись: `{Config, Family, SuccessCount, FailedRuns, LastSuccess, OriginDomain,
  Speed}`; максимум **50** записей, вытеснение «наименее успешной»
  (failedRuns↑ → successCount↓ → lastSuccess↑).
- **Дедупликация по сходству, не по равенству** (`configsAreSimilar`):
  сравниваются только 9 существенных полей — Fragmentation.Strategy /
  ReverseOrder / MiddleSNI, Faking.Strategy / TTL / SNI, DropSACK, desync-mode,
  тип fake-payload. Различия в числах (delays, offsets) — та же стратегия.
- **Правило 3-страйков**: `MarkFailed` инкрементится только когда стратегия
  проиграла на заблокированном сайте, который **другая стратегия открыла**;
  3 подряд → запись удалена. Успех обнуляет счётчик.
- Сохраняются только победы на сайтах, которые **не** открылись без обхода
  (`loadedBy` отсекает plain-фиксы), и не сохраняются пресеты текущего сета.
  `RulesChanged` → весь кэш игнорируется (инвалидация после смены правил).
- Выдача в приоритете: failedRuns↑ → successCount↑ → speed↑.

**discovery_history.json** — отчётность per-domain: ≤100 записей (одна на домен,
замена при повторе), полный результат прогона, `Outcome`, `Set` победителя и
**≤12 alternates** (запасные, отсортированные по скорости) — «план Б» всегда под рукой.

## 9. Группировка сайтов по победителям (`groups.go`)

Жадный алгоритм: среди всех успешных пресетов выбирается тот, что покрывает
**больше всего ещё не покрытых доменов**; ничья → ранг `(phaseRank, priority,
cachedIndex)`. Группа = {победитель, домены, медианная скорость}; сет сужается
до доменов группы. Итог: не один «лучший на все», а раскладка сайтов по
нескольким стратегиям.

## 10. Вердикты (`types.go` Outcome + `deadend.go` + `discovery.go`)

| Outcome | Когда | Что делать пользователю |
|---|---|---|
| `works_without_bypass` | baseline открылся | ничего не применять |
| `found` | победитель найден и подтверждён | применить |
| `address_blocked` | транспорт блокируется, альтIP нет | **DPI ни при чём → VPN/прокси** |
| `gateway_intercepted` | TCP отвечает первый хоп | локальная сеть/ISP-перехват, стратегии бессильны |
| `bad_link` | сайт отдаёт HTTP-ошибку без всякой стратегии | битый сайт в списке, исключить |
| `unresolved` | имя не резолвится | проблема DNS, не DPI |
| `not_found` | все стратегии проиграли | честное «ничего не найдено» |

Dead-end правило: одинаковый 4xx на всех стратегиях + малое тело → URL
автоапгрейдится http→https и результаты сайта сбрасываются.

## 11. Что переносимо в наш случай (ciadpi, Android, без root)

b4 работает через NFQUEUE и умеет то, чего ciadpi не даёт: incoming-пакеты,
дублирование, desync с TTL/count, syn-fake, combo-shuffle, seq-overlap,
IP-фрагментацию, per-segment fake. **Эти семейства перенести некуда** —
наш потолок = аргументы ciadpi (см. `StrategyArgs.kt`):

- `-s pos` split, `-d pos` disorder, `-o pos` oob, `-q` disoob,
  `-r pos` tlsrec, `-f pos` fake-позиция, `-t ttl` fake TTL, `-g ttl` def-ttl;
- `-A trsnc,p=X` — встроенный auto-режим ciadpi; `-L son` auto-mode;
- `-S` md5sig, `-Y` drop-sack, `-Q ro,msize=N` fake-tls-mod, `-O offset`,
  `-l data` fake-data, `-e data` oob-data, `-n домен` fake-sni, `-a` udp-fake,
  `-K proto`, `-M mod-http`, `-H hosts`, `-R round`, `-T timeout`.

Значит каталог семейств у нас будет ~12 (baseline, auto, fake-ttl-sweep,
fake-sni, split, disorder, oob, tlsrec, md5, drop-sack, fake-mod, udp-fake),
зато **всё остальное переносится один-к-одному**: фазы, критерий успеха,
классификация провалов, TTL sweep / двоичный поиск, подтверждение 3/3,
память 50 записей + 3 страйка, вердикты «блок не DPI», скорость как цель.