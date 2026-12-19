# AI Lab port to ByeByeDPI-Plus — Design

Date: 2026-12-19
Status: approved by user («приступай», 2026-12-19)
Source: `C:\Users\CheetahBaris\AndroidStudioProjects\ByeByeDPI-x-tg-ai`, branch `autopilot-b4-style` @ `b4e9aed`
Task: AGENTS.md #4 (AI Lab port)

## Intent

AI Lab — экран подбора стратегии **вместе с ИИ**: fallback, когда встроенные способы
(пресеты, Smart Synthesizer, ручной TestActivity) не помогли. Режим по описанию пользователя:
«Если не получается подобрать способами уже встроенными можно открыть экран подбора вместе с ИИ
где весь функционал уже у нас есть. Там запустится еще раз подробный первый прогон, возьмем
лидеров и отправим модельке, и дальше пойдет работа». Плюс явное требование: **«стоит слать
ADVICE нейронке»** — счётчики ADVICE движка должны попадать в промпт LLM.

Lab работает на полном функционале движка форка (ciadpi 17.3-max + наши M11/M4/M7/M10/M3/M2.5
флаги), а не на урезанном.

## Goals

1. Перенести Lab целиком (20 Kotlin-файлов ~5500 строк + `activity_lab.xml` 1431 строка +
   assets) в форк, стилизованный под UI-паттерны форка.
2. ADVICE → prompt pipeline: счётчики движка (torst/tls_err/redirect/connect/ret) по каждой
   протестированной стратегии — в анализ LLM и в финальный summary.
3. Пресеты источника как дефолты: `lab_sites.txt`, `lab_strategies.txt` (LTE-winners) в посев
   кандидатов.
4. Точки входа: меню MainActivity + кнопка в TestActivity (путь «встроенное не помогло»).

## Non-goals

- Не менять поведение TestActivity / SmartStrategySynthesizer / их SiteCheckUtils — у Lab будет
  собственный более богатый пробер.
- Никаких новых Gradle-зависимостей (gson 2.14.0 уже есть; LLM — через HttpURLConnection).
- Не менять дефолтное поведение движка (ADVICE-добавления аддитивны).
- Не трогать hev-socks5-tunnel и tgws.
- Не пушить на GitHub (конвенция проекта: локальный main).

## Approach

Выбран: **порт Lab из источника 1:1 + 4 интеграционных дельты** (ADVICE-pipeline, богатый
пробер, рестайл UI, seeding `lab_strategies.txt`).

Отклонённые альтернативы:
- *Пересобрать минимальный Lab на швах SmartStrategySynthesizer* — потеряются 5500 строк
  обкатанного механизма подбора (семейства стратегий, мутации, winners-cache, confirm-policy,
  session-compaction, LLM-discovery, уведомления); пользователь просил «весь функционал».
- *Встроить Lab в TestActivity* — смешает два харнеса и lifecycle TestService; Lab в источнике
  — standalone-активность со своим движком на порту 1081.

## Parts

### A. ADVICE pipeline (единственное изменение движка в задаче)

Движок `app/src/main/cpp/byedpi/`:
- `extend.c`: счётчики уже существуют — file-static atomics `advice_n_torst/tls_err/redirect/
  connect/ret` (~:805–809), инкремент в `on_trigger()`, `advice_summary()` печатает
  ADVICE_SUMMARY при shutdown. Добавить:
  - `advice_reset()` — обнулить все 5 счётчиков;
  - геттер для JNI: `{"torst":N,"tls_err":N,"redirect":N,"connect":N,"ret":N}`.
- `main.c`: вызывать `advice_reset()` при старте — процесс `:native` переживает перестарты
  движка, без сброса счётчики накапливались бы между стратегиями.
- `byedpi-jni.c`: расширить JSON `jniGetStats()` полем `"advice":{...}` (символы JNI остаются
  `Java_io_github_romanvht_byedpi_core_ByeDpiProxy_*`).
- Строки ADVICE/ADVICE_SUMMARY в logcat — без изменений (диагностика пользователя).

Kotlin:
- `data/EngineStats.kt`: поле advice (lenient parse — нет поля = нули).
- Lab `probeStrategy`: после проверки сайтов, до остановки движка — `queryStats()` → advice-
  снимок в `StrategyResult`.
- `PromptBuilder.user()`: ADVICE-колонка/блок по каждой стратегии; `summaryUser()` — advice
  baseline + best. Модель получает движковый evidencia: высокий `redirect` → DPI перехватывает
  TLS; высокий `torst` без `ret` → соединения убиваются до ответа.

### B. Богатый пробер (порт, переименование)

Источник: `utility/SiteCheckUtils.kt` (rich: per-site `ProbeFailureKind`, stall-детект, kbps,
attemptPause, confirm pause) + `utility/ProbeOutcome.kt` (`enum ProbeFailureKind`: DNS_FAIL,
CONNECT_TIMEOUT, STALLED, RST_IMMED, TLS_ERROR, BLOCK_PAGE, HTTP_ERROR, CORRUPTED, TRUNCATED,
TOO_SMALL, UNKNOWN).

В форке уже есть свой `SiteCheckUtils` (возвращает `List<Pair<String,Int>>`, использует
TestService) — **не трогаем**. Богатую версию портируем как `utility/LabProber.kt` +
`utility/ProbeFailureKind.kt` (имя ProbeFailureKind в форке свободно). Ссылки в LabRunner /
StrategyFamilies / PromptBuilder / LabVerdicts / LabTypes — на новые имена.

