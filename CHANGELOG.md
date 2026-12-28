# Changelog

All notable changes to **ByeByeDPI+** are documented in this file.  
Format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.4.3] — 2026-12-28

### Fixed
- **Скачанный APK обновления больше не занимает память без дела**: если установка
  не состоялась (пользователь отменил инсталлер, система отклонила установку,
  загрузка прервалась), файл удаляется при следующем запуске приложения, а
  недокачанный фрагмент — сразу при ошибке загрузки. Файл лежал в приватном
  кэше приложения (cacheDir/apk/) и был не виден ни пользователю, ни системе.

## [0.4.2] — 2026-12-28

### Added
- **Обновления внутри приложения**: автоматическая проверка новой версии на GitHub
  Releases при запуске, сводка «что нового» из CHANGELOG.md по тегу релиза,
  скачивание APK под архитектуру устройства и запуск инсталлера.
- **Кнопка «Проверить обновления» в настройках** — явный исход проверки:
  «обновлений нет» или диалог с новой версией и сводкой изменений.

### Fixed
- Ремонт по аудиту репозитория (фазы 1–6): ключ LLM больше не попадает в облачный
  бэкап; жизненный цикл логов и ротация; гонки и пайплайн AI Lab; DoH-резолвер;
  UB и переполнения в движке.

## [0.4.1] — 2026-12-23

Патч-релиз: исправлено вечное «подключение к прокси» у Telegram WS proxy после
срабатывания watchdog (помогал только ручной перезапуск).

### Fixed
- **TG WS proxy: движок больше не остаётся мёртвым после перезапуска watchdog** —
  оба вердикта watchdog (wedge-шторм Cloudflare и здоровье локального порта)
  вызывали `restartLocked()` инлайн из monitor-корутины: `monitorJob?.cancel()`
  отменял саму себя, `delay(200)` бросал `CancellationException`, и
  `startInternal()` не выполнялся. Итог: движок остановлен, `isRunning` остался
  `true`, порт 1443 не слушается, Telegram показывал «подключение к прокси...»
  бесконечно. Рестарт теперь выполняется в соседней корутине (`scope.launch`) —
  тот же проверенный паттерн, что и у перезапуска при смене сети или удалении
  задачи. Подтверждено на устройстве: после wedge-шторма в логе появляются
  «starting:» и «proxy ready» в пределах пары секунд, Telegram переподключается
  сам.
- **TG WS proxy: счётчики watchdog сбрасываются при ручном рестарте** — бюджет
  автоперезапусков (4 wedge, 6 health) раньше сбрасывался только при свежем
  старте сервиса, и после исчерпания watchdog молчал навсегда. Теперь
  `ACTION_RESTART` вызывает `watchdog.resetAll()`.

## [0.4.0] — 2026-12-20

Минорный релиз по итогам полевых багов **AI Lab**: два исправления, подтверждённые
разбором кода и ревью, плюс follow-up по итогам whole-diff review.

### Fixed
- **AI Lab: «Старт» включается сразу после завершения подбора** — кнопка оставалась
  выключенной до пересоздания экрана: `setRunning(false)` вызывался из `finally`
  самого job-корутина, где `job` ещё active, и состояние пересчитывалось обратно
  в «идёт подбор». Тот же дефект был на пути ошибки прогона; путь «Стоп» не
  затрагивался.
- **AI Lab: скан LLM находит сервер на порту из поля «Адрес API»** — скан пробовал
  только 1234/8080, поэтому сервер PocketPal/LM Studio на нестандартном порту
  (например, 47832) никогда не находился. Порт из поля добавляется к пробам во
  всех режимах, хост из поля — в список хостов Wi-Fi/BOTH-ветки (другая подсеть,
  `*.local`).
- **AI Lab: режим «Только Wi-Fi» пробует 127.0.0.1** — сервер на самом телефоне
  (например, PocketPal на том же устройстве) теперь достижим и в этом режиме.
- **AI Lab: диагностика скана** — в журнал выводится сеть проб и её label, /24-
  префиксы, шлюзы, полный список портов и счётчик отказов привязки к выбранной
  сети (раньше привязка падала тихо, и пробы молча уходили через сеть по
  умолчанию). Сообщение «Сервер не найден» отдельно сообщает, что адрес из поля
  пробировался, но не ответил по TCP (порт закрыт / фаервол / AP-изоляция):
  ping хоста не доказывает открытый порт.

### Changed
- `LlmDiscovery.Found` несёт фактический TCP-порт; выбор сервера и статус
  подключения показывают реальный `host:port` (хардкод `:1234` убран).
- Follow-up по ревью: IPv6-литералы в URL берутся в скобки (`http://[::1]:порт`),
  `::1` трактуется как loopback; подсказка «сервер не найден» ветвится по режиму
  скана (USB → `adb reverse`; Wi-Fi/BOTH → Wi-Fi-чеклист); `scanPortsFor`
  зеркалирует расчёт портов `scan()`.

## [0.3.0] — 2026-12-20

Релиз сосредоточен на **AI Lab** (LLM-подбор стратегий): надёжность пайплайна,
двухсетевые прогоны, память между запусками и компактный режим анализа.

### Added
- **AI Lab: двухсетевые прогоны (Part G)** — выбор тестовой сети для probe
  (напр. LTE) при работе LLM через Wi-Fi; привязка процесса к сети
  (`bindAppProcess` / `NativeEngine.setNetwork`), явная ошибка до старта, если
  выбранная сеть недоступна.
- **AI Lab: универсальный baseUrl** — живая подсказка маршрута, скан портов
  (LM Studio `1234` / PocketPal `8080`), плейсхолдер облачного API-ключа;
  строки подключения обновлены во всех 5 локалях.
- **AI Lab: память между запусками** — conclusions прогона сохраняются в
  `memory.txt` и показываются в редактируемом поле «Память прошлых прогонов»;
  следующий прогон отправляет их модели отдельной секцией, чтобы не
  тестировать заведомо мёртвые подходы повторно.
- **AI Lab: переключатель «Подробный анализ от LLM»** — по умолчанию модель
  возвращает компактную схему (только `next_strategies`): короче ответ, ниже
  риск обрезки по лимиту токенов; ВКЛ — полная схема из 7 полей.
- **AI Lab: экспорт отчёта файлом** — через FileProvider (шаринг вместо
  буфера обмена); блок ADVICE (5 счётчиков + расшифровка) в Stats и
  диагностике; ADVICE-сводка в промпте модели.
- **AI Lab: визуал журнала** — лучший результат прогона + ADVICE-чипы,
  LLM-бейдж с задержкой ответа, прогресс с таймингами.

### Fixed
- **Строгий JSON-контракт ответа модели** — ретрай с точной схемой и
  диагностикой обрезки; утечка «непроверенных стратегий» из прозаических
  саммари убрана (кандидаты только из `next_strategies`).
- **Надёжность LlmClient** — ретраи транзиентных ошибок с backoff,
  различение типов отказов в журнале, краевые случаи SSE, видимый
  circuit-breaker с кнопкой «Сбросить»; авторасчёт бюджета ответа при
  обрезке сервером; ретрай `finish_reason=length`; авторезка user-промпта
  при нехватке контекста; недеструктивное сжатие сессии.
- **Резюме прогона без HTTP 502** — вызов саммари больше не форсирует
  `response_format=json_object` (проза + JSON-режим ломали часть серверов).
- **Потолок `max_tokens` поднят 8000 → 16384** (лаборатория).
- **ConfirmPolicy** — demotion по score вместо жёстких 3/3 на каждом сайте;
  диагностика привязки к тестовой сети с ретраем; каталожные fallback-
  стратегии под запрет (топ прогона → «Свои стратегии»); model-only раунды,
  наследование `-d 1`, честная остановка.
- **Память прогона** — поле синхронизируется с prefs после прогона (память
  больше не пропадает при возврате на экран или после убийства процесса).
- **CI** — release workflow на `setup-android` v4 с явными пакетами;
  `gradlew` без exec-бита в репозитории (Windows checkout).

## [0.2.0] — 2026-12-19