### C. Рестайл UI

Источник: Material 2, одна `LabActivity`, 3 таба (Подбор/Настройки/Итоги) через TabLayout,
`activity_lab.xml` (~75 id), кастомный `LabJournal` (карточный лог), fullscreen-редакторы,
кнопки LLM-скана и проверки.

Форк: базовая тема `Theme.MaterialComponents.DayNight.NoActionBar` (M2-компоненты), M3 dynamic
colors на API 31+, свой слой атрибутов (`appBg`, `appCardBg`, `m3_*`). TabLayout в форке ещё не
используется, но идёт с material 1.13.0 — работает под обе темы.

Рестайл = **под паттерны форка**: секционные карточки в стиле настроек/статистики форка
(appCardBg, отступы/скругления форка), toolbar через паттерн `setupToolbar()`, цвета
`lab_card_stroke`/`lab_journal_bg`/`lab_hero_bg` → `values-night/colors.xml` форка. Не гнаться
за чисто-M3 виджет-заменами — сам форк это M2-компоненты + M3-палитра; Lab должен выглядеть
родным для форка.

Локали: в форке values (default), en, tr, vi, kk — тот же набор, что у источника. Строки Lab
раскладываются по локалям согласно языку каждого файла (язык default-strings форка проверить
при реализации; у источника default = русский).

### D. Seeds + точки входа

- Assets: `lab_sites.txt` (23 строки, мобильный пресет сайтов — грузится loadPresetList);
  `lab_strategies.txt` (20 строк: LTE-winner `-X -I 0.0.0.0 -s1+s -d3+s -o2 -r-5+se -a1` +
  варианты ±1 offset + decoys). В источнике `lab_strategies.txt` кодом НЕ грузится (мёртвый
  ассет) — wired'им: загрузчик базовых стратегий LabRunner читает `proxytest_strategies.list`
  форка (24 стратегии) **плюс** `lab_strategies.txt`, дедуп через normalized parse.
- Вход 1: `menu_main.xml` → `action_ai_lab` → ветка в MainActivity (паттерн существующего
  пункта stats, MainActivity.kt:339–342).
- Вход 2: кнопка «AI Lab» в TestActivity (видна всегда, рядом с кнопками Synth/Apply — без
  порогов «плохих результатов»; фрейм «fallback» у пользователя — рекомендация, не gate).
- Manifest: `.lab.LabActivity` (exported=false, label из strings).

### E. Runtime-интеграция (lifecycle, порты, guard)

- Lab-пробы: throwaway `NativeEngine(Mode.Proxy)` на `127.0.0.1:1081` (порт источника; прокси
  приложения — 1080). Движок останавливается после каждой стратегии (поведение источника,
  NonCancellable finally).
- До прогона: остановить основной движок по паттерну TestService (`ServiceManager.waitStop()`);
  lifecycle throwaway-движка — точно как в TestService (проверен на форке).
- Guard: Lab не стартует, пока `TestService.isRunning || SmartStrategySynthesizer.isRunning`
  (переиспользовать `ServiceManager.isBusyTesting`).
- Apply: только confirmed-стратегия → ключи `byedpi_cmd_args` + `byedpi_enable_cmd_settings`
  default-prefs форка (существуют, проверено) через `NetworkProfileUtils.saveActiveCmdArgs`
  (profile-aware, чтобы Wi-Fi/mobile профили не рассинхронизились), `HistoryUtils.addCommand`,
  restart если запущен.
- LLM: OpenAI-compatible `POST {baseUrl}/chat/completions`; дефолт `http://127.0.0.1:1234/v1`
  (LM Studio); base_url/api_key/model — поля Lab-настроек, персист в prefs `"lab"`; никаких
  хардкод-ключей; Bearer только при непустом ключе; retry-лестница (полный → без optional →
  минимальный body) + circuit breaker как в источнике; SSE-стриминг и SessionCompactor — как в
  источнике.

## Constraints

- Движок: clang NDK `-std=c99 -Wall -Wextra -pedantic` без новых предупреждений (pre-existing:
  error.h:66 `##__VA_ARGS__`, extend.c:1062 `%zd`, packets.c:48 nonstring attribute).
  Дефолты байт-идентичны 17.3-max.
- minSdk 21 / targetSdk 34 / compileSdk 36. При порту проверить использование API ≥22 в коде
  Lab (источник — форк того же приложения, minSdk совпадает; риск низкий, но `java.time` и
  подобные проверить).
- Никаких новых Gradle-зависимостей.
- Коммиты: напрямую в локальный `main`, без push.
- Лицензии: код Lab — из того же upstream (GPL-3.0), совместим; атрибуция hufrea + версия
  17.6-max — отдельная задача #5, после этой.

## What's left to the builder (implementation-time choices)

- Точное распределение строк Lab по локалям (язык default-strings форка).
- Placement кнопки «AI Lab» в `activity_proxy_test.xml`.
- Timing advice-снимка vs гонка engine-stop (при необходимости паттерн `select { engineExit /
  check }` из TestService).
- Версионные guard'ы notification-канала Lab (API 26+) — как в источнике.

## Follow-ups (вне scope этого дока)

- Задача #5: THIRD_PARTY_NOTICES (hufrea/byedpi MIT) + решение по `CIADPI_VERSION` 17.3-max →
  17.6-max.
- Обновление AGENTS.md (системный промпт вкладки) и long-term memory под новое состояние.
- Device smoke: пользователь гоняет Lab против своей LM Studio; проверка logcat.