### Added
- **Engine phase 2 (`ciadpi 17.6-max`)** — all opt-in, engine defaults unchanged:
  - HRR re-desync (`-J`): re-send ClientHello after HelloRetryRequest.
  - Retransmit-triggered group failover (`-A ...,ret=N`) with optional improvement threshold (`p=X`).
  - TLS tamper window cap (`--tamper-window N`).
  - ADVICE diagnostics: per-connection engine counters (torst / tls_err / redirect / connect / ret) exported via JNI stats and rendered in the UI and Lab prompts.
  - Split-part delay (`--seg-delay pos:ms`) and SNDBUF drain wait (`--fix-seg N`) — experimental, kept opt-in.
- **AI Lab** — LLM-assisted strategy-tuning fallback screen (main menu + Test Activity):
  - Iterative candidate selection: probe → leaders → OpenAI-compatible model → apply.
  - ADVICE counters and per-strategy stats sent to the model in the prompt.
  - Local model support (LM Studio / LAN), knowledge-base editor, winners cache.

## [0.1.0] — Initial Public Release

Первый публичный релиз форка **ByeByeDPI+** (`io.github.fershani.byebyedpi.plus`), основанного на `ByeDPIAndroid` / `ByeByeDPI` с интеграцией локального Telegram WS прокси (`ByeByeDPI-x-tg` / `tg-ws-proxy-android`) и доработками стабильности, движка и интерфейса.

### Added
- **Enhanced C Engine (`ciadpi 0.17.3-max`)**
  - Parallel strategy racing (Happy Eyeballs) with persistent *Host Autolearn*.
  - Handshake-scoped timers (`-T1.5:16384 -W0.8:2:16384`) and no forced `wscale=0` throttling for full-speed YouTube playback without seek/pause stalls.
  - Complete QUIC UDP:443 blocking (`-Kq --drop-quic` + `-Ku -V443 --rst`) and 0-byte `FIN` failover.
  - Live per-group engine statistics bridge and Stats screen.
- **Built-in Telegram Proxy (MTProto WS / `tg-ws-proxy-android`)**
  - Local `127.0.0.1:1443` proxy with automatic free-port fallback (`1443 → 1082 → 1444 → 1445 → 1083 → 1084`).
  - 1-tap connect in Telegram (`tg://proxy`), dedicated settings screen, and live log viewer.
  - Automatic recovery on Wi-Fi ↔ 4G/5G network changes (`ConnectivityManager.NetworkCallback`), Cloudflare wedge-storm watchdog, local port health checks, and adaptive background polling.
- **Resilient Local DoH & Smart AI Split-DNS**
  - Encrypted DNS-over-HTTPS through local proxy with `AAAA` / `HTTPS` / `SVCB` filtering.
  - Automatic multi-provider DoH failover (`Cloudflare`, `Google`, `Quad9`, `AdGuard`) with primary circuit breaker and sticky fallback keep-alive pool.
  - Selective Smart-DNS for AI domains (ChatGPT web, Gemini app, Google AI Studio, Claude) plus custom DoH/DoT server input.
- **Smart Strategy Synthesizer & Network Profiles**
  - 3-phase Smart Picker (~30 s) checking YouTube (with 16 KB throttle detection), Discord/general TCP, and QUIC/STUN.
  - Separate Wi-Fi and Mobile network profiles with one-tap per-network apply and automatic switching.
  - Automatic exclusion of Russian banking, marketplace, and public-service apps from local VPN.
  - On-demand Flowseal domain list and `.bin` blob updater.
- **Material 3 UI & Appearance Customization**
  - Dedicated **Appearance** screen with live mini-preview, accessible from Settings and directly from the main screen toolbar without stopping VPN.
  - Light / Dark / System theme modes + **AMOLED Pure Black** (`#000000`) dark mode.
  - **Material You** (Android 12+) + **7 static palettes** (`Indigo`, `Emerald`, `Azure`, `Amber`, `Ruby`, `Violet`, `Graphite`).
  - **3 power button shapes** (`Circle`, `Squircle`, `Capsule`), **3 card styles** (`Outlined`, `Tonal`, `Elevated`), status chips toggle, and halo pulse toggle.
- **Release & Compliance Infrastructure**
  - Dedicated RSA-4096 release signing key (v1+v2+v3), `SHA256SUMS.txt` verification, `THIRD_PARTY_NOTICES.md`, `SECURITY.md`, bilingual `README.md` / `README-en.md`, and GitHub issue templates.